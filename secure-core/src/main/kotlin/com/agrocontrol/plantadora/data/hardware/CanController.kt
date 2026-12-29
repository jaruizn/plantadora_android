package com.agrocontrol.plantadora.data.hardware

import android.content.Context
import android.content.Intent
import android.util.Log
import com.agrocontrol.plantadora.secureapi.CanControllerApi
import com.xcheng.midtest.util.android_socketcan
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Controlador de bus CAN sobre SocketCAN usando `canutils-release.aar` (`android_socketcan`).
 * Basado en `CanControllerT101Pro` para interfaz `/sys/class/net/can0`.
 */
@OptIn(ExperimentalUnsignedTypes::class)
object CanController : CanControllerApi {

    private const val TAG = "CanController"
    private const val DEFAULT_INTERFACE = "can0"
    const val DEFAULT_BAUD_RATE = 500_000

    private val running = AtomicBoolean(false)
    private val sendLock = Any()

    @Volatile
    private var socketCan: android_socketcan? = null

    @Volatile
    private var fd: Int = -1

    @Volatile
    private var readThread: Thread? = null

    @Volatile
    override var onFrameReceived: ((canId: Int, len: Long, data: LongArray) -> Unit)? = null

    override val isOpen: Boolean
        get() = running.get() && fd >= 0

    override fun isInterfaceAvailable(interfaceName: String): Boolean {
        return File("/sys/class/net/$interfaceName").exists()
    }

    /**
     * Abre la interfaz SocketCAN (por defecto `can0`), configura su baudrate si se aporta [context]
     * e inicia el hilo de lectura de tramas.
     */
    override fun start(
        context: Context?,
        interfaceName: String,
        baudRate: Int
    ): Boolean {
        if (isOpen) return true

        val iface = interfaceName.ifBlank { DEFAULT_INTERFACE }
        if (!isInterfaceAvailable(iface)) {
            Log.w(TAG, "Interfaz CAN no disponible: /sys/class/net/$iface")
            return false
        }

        return try {
            if (context != null) {
                setCanBaudRate(context, iface, baudRate)
            }

            val can = android_socketcan()
            val openedFd = can.socketcanOpen(iface)
            if (openedFd < 0) {
                Log.e(TAG, "Error abriendo $iface (fd=$openedFd)")
                return false
            }
            can.fd = openedFd
            socketCan = can
            fd = openedFd
            running.set(true)

            startReadLoop(can, openedFd)
            Log.i(TAG, "Bus CAN abierto en $iface a $baudRate bps (fd=$openedFd)")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Fallo al iniciar CanController en $iface", t)
            stop()
            false
        }
    }

    private fun startReadLoop(can: android_socketcan, openedFd: Int) {
        val thread = Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            }
            while (running.get() && fd == openedFd) {
                val ret = try {
                    can.socketcanRead(openedFd)
                } catch (t: Throwable) {
                    if (running.get()) Log.e(TAG, "Error leyendo trama CAN", t)
                    null
                }

                if (ret == null || ret.size < 4) {
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                val canId = ret[0].toInt()
                val canLen = ret[3]
                val validLen = minOf(canLen.toInt().coerceAtLeast(0), (ret.size - 4).coerceAtLeast(0), 8)
                val data = LongArray(validLen) { idx -> ret[4 + idx] }

                try {
                    onFrameReceived?.invoke(canId, validLen.toLong(), data)
                } catch (t: Throwable) {
                    Log.e(TAG, "Error procesando trama CAN 0x${canId.toString(16)}", t)
                }
            }
            Log.d(TAG, "Hilo de lectura CAN finalizado")
        }, "CanReadThread").apply {
            isDaemon = true
        }
        readThread = thread
        thread.start()
    }

    /**
     * Envía una trama CAN estándar (11-bit si [address] <= 0x7FF) o extendida (29-bit si > 0x7FF).
     */
    fun send(address: Int, data: UByteArray): Boolean = sendBytes(address, data.toByteArray())

    override fun sendBytes(address: Int, data: ByteArray): Boolean {
        val can = socketCan ?: return false
        val currentFd = fd
        if (!running.get() || currentFd < 0) return false

        val eff = if (address > 0x7FF) 1L else 0L
        return synchronized(sendLock) {
            try {
                can.socketcanWriteByte(currentFd, address.toLong(), eff, 0L, data.size, data) >= 0
            } catch (t: Throwable) {
                Log.e(TAG, "Error enviando trama CAN 0x${address.toString(16)}", t)
                false
            }
        }
    }

    override fun stop() {
        running.set(false)
        val can = socketCan
        val currentFd = fd
        fd = -1
        socketCan = null
        readThread?.interrupt()
        readThread = null
        if (can != null && currentFd >= 0) {
            try {
                can.socketcanClose(currentFd)
            } catch (t: Throwable) {
                Log.w(TAG, "Error cerrando SocketCAN", t)
            }
        }
    }

    private fun setCanBaudRate(context: Context, interfaceName: String, baudRate: Int) {
        val extraKey = "baudrate_$interfaceName"
        Log.i(TAG, "Enviando broadcast com.xcheng.can.SETBAUDRATE ($extraKey=$baudRate, baudrate=$baudRate)")
        val intentCanX = Intent("com.xcheng.can.SETBAUDRATE").apply {
            putExtra(extraKey, baudRate)
            addFlags(Intent.FLAG_ACTIVITY_PREVIOUS_IS_TOP)
        }
        context.sendBroadcast(intentCanX)
        Thread.sleep(1500)

        val intentGeneric = Intent("com.xcheng.can.SETBAUDRATE").apply {
            putExtra("baudrate", baudRate)
            addFlags(Intent.FLAG_ACTIVITY_PREVIOUS_IS_TOP)
        }
        context.sendBroadcast(intentGeneric)
        Thread.sleep(600)
    }
}
