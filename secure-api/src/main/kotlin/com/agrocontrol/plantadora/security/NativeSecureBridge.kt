package com.agrocontrol.plantadora.security

import android.content.Context

/**
 * Puente hacia la librería nativa C++ (`libplantadora.so`) para lectura segura
 * del número de serie, huella hardware y detección anti-tamper / anti-debugger / Frida.
 */
object NativeSecureBridge {

    init {
        try {
            System.loadLibrary("plantadora")
        } catch (_: UnsatisfiedLinkError) {
            // En tests unitarios JVM sin Android NDK
        }
    }

    external fun getNativeHostId(allowDebugger: Boolean): String
    external fun getNativeSerialNumber(allowDebugger: Boolean): String
    external fun getNativeDeviceFingerprint(context: Context, allowDebugger: Boolean): String
    external fun validateSecurityEnvironment(allowDebugger: Boolean): Int

    fun getNativeHostIdSafe(allowDebugger: Boolean): String? {
        return try {
            val raw = getNativeHostId(allowDebugger).trim()
            raw.takeIf { it.isNotEmpty() }
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun getNativeSerialNumberSafe(allowDebugger: Boolean): String? {
        return try {
            val raw = getNativeSerialNumber(allowDebugger).trim()
            raw.takeIf { it.isNotEmpty() }
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun getNativeDeviceFingerprintSafe(context: Context, allowDebugger: Boolean): String? {
        return try {
            val raw = getNativeDeviceFingerprint(context, allowDebugger).trim()
            raw.takeIf { it.isNotEmpty() }
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun isEnvironmentSafe(allowDebugger: Boolean): Boolean {
        return try {
            validateSecurityEnvironment(allowDebugger) == 0
        } catch (_: UnsatisfiedLinkError) {
            true
        }
    }
}
