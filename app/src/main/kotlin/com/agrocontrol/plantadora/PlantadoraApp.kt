package com.agrocontrol.plantadora

import android.app.Application
import com.agrocontrol.plantadora.data.hardware.CanBaudRateBroadcast
import com.agrocontrol.plantadora.data.repository.PerfilesRepository
import com.agrocontrol.plantadora.telemetry.CrashReporter
import com.agrocontrol.plantadora.ui.SoundManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Clase Application principal de la plantadora.
 * Inicializa dependencias globales, CrashReporter, velocidad CAN y sincronización de telemetría.
 */
class PlantadoraApp : Application() {

    companion object {
        const val TAG = "Plantadora"
        lateinit var instance: PlantadoraApp
            private set
    }

    val soundManager: SoundManager by lazy { SoundManager(this) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this

        CrashReporter.init(this)
        CrashReporter.addBreadcrumb("PlantadoraApp onCreate")
        appScope.launch {
            runCatching {
                val cfg = PerfilesRepository(this@PlantadoraApp).leerConfiguracion()
                val iface = cfg.puertoControl.trim()
                    .takeIf { it.startsWith("can", ignoreCase = true) }
                    ?: cfg.canInterface.ifBlank { "can0" }
                CanBaudRateBroadcast.enviar(
                    context = this@PlantadoraApp,
                    interfaceName = iface,
                    baudRate = cfg.canBaudRate
                )
            }
            CrashReporter.syncPendingCrashes()
        }
    }
}
