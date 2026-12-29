package com.agrocontrol.plantadora.data.hardware

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Gestor centralizado (Singleton thread-safe) para arrancar, parar y reiniciar
 * el servicio [GpsRepository] garantizando la liberación ordenada del puerto serie nativo.
 * Migrado de `niveladora_develop`.
 */
object GpsServiceManager {

    private const val TAG = "GpsServiceManager"
    const val DEFAULT_STOP_TIMEOUT_MS = 5000L
    const val DEFAULT_GPS_PORT = "/dev/ttyWCH0"
    const val DEFAULT_GPS_BAUD_RATE = 38400
    val SUPPORTED_GPS_BAUD_RATES = listOf(
        4800, 9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600
    )

    enum class State {
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING
    }

    internal interface ServiceHandle {
        fun requestStop()
    }

    private val _nmeaLines = MutableSharedFlow<String>(extraBufferCapacity = 128)
    val nmeaLines: SharedFlow<String> = _nmeaLines

    /** Callback síncrono invocado directamente en el hilo de lectura GPS (baja latencia) */
    @Volatile
    var onNmeaLineDirect: ((String) -> Unit)? = null

    private val _portOpen = MutableStateFlow(false)
    val portOpen: StateFlow<Boolean> = _portOpen

    private val _simulatingFile = MutableStateFlow(false)
    val simulatingFile: StateFlow<Boolean> = _simulatingFile

    private val stateLock = Any()

    @Volatile
    private var state: State = State.STOPPED

    @Volatile
    private var activeHandle: ServiceHandle? = null

    @Volatile
    private var currentGpsPort: String? = null

    @Volatile
    private var currentGpsBaudRate: Int = DEFAULT_GPS_BAUD_RATE

    private var sessionCounter: Long = 0L
    private var currentSessionToken: Long = 0L
    private var ioStoppedLatch = CountDownLatch(0)
    private var serviceStoppedLatch = CountDownLatch(0)

