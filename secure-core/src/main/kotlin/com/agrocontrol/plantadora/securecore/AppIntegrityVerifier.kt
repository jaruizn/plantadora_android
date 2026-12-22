package com.agrocontrol.plantadora.securecore

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * Verifica la integridad de la firma del APK desde el módulo cifrado `:secure-core`.
 * Si un atacante reempaqueta el APK para falsificar `getHardwareHostId()`, la firma
 * no coincidirá con `release.jks` y `:secure-core` rechazará la ejecución.
 */
internal object AppIntegrityVerifier {

    private const val EXPECTED_RELEASE_CERT_SHA256 =
        "b952adc58d664b55c484564a4e047823fe64ffb04ac7c3e0ed886b21b6d68b1b"

    @Suppress("DEPRECATION")
    fun verifyApkSignature(context: Context) {
        val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (isDebuggable) return

        val pm = context.packageManager
        val pkgName = context.packageName

        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkgName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = info.signingInfo
                ?: throw SecurityException("No se encontró información de firma del APK.")
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            pm.getPackageInfo(pkgName, PackageManager.GET_SIGNATURES).signatures
        }

        if (signatures.isNullOrEmpty()) {
            throw SecurityException("APK sin certificados de firma.")
        }

        val md = MessageDigest.getInstance("SHA-256")
        val matches = signatures.any { sig ->
            val digest = md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            digest.equals(EXPECTED_RELEASE_CERT_SHA256, ignoreCase = true)
        }

        if (!matches) {
            throw SecurityException("Integridad del APK comprometida: firma digital no autorizada.")
        }
    }
}
