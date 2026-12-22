package com.agrocontrol.plantadora.security

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.util.Base64
import android.util.Log
import java.lang.reflect.Method
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.spec.MGF1ParameterSpec
import java.security.spec.RSAKeyGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource


class KeyAttestationManager(private val context: Context) {

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "plantadora_node_lock_key"
        private const val PROBE_KEY_ALIAS = "plantadora_hw_probe_key"
        private const val RSA_KEY_SIZE = 2048
    }

    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply {
        load(null)
    }

    fun generateHardwareKeyWithAttestation(challenge: ByteArray): List<String> {
        if (keyStore.containsAlias(KEY_ALIAS)) {
            keyStore.deleteEntry(KEY_ALIAS)
        }

        try {
            generateKeyInternal(challenge, useStrongBox = true)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && e is StrongBoxUnavailableException) {
                generateKeyInternal(challenge, useStrongBox = false)
            } else {
                generateKeyInternal(challenge, useStrongBox = false)
            }
        }

        return getCertificateChainBase64()
    }

    private fun generateKeyInternal(challenge: ByteArray, useStrongBox: Boolean) {
        val keyPairGenerator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_RSA,
            ANDROID_KEYSTORE
        )

        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_SIGN
        )
            .setAlgorithmParameterSpec(RSAKeyGenParameterSpec(RSA_KEY_SIZE, RSAKeyGenParameterSpec.F4))
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setAttestationChallenge(challenge)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && useStrongBox) {
            builder.setIsStrongBoxBacked(true)
        }

        keyPairGenerator.initialize(builder.build())
        keyPairGenerator.generateKeyPair()
    }

    fun hasHardwareKey(): Boolean {
        return try {
            keyStore.load(null)
            keyStore.containsAlias(KEY_ALIAS)
        } catch (_: Exception) {
            false
        }
    }

    fun signChallengeWithHardwareKey(challengeNonce: String): String {
        keyStore.load(null)
        val privateKey = keyStore.getKey(KEY_ALIAS, null) as? PrivateKey
            ?: throw IllegalStateException("La clave privada hardware no se encuentra en Android Keystore.")
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(challengeNonce.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(sig.sign(), Base64.NO_WRAP)
    }

    fun getCertificateChainBase64(): List<String> {
        val certChain: Array<Certificate>? = keyStore.getCertificateChain(KEY_ALIAS)
        if (certChain == null || certChain.isEmpty()) {
            throw IllegalStateException("No se encontró la cadena de certificados de atestación.")
        }
        return certChain.map { cert ->
            Base64.encodeToString(cert.encoded, Base64.NO_WRAP)
        }
    }

    fun decryptWrappedKeyLib(wrappedKeyBase64: String): ByteArray {
        val privateKey = keyStore.getKey(KEY_ALIAS, null)
            ?: throw IllegalStateException("La clave privada no se encuentra en Android Keystore.")

        val encryptedBytes = Base64.decode(wrappedKeyBase64, Base64.DEFAULT)

        try {
            val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            val oaepParams = OAEPParameterSpec(
                "SHA-256",
                "MGF1",
                MGF1ParameterSpec.SHA1,
                PSource.PSpecified.DEFAULT
            )
            cipher.init(Cipher.DECRYPT_MODE, privateKey, oaepParams)
            return cipher.doFinal(encryptedBytes)
        } catch (e1: Exception) {
            try {
                val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
                cipher.init(Cipher.DECRYPT_MODE, privateKey)
                return cipher.doFinal(encryptedBytes)
            } catch (_: Exception) {
                try {
                    val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
                    val spec256 = OAEPParameterSpec(
                        "SHA-256",
                        "MGF1",
                        MGF1ParameterSpec.SHA256,
                        PSource.PSpecified.DEFAULT
                    )
                    cipher.init(Cipher.DECRYPT_MODE, privateKey, spec256)
                    return cipher.doFinal(encryptedBytes)
                } catch (_: Exception) {
                    throw e1
                }
            }
        }
    }

    fun isInsideSecureHardware(): Boolean {
        return try {
            val targetAlias = if (keyStore.containsAlias(KEY_ALIAS)) {
                KEY_ALIAS
            } else {
                ensureProbeKeyExists()
                PROBE_KEY_ALIAS
            }
            keyStore.load(null)
            val privateKey = keyStore.getKey(targetAlias, null) ?: return false
            val factory = try {
                KeyFactory.getInstance(privateKey.algorithm)
            } catch (_: Exception) {
                KeyFactory.getInstance(privateKey.algorithm, ANDROID_KEYSTORE)
            }
            val keyInfo = factory.getKeySpec(privateKey, KeyInfo::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                    keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
            } else {
                @Suppress("DEPRECATION")
                keyInfo.isInsideSecureHardware
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureProbeKeyExists() {
        try {
            if (!keyStore.containsAlias(PROBE_KEY_ALIAS)) {
                val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
                val spec = KeyGenParameterSpec.Builder(
                    PROBE_KEY_ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                )
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .build()
                kpg.initialize(spec)
                kpg.generateKeyPair()
                keyStore.load(null)
            }
        } catch (_: Exception) {
        }
    }

    fun getKeystoreSecurityLevelDescription(): String {
        val hasStrongBox = context.packageManager.hasSystemFeature("android.hardware.strongbox_keystore")
        val isHwSecure = isInsideSecureHardware()
        return when {
            hasStrongBox -> "STRONGBOX"
            isHwSecure -> "TEE (TrustZone)"
            else -> "SOFTWARE"
        }
    }

    fun getHardwareHostId(): String {
        val allowDbg = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return NativeSecureBridge.getNativeHostIdSafe(allowDbg) ?: "UNKNOWN"
    }

    fun getDeviceSerialNumber(): String? {
        val allowDbg = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return NativeSecureBridge.getNativeSerialNumberSafe(allowDbg)
    }

    fun getDeviceFingerprint(): String {
        val allowDbg = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return NativeSecureBridge.getNativeDeviceFingerprintSafe(context, allowDbg)
            ?: ("hw_" + Build.FINGERPRINT.hashCode().toString())
    }
}