    private val asyncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GpsServiceManager-Worker").apply { isDaemon = true }
    }

    fun getState(): State = state

    fun isRunning(): Boolean {
        val current = state
        return current == State.STARTING || current == State.RUNNING
    }

    internal fun isStoppingOrStopped(): Boolean {
        val current = state
        return current == State.STOPPING || current == State.STOPPED
    }

    fun start(
        context: Context,
        gpsPort: String = DEFAULT_GPS_PORT,
        baudRate: Int = DEFAULT_GPS_BAUD_RATE,
        waitStopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS
    ): Boolean {
        if (gpsPort.isBlank()) {
            Log.w(TAG, "No se puede iniciar GpsRepository: gpsPort vacío")
            return false
        }

        val effectiveBaudRate = baudRate.takeIf { it > 0 } ?: DEFAULT_GPS_BAUD_RATE
        val appContext = context.applicationContext ?: context
        val currentState = state

        if (currentState == State.STOPPING) {
            waitForStop(waitStopTimeoutMs)
        } else if (currentState == State.RUNNING || currentState == State.STARTING) {
            if (currentGpsPort == gpsPort && currentGpsBaudRate == effectiveBaudRate) return true
            stopAndWait(appContext, waitStopTimeoutMs)
        }

        val token: Long
        synchronized(stateLock) {
            if ((state == State.RUNNING || state == State.STARTING) &&
                currentGpsPort == gpsPort &&
                currentGpsBaudRate == effectiveBaudRate
            ) {
                return true
            }
            state = State.STARTING
            currentGpsPort = gpsPort
            currentGpsBaudRate = effectiveBaudRate
            token = ++sessionCounter
            currentSessionToken = token
            serviceStoppedLatch = CountDownLatch(1)
        }

        return try {
            val intent = Intent(appContext, GpsRepository::class.java).apply {
                putExtra(GpsRepository.EXTRA_GPS_PORT, gpsPort)
                putExtra(GpsRepository.EXTRA_GPS_BAUD_RATE, effectiveBaudRate)
            }
            appContext.startService(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Error al iniciar GpsRepository: ${e.message}")
            abortStartIfMatching(token)
            false
        }
    }

    fun stop(context: Context) {
        val appContext = context.applicationContext ?: context
        val handleToStop: ServiceHandle?
        synchronized(stateLock) {
            if (state == State.STOPPED) return
            state = State.STOPPING
            handleToStop = activeHandle
            if (handleToStop == null) {
                currentGpsPort = null
                state = State.STOPPED
                ioStoppedLatch.countDown()
                serviceStoppedLatch.countDown()
            }
        }

        handleToStop?.requestStop()
        runCatching {
            appContext.stopService(Intent(appContext, GpsRepository::class.java))
        }.onFailure { e ->
            Log.w(TAG, "Error al detener GpsRepository: ${e.message}")
        }
    }

    fun waitForStop(timeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS): Boolean {
        val ioLatch: CountDownLatch
        val serviceLatch: CountDownLatch
        synchronized(stateLock) {
            if (state == State.STOPPED) return true
            ioLatch = ioStoppedLatch
            serviceLatch = serviceStoppedLatch
        }

        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        if (!awaitLatch(ioLatch, deadlineNs)) return false
        if (isOnMainThread()) return state == State.STOPPED
        return awaitLatch(serviceLatch, deadlineNs) && state == State.STOPPED
    }

    fun stopAndWait(context: Context, timeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS): Boolean {
        stop(context)
        return waitForStop(timeoutMs)
    }

    fun restart(
        context: Context,
        gpsPort: String = DEFAULT_GPS_PORT,
        baudRate: Int = DEFAULT_GPS_BAUD_RATE,
        stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS
    ): Boolean {
        val appContext = context.applicationContext ?: context
        stopAndWait(appContext, stopTimeoutMs)
        return start(appContext, gpsPort, baudRate, stopTimeoutMs)
    }

    fun restartAsync(
        context: Context,
        gpsPort: String = DEFAULT_GPS_PORT,
        baudRate: Int = DEFAULT_GPS_BAUD_RATE,
        stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        asyncExecutor.execute {
            val started = restart(appContext, gpsPort, baudRate, stopTimeoutMs)
            onComplete?.invoke(started)
        }
    }

    internal fun emitNmeaLine(line: String) {
        onNmeaLineDirect?.invoke(line)
        _nmeaLines.tryEmit(line)
    }

    internal fun setPortOpen(open: Boolean) {
        _portOpen.value = open
    }

    internal fun onServiceCreated(handle: ServiceHandle) {
        synchronized(stateLock) {
            activeHandle = handle
            if (serviceStoppedLatch.count == 0L) serviceStoppedLatch = CountDownLatch(1)
            if (state == State.STOPPED) state = State.STARTING
        }
    }

    internal fun onServiceStarted(
        handle: ServiceHandle,
        gpsPort: String,
        baudRate: Int = DEFAULT_GPS_BAUD_RATE
    ): Long {
        synchronized(stateLock) {
            activeHandle = handle
            currentGpsPort = gpsPort
            currentGpsBaudRate = baudRate
            _simulatingFile.value = !gpsPort.startsWith("/dev")
            if (serviceStoppedLatch.count == 0L) serviceStoppedLatch = CountDownLatch(1)
            ioStoppedLatch = CountDownLatch(1)
            state = State.RUNNING
            currentSessionToken = ++sessionCounter
            return currentSessionToken
        }
    }

    internal fun onIoLoopStopped(sessionToken: Long) {
        synchronized(stateLock) {
            if (sessionToken == currentSessionToken) ioStoppedLatch.countDown()
        }
    }

    internal fun onServiceDestroyed(handle: ServiceHandle) {
        synchronized(stateLock) {
            if (activeHandle === handle) {
                activeHandle = null
                currentGpsPort = null
                state = State.STOPPED
                _portOpen.value = false
                _simulatingFile.value = false
                ioStoppedLatch.countDown()
                serviceStoppedLatch.countDown()
            }
        }
    }

    private fun abortStartIfMatching(token: Long) {
        synchronized(stateLock) {
            if (currentSessionToken == token) {
                currentGpsPort = null
                state = State.STOPPED
                ioStoppedLatch.countDown()
                serviceStoppedLatch.countDown()
            }
        }
    }

    private fun awaitLatch(latch: CountDownLatch, deadlineNs: Long): Boolean {
        val remainingNs = deadlineNs - System.nanoTime()
        if (remainingNs <= 0L) return latch.count == 0L
        return try {
            latch.await(remainingNs, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun isOnMainThread(): Boolean {
        return runCatching {
            Looper.getMainLooper()?.thread === Thread.currentThread()
        }.getOrDefault(false)
    }
}
