package com.agrocontrol.plantadora

import android.app.Application
import android.util.Log
import com.agrocontrol.plantadora.ui.SoundManager

/**
 * Clase Application principal de la plantadora.
 * Inicializa dependencias globales y configura el watchdog de recuperación.
 */
class PlantadoraApp : Application() {

    companion object {
        const val TAG = "Plantadora"
        lateinit var instance: PlantadoraApp
            private set
    }

    val soundManager: SoundManager by lazy { SoundManager(this) }

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Watchdog global: captura excepciones no controladas y reinicia la app
        setupGlobalExceptionHandler()
    }

    private fun setupGlobalExceptionHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Excepción no controlada en hilo ${thread.name}", throwable)
            // TODO: Guardar log de crash en almacenamiento persistente
            // TODO: Programar reinicio automático si se requiere (AlarmManager + PendingIntent)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }
}
