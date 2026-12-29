package com.agrocontrol.plantadora.data.hardware

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.util.Log
import com.agrocontrol.plantadora.secureapi.SecureModules
import com.agrocontrol.plantadora.security.SecureModuleLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Servicio de lectura continua del receptor GPS por puerto serie nativo (`/dev/ttyWCH0`)
 * o desde fichero/URI para simulación. Migrado de `niveladora_develop`.
 */
class GpsRepository : Service(), GpsServiceManager.ServiceHandle {

    companion object {
        private const val TAG = "GpsRepository"
        const val EXTRA_GPS_PORT = "GpsPort"
        const val EXTRA_GPS_BAUD_RATE = "GpsBaudRate"
    }

    private val job = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + job)

    private var lastGpsPort = ""
    private var lastGpsBaudRate = GpsServiceManager.DEFAULT_GPS_BAUD_RATE

    @Volatile
    private var run = true

    @Volatile
    private var stopRequested = false

    @Volatile
    private var activeLoopJob: Job? = null

    @Volatile
    private var currentSessionId: Long = 0L

    private val resourceLock = Any()

    @Volatile
    private var gpsFD: Int = -1

    @Volatile
    private var gpsReader: BufferedReader? = null

    override fun onCreate() {
        super.onCreate()
        GpsServiceManager.onServiceCreated(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra(EXTRA_GPS_PORT)?.let { port ->
            if (port != "null") lastGpsPort = port
        }
        val extraBaud = intent?.getIntExtra(EXTRA_GPS_BAUD_RATE, -1) ?: -1
        if (extraBaud > 0) {
            lastGpsBaudRate = extraBaud
        }

        val gpsPort = lastGpsPort
        val gpsBaudRate = lastGpsBaudRate
        if (gpsPort.isBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }

        val localSessionId = ++currentSessionId
        val previousJob = activeLoopJob
        run = false
        stopRequested = false
        previousJob?.cancel()

        val sessionToken = GpsServiceManager.onServiceStarted(this, gpsPort, gpsBaudRate)

        activeLoopJob = serviceScope.launch {
            try {
                previousJob?.join()
                if (stopRequested || !isActive || localSessionId != currentSessionId) {
                    return@launch
                }

                var isFile = false
                var readDelayMs = 1L
                var errors = 0
                val buf = ByteArray(8192)

                runCatching {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                }

                if (!gpsPort.contains("/dev")) {
                    val reader = runCatching {
                        val uri = Uri.parse(gpsPort)
                        applicationContext.contentResolver.openInputStream(uri)?.bufferedReader()
                    }.getOrNull() ?: runCatching {
                        File(gpsPort).inputStream().bufferedReader()
                    }.getOrNull()

                    if (reader == null) {
                        Log.e(TAG, "No se pudo abrir el origen GPS: $gpsPort")
                        return@launch
                    }
                    gpsReader = reader
                    isFile = true
                }

                if (!isFile) {
                    var loggedUnavailable = false
                    while (!stopRequested && isActive && localSessionId == currentSessionId &&
                        !(File(gpsPort).exists() && File(gpsPort).canWrite())
                    ) {
                        if (!loggedUnavailable) {
                            Log.w(TAG, "Puerto serie GPS aún no disponible ($gpsPort); esperando...")
                            loggedUnavailable = true
                        }
                        delay(2000.milliseconds)
                    }
                    if (stopRequested || !isActive || localSessionId != currentSessionId) {
                        return@launch
                    }
                }

                run = true

                if (isFile) {
                    readDelayMs = 100L
                    GpsServiceManager.setPortOpen(true)
                } else {
                    val fd = NativeSerialPort.serialOpenCanonical(gpsPort, gpsBaudRate, 0)
                    if (fd < 0) {
                        Log.e(TAG, "No se pudo abrir el puerto serie GPS: $gpsPort @ $gpsBaudRate bps")
                        return@launch
                    }
                    synchronized(resourceLock) {
                        if (!run || stopRequested || !isActive || localSessionId != currentSessionId) {
                            NativeSerialPort.serialClose(fd)
                            return@launch
                        }
                        gpsFD = fd
                    }
                    Log.i(TAG, "Puerto serie GPS abierto: $gpsPort @ $gpsBaudRate bps (fd=$fd)")
                    GpsServiceManager.setPortOpen(true)
                    configGps(fd)
                }

                while (run && !stopRequested && isActive) {
                    try {
                        val line: String = if (isFile) {
                            val readLine = gpsReader?.readLine()
                            if (readLine == null) {
                                closeInputStreamsOnly()
                                run = false
                                ""
                            } else {
                                readLine
                            }
                        } else {
                            if (readDelayMs > 0L) delay(readDelayMs.milliseconds)
                            val activeFd = gpsFD
                            val readed = if (activeFd >= 0) NativeSerialPort.serialReadGps(activeFd, buf) else -1
                            if (readed > 0) {
                                buf.decodeToString(0, readed).trimEnd('\r', '\n', '\u0000')
                            } else {
                                if (readed < 0) errors += 5 else errors += 4
                                ""
                            }
                        }

                        if (line.isNotEmpty()) {
                            val checksumOk = if (SecureModuleLoader.isSessionUnlocked()) {
                                SecureModules.nmeaParser.isChecksumOk(line)
                            } else {
                                validateNmeaXorChecksum(line)
                            }
                            if (checksumOk) {
                                GpsServiceManager.emitNmeaLine(line)
                                errors = 0
                            } else if (!isFile) {
                                errors++
                            }
                            if (isFile) {
                                errors = 0
                                // 10 Hz por cada fix GGA (las tramas auxiliares RMC/VTG del mismo epoch no añaden 100ms extra)
                                if (line.contains("GGA")) {
                                    delay(100.milliseconds)
                                }
                            }
                        } else if (!isFile && run && !stopRequested) {
                            delay(100.milliseconds)
                        }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: IOException) {
                        errors += 4
                        delay(100.milliseconds)
                        Log.e(TAG, "Error IO leyendo GPS", ex)
                    } catch (ex: Exception) {
                        errors += 4
                        delay(100.milliseconds)
                        Log.e(TAG, "Error leyendo GPS", ex)
                    }

                    if (errors >= 20) {
                        Log.w(TAG, "Sin respuesta NMEA válida en $gpsPort @ $gpsBaudRate bps, reiniciando sesión...")
                        break
                    }
                }
            } catch (_: CancellationException) {
                // Parada solicitada limpiamente
            } catch (ex: Exception) {
                Log.e(TAG, "Error en bucle GPS", ex)
            } finally {
                val isCurrentSession = (localSessionId == currentSessionId)
                val shouldReconnect = isCurrentSession &&
                    run &&
                    !stopRequested &&
                    !GpsServiceManager.isStoppingOrStopped()
                if (isCurrentSession) {
                    closeInputStreamsOnly()
                }
                GpsServiceManager.onIoLoopStopped(sessionToken)
                if (shouldReconnect) {
                    Log.i(TAG, "Iniciando reconexión del puerto GPS...")
                    GpsServiceManager.restartAsync(applicationContext, gpsPort, gpsBaudRate)
                } else if (isCurrentSession && !stopRequested) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun requestStop() {
        stopRequested = true
        run = false
        activeLoopJob?.cancel()
        closeInputStreamsOnly()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        requestStop()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    private fun closeInputStreamsOnly() {
        synchronized(resourceLock) {
            GpsServiceManager.setPortOpen(false)
            val fd = gpsFD
            if (fd >= 0) {
                gpsFD = -1
                NativeSerialPort.serialClose(fd)
            }
            gpsReader?.let { reader ->
                gpsReader = null
                runCatching { reader.close() }
            }
        }
    }

    override fun onDestroy() {
        stopRequested = true
        run = false
        activeLoopJob?.cancel()
        job.cancel()
        closeInputStreamsOnly()
        GpsServiceManager.onServiceDestroyed(this)
        super.onDestroy()
    }

    private suspend fun configGps(fd: Int) {
        val commands = listOf(
            "UNLOGALL\r\n",
            "CONFIG ANTENNA POWERON\r\n",
            "MODE ROVER\r\n",
            "CONFIG RTK TIMEOUT 60\r\n",
            "CONFIG RTK RELIABILITY 3 1\r\n",
            "CONFIG HEADING RELIABILITY 3\r\n",
            "GPGGA 0.1\r\n",
            "GPRMC 10\r\n",
            "CONFIG UNDULATION 0\r\n"
        )
        for (command in commands) {
            val wrote = synchronized(resourceLock) {
                if (!run || stopRequested || gpsFD != fd) {
                    false
                } else {
                    NativeSerialPort.serialWrite(fd, command)
                    true
                }
            }
            if (!wrote) break
            delay(100)
        }
    }

    private fun validateNmeaXorChecksum(line: String): Boolean {
        val trimmed = line.trim()
        if (!trimmed.startsWith("$")) return false
        val end = trimmed.indexOf('*')
        if (end <= 1 || end + 2 >= trimmed.length) return false
        val payload = trimmed.substring(1, end)
        val expected = trimmed.substring(end + 1, end + 3).toIntOrNull(16) ?: return false
        val actual = payload.fold(0) { acc, c -> acc xor c.code }
        return actual == expected
    }
}
