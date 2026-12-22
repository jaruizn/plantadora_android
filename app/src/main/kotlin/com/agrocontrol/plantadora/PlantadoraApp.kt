package com.agrocontrol.plantadora

import android.app.Application
import com.agrocontrol.plantadora.telemetry.CrashReporter
import com.agrocontrol.plantadora.ui.SoundManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Clase Application principal de la plantadora.
 * Inicializa dependencias globales, CrashReporter y sincronización de telemetría.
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
            CrashReporter.syncPendingCrashes()
        }
    }
}
