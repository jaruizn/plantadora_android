package com.agrocontrol.plantadora.data.hardware

/**
 * Puente JNI hacia `SerialPort.c` (librería nativa `plantadora`) para apertura canónica,
 * configuración y lectura de tramas NMEA del receptor GPS por puerto serie (`/dev/ttyWCH0`).
 */
object NativeSerialPort {
    init {
        System.loadLibrary("plantadora")
    }

    external fun configPort(path: String, speed: Int): Boolean
    external fun serialOpenCanonical(port: String, baudRate: Int, flags: Int): Int
    external fun serialReadGps(fd: Int, buf: ByteArray): Int
    external fun serialWrite(fd: Int, buf: ByteArray): Int
    external fun serialClose(fd: Int)

    fun serialWrite(fd: Int, text: String): Int = serialWrite(fd, text.toByteArray())
}
