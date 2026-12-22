package com.agrocontrol.plantadora.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.SoundPool
import android.provider.Settings
import android.util.Log
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Gestor de sonidos de enganche / desenganche de auto-guiado, alertas y click de botones.
 * Reemplaza SoundPlayer de .NET WinForms.
 */
class SoundManager(context: Context) {

    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile
    var habilitado: Boolean = true

    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(4)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .build()
        )
        .build()

    private var soundEngagedId: Int = 0
    private var soundDisengagedId: Int = 0
    private var soundClickId: Int = 0
    private val clickTrackLock = Any()
    private var fallbackClickTrack: AudioTrack? = null

    init {
        try {
            val resEngaged = appContext.resources.getIdentifier("engaged", "raw", appContext.packageName)
            if (resEngaged != 0) {
                soundEngagedId = soundPool.load(appContext, resEngaged, 1)
            }
            val resDisengaged = appContext.resources.getIdentifier("disengaged", "raw", appContext.packageName)
            if (resDisengaged != 0) {
                soundDisengagedId = soundPool.load(appContext, resDisengaged, 1)
            }
            val resClick = appContext.resources.getIdentifier("click", "raw", appContext.packageName)
            if (resClick != 0) {
                soundClickId = soundPool.load(appContext, resClick, 1)
            } else {
                fallbackClickTrack = crearClickTactilTrack()
            }
        } catch (e: Exception) {
            Log.w("SoundManager", "No se pudieron cargar los archivos de audio .wav: ${e.message}")
        }
    }

    fun playEngaged() {
        if (!habilitado) return
        if (soundEngagedId != 0) {
            soundPool.play(soundEngagedId, 1f, 1f, 1, 0, 1f)
        }
    }

    fun playDisengaged() {
        if (!habilitado) return
        if (soundDisengagedId != 0) {
            soundPool.play(soundDisengagedId, 1f, 1f, 1, 0, 1f)
        }
    }

    fun playClick() {
        if (!habilitado) return
        if (soundClickId != 0) {
            soundPool.play(soundClickId, 1f, 1f, 1, 0, 1f)
            return
        }
        val systemEffectsEnabled = try {
            Settings.System.getInt(
                appContext.contentResolver,
                Settings.System.SOUND_EFFECTS_ENABLED,
                1
            ) != 0
        } catch (_: Exception) {
            false
        }
        if (systemEffectsEnabled && audioManager != null) {
            audioManager.playSoundEffect(AudioManager.FX_KEY_CLICK, 1.0f)
        } else {
            reproducirClickFallback()
        }
    }

    private fun reproducirClickFallback() {
        val track = fallbackClickTrack ?: return
        synchronized(clickTrackLock) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
                track.reloadStaticData()
                track.play()
            } catch (e: Exception) {
                Log.w("SoundManager", "Error al reproducir click: ${e.message}")
            }
        }
    }

    private fun crearClickTactilTrack(): AudioTrack? {
        return try {
            val sampleRate = 44100
            val durationMs = 12
            val numSamples = sampleRate * durationMs / 1000
            val samples = ShortArray(numSamples)
            for (i in 0 until numSamples) {
                val t = i.toDouble() / sampleRate
                val envelope = exp(-t * 380.0)
                val wave = sin(2.0 * PI * 1100.0 * t) * 0.7 + sin(2.0 * PI * 2200.0 * t) * 0.3
                samples[i] = (wave * envelope * Short.MAX_VALUE * 0.45).toInt().toShort()
            }
            val bufferSize = samples.size * 2
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(bufferSize)
                .build()
                .apply {
                    write(samples, 0, samples.size)
                }
        } catch (e: Exception) {
            Log.w("SoundManager", "No se pudo inicializar AudioTrack de click: ${e.message}")
            null
        }
    }

    fun release() {
        soundPool.release()
        synchronized(clickTrackLock) {
            fallbackClickTrack?.release()
            fallbackClickTrack = null
        }
    }
}
