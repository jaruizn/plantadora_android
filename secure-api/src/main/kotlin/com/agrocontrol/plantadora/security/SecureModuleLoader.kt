package com.agrocontrol.plantadora.security

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import com.agrocontrol.plantadora.secureapi.SecureCoreFactory
import dalvik.system.DexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.File
import java.nio.ByteBuffer
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cargador en RAM del módulo DEX cifrado (`assets/secure_modules/secure_core.enc`).
 */
object SecureModuleLoader {

    private const val TAG = "SecureModuleLoader"
    private const val MAGIC_HEADER = "NLEC"
    private const val ENCRYPTED_ASSET_PATH = "secure_modules/secure_core.enc"
    private const val FACTORY_IMPL_CLASS = "com.agrocontrol.plantadora.securecore.SecureCoreFactoryImpl"

    @Volatile
    private var secureClassLoader: ClassLoader? = null

    @Volatile
    private var coreFactory: SecureCoreFactory? = null

    @Volatile
    private var isLoaded: Boolean = false

    @Volatile
    private var sessionUnlocked: Boolean = false

    @Volatile
    private var authorizedModules: Set<String> = emptySet()

    fun isCoreLoaded(): Boolean = isLoaded && secureClassLoader != null && coreFactory != null

    fun isSessionUnlocked(): Boolean = sessionUnlocked

    fun syncSessionState(allowedModules: List<String>, unlocked: Boolean) {
        authorizedModules = allowedModules.toSet()
        sessionUnlocked = unlocked
    }

    fun lockSession() {
        sessionUnlocked = false
        authorizedModules = emptySet()
    }

    private fun hasEncryptedAsset(context: Context): Boolean {
        return try {
            context.assets.open(ENCRYPTED_ASSET_PATH).use { true }
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun loadSecureModule(context: Context, customKey: ByteArray?): Boolean {
        if (isCoreLoaded()) return true

        // 1. Modo Debug: no existe secure_core.enc en assets; :secure-core ya está en el ClassLoader
        if (!hasEncryptedAsset(context)) {
            return try {
                val loader = context.classLoader
                val factory = Class.forName(FACTORY_IMPL_CLASS, true, loader)
                    .getDeclaredConstructor()
                    .newInstance() as SecureCoreFactory
                factory.verifyIntegrity(context)
                secureClassLoader = loader
                coreFactory = factory
                isLoaded = true
                Log.i(TAG, "Modo Debug detectado (usando :secure-core desde classLoader de la app).")
                true
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo instanciar $FACTORY_IMPL_CLASS en Debug: ${e.message}", e)
                false
            }
        }

        // 2. Modo Release: descifrar `assets/secure_modules/secure_core.enc` en RAM con K_lib
        if (customKey == null || customKey.size != 32) {
            Log.w(TAG, "Clave K_lib ausente o inválida: :secure-core permanece bloqueado.")
            return false
        }

        return try {
            val dexBytes = loadAndDecryptAsset(context, customKey) ?: return false
            val loader = createRamDexClassLoader(context, dexBytes)
            val factory = Class.forName(FACTORY_IMPL_CLASS, true, loader)
                .getDeclaredConstructor()
                .newInstance() as SecureCoreFactory
            factory.verifyIntegrity(context)
            secureClassLoader = loader
            coreFactory = factory
            isLoaded = true
            Log.i(TAG, "Módulo :secure-core descifrado y cargado en RAM exitosamente.")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error descifrando/cargando :secure-core protegido: ${e.message}", e)
            false
        }
    }

    @JvmStatic
    fun ensureAuthorized(moduleId: String?) {
        if (Build.VERSION.SDK_INT == 0) return

        if (!sessionUnlocked) {
            throw SecurityException("Acceso bloqueado: sesión de licencia no desbloqueada.")
        }
        if (moduleId != null && moduleId !in authorizedModules) {
            throw SecurityException("Módulo $moduleId no autorizado por la licencia actual.")
        }
    }

    fun getCoreFactory(): SecureCoreFactory {
        ensureAuthorized(null)
        return coreFactory
            ?: throw SecurityException("Módulo protegido no cargado: activa una licencia válida.")
    }

    private fun loadAndDecryptAsset(context: Context, keyBytes: ByteArray): ByteArray? {
        val raw = try {
            context.assets.open(ENCRYPTED_ASSET_PATH).use { it.readBytes() }
        } catch (e: Exception) {
            Log.e(TAG, "No se encontró asset cifrado $ENCRYPTED_ASSET_PATH: ${e.message}")
            return null
        }

        if (raw.size < 4 + 1 + 12 + 16) {
            throw IllegalArgumentException("Archivo cifrado con longitud inválida.")
        }

        val magic = String(raw, 0, 4, Charsets.US_ASCII)
        if (magic != MAGIC_HEADER) {
            throw IllegalArgumentException("Cabecera mágica inválida en módulo cifrado.")
        }

        val iv = raw.copyOfRange(5, 17)
        val cipherText = raw.copyOfRange(17, raw.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(cipherText)
    }

    @SuppressLint("NewApi")
    private fun createRamDexClassLoader(context: Context, dexBytes: ByteArray): ClassLoader {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val buffer = ByteBuffer.wrap(dexBytes)
                InMemoryDexClassLoader(buffer, context.classLoader)
            } else {
                loadViaTempCodeCache(context, dexBytes)
            }
        } finally {
            Arrays.fill(dexBytes, 0.toByte())
        }
    }

    private fun loadViaTempCodeCache(context: Context, dexBytes: ByteArray): ClassLoader {
        val targetDir = context.codeCacheDir ?: context.cacheDir
        val tempDex = File(targetDir, "sec_core_${System.nanoTime()}.dex")
        val optDir = File(targetDir, "sec_oat").apply { mkdirs() }
        return try {
            tempDex.writeBytes(dexBytes)
            tempDex.setReadOnly()
            DexClassLoader(tempDex.absolutePath, optDir.absolutePath, null, context.classLoader)
        } finally {
            if (tempDex.exists()) tempDex.delete()
        }
    }
}
