package com.agrocontrol.plantadora.data.hardware

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Envía los broadcasts del sistema (`com.xcheng.can.SETBAUDRATE`) para configurar
 * la velocidad del bus CAN al abrir la aplicación o al cambiar la velocidad en CONFIG.
 */
object CanBaudRateBroadcast {
    private const val TAG = "CanBaudRateBroadcast"
    private const val ACTION_SET_BAUDRATE = "com.xcheng.can.SETBAUDRATE"

    fun enviar(
        context: Context,
        interfaceName: String = "can0",
        baudRate: Int = 500_000,
        esperarEntreBroadcasts: Boolean = true
    ) {
        val appContext = context.applicationContext
        val iface = interfaceName.ifBlank { "can0" }
        val extraKey = "baudrate_$iface"
        Log.i(TAG, "Enviando broadcast $ACTION_SET_BAUDRATE ($extraKey=$baudRate, baudrate=$baudRate)")

        val intentCanX = Intent(ACTION_SET_BAUDRATE).apply {
            putExtra(extraKey, baudRate)
            addFlags(Intent.FLAG_ACTIVITY_PREVIOUS_IS_TOP)
        }
        appContext.sendBroadcast(intentCanX)
        if (esperarEntreBroadcasts) Thread.sleep(1500)

        val intentGeneric = Intent(ACTION_SET_BAUDRATE).apply {
            putExtra("baudrate", baudRate)
            addFlags(Intent.FLAG_ACTIVITY_PREVIOUS_IS_TOP)
        }
        appContext.sendBroadcast(intentGeneric)
        if (esperarEntreBroadcasts) Thread.sleep(600)
    }
}
