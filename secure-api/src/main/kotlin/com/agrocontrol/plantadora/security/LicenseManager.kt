package com.agrocontrol.plantadora.security

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.util.Base64
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.crypto.tink.subtle.Ed25519Verify
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

class LicenseManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val attestationManager = KeyAttestationManager(appContext)
    private val antiRollbackManager = AntiRollbackManager(appContext)
    private val client = LicenseClient()

    private val masterKey = MasterKey.Builder(appContext)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val securePrefs = EncryptedSharedPreferences.create(
        appContext,
        PREFS_FILE,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    @Volatile
    private var inMemoryKeyLib: ByteArray? = null

    companion object {
        const val MODULE_PLANTADORA = "PLANTADORA"
        const val DEFAULT_SERVER_URL = "https://licenciasv2.cemobile.eu"

        private const val TAG = "LicenseManager"
        private const val PREFS_FILE = "newlic_secure_license_cache"
        private const val TELEMETRY_PREFS = "newlic_telemetry_prefs"
        private const val KEY_SERVER_URL = "telemetry_server_url"
        private const val KEY_PAYLOAD_JSON = "license_payload_json"
        private const val KEY_CANONICAL_JSON = "license_canonical_json"
        private const val KEY_SIGNATURE = "license_signature"
        private const val KEY_WRAPPED_KEY_LIB = "wrapped_key_lib"
        private const val KEY_SERVER_PUB_KEY = "server_pub_key"
        private const val KEY_LAST_ONLINE_VALIDATION = "last_online_validation_time"
        private const val KEY_LAST_GPS_LAT_BITS = "telemetry_last_gps_lat_bits"
        private const val KEY_LAST_GPS_LON_BITS = "telemetry_last_gps_lon_bits"
        private const val KEY_LAST_GPS_TIME_MS = "telemetry_last_gps_time_ms"
        private const val GPS_PERSIST_INTERVAL_MS = 2 * 60 * 1000L
        private const val GPS_MIN_DELTA_DEG = 0.0005
        private const val MAX_SERVER_CLOCK_SKEW_SECONDS = 86400L

        private val gpsLock = Any()

        @Volatile
        private var lastKnownGpsCache: Pair<Double, Double>? = null

        @Volatile
        private var lastPersistedGps: Pair<Double, Double>? = null

        @Volatile
        private var lastGpsPersistTimeMs: Long = 0L

        @Volatile
        var pinnedServerPublicKeyPem: String? = null

        @Volatile
        private var instance: LicenseManager? = null

        fun getInstance(context: Context): LicenseManager {
            return instance ?: synchronized(this) {
                instance ?: LicenseManager(context).also { instance = it }
            }
        }

        internal fun isValidGpsCoordinates(latitude: Double, longitude: Double): Boolean {
            if (!latitude.isFinite() || !longitude.isFinite()) return false
            if (latitude == 0.0 && longitude == 0.0) return false
            return latitude in -90.0..90.0 && longitude in -180.0..180.0
        }

        fun updateLastKnownGps(context: Context, latitude: Double, longitude: Double) {
            val prefs = context.applicationContext.getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
            updateLastKnownGps(prefs, latitude, longitude, System.currentTimeMillis())
        }

        internal fun updateLastKnownGps(
            prefs: SharedPreferences,
            latitude: Double,
            longitude: Double,
            nowMs: Long
        ) {
            if (!isValidGpsCoordinates(latitude, longitude)) return

            synchronized(gpsLock) {
                val current = Pair(latitude, longitude)
                lastKnownGpsCache = current

                val persisted = lastPersistedGps ?: readPersistedGps(prefs)?.also {
                    lastPersistedGps = it
                }

                val hasMovedEnough = persisted == null ||
                    abs(latitude - persisted.first) >= GPS_MIN_DELTA_DEG ||
                    abs(longitude - persisted.second) >= GPS_MIN_DELTA_DEG

                val shouldPersist = persisted == null ||
                    (hasMovedEnough && (lastGpsPersistTimeMs == 0L || (nowMs - lastGpsPersistTimeMs) >= GPS_PERSIST_INTERVAL_MS))

                if (shouldPersist) {
                    prefs.edit()
                        .putLong(KEY_LAST_GPS_LAT_BITS, latitude.toRawBits())
                        .putLong(KEY_LAST_GPS_LON_BITS, longitude.toRawBits())
                        .putLong(KEY_LAST_GPS_TIME_MS, nowMs)
                        .apply()
                    lastPersistedGps = current
                    lastGpsPersistTimeMs = nowMs
                }
            }
        }

        fun getLastKnownGps(context: Context): Pair<Double, Double>? {
            val prefs = context.applicationContext.getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
            return getLastKnownGps(prefs)
        }

        internal fun getLastKnownGps(prefs: SharedPreferences): Pair<Double, Double>? {
            lastKnownGpsCache?.let { return it }
            synchronized(gpsLock) {
                lastKnownGpsCache?.let { return it }
                val persisted = readPersistedGps(prefs) ?: return null
                lastPersistedGps = persisted
                lastKnownGpsCache = persisted
                return persisted
            }
        }

        private fun readPersistedGps(prefs: SharedPreferences): Pair<Double, Double>? {
            if (!prefs.contains(KEY_LAST_GPS_LAT_BITS) || !prefs.contains(KEY_LAST_GPS_LON_BITS)) {
                return null
            }
            val lat = Double.fromBits(prefs.getLong(KEY_LAST_GPS_LAT_BITS, 0L))
            val lon = Double.fromBits(prefs.getLong(KEY_LAST_GPS_LON_BITS, 0L))
            return if (isValidGpsCoordinates(lat, lon)) Pair(lat, lon) else null
        }
    }

    private fun getAppVersion(): String {
        return try {
            val pInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            val code = PackageInfoCompat.getLongVersionCode(pInfo)
            "${pInfo.versionName ?: "1.0"}.$code"
        } catch (_: Exception) {
            "1.0"
        }
    }

    fun getServerUrl(): String {
        val prefs = appContext.getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
    }

    fun setServerUrl(url: String) {
        val clean = url.trim().removeSuffix("/")
        if (clean.isNotEmpty()) {
            appContext.getSharedPreferences(TELEMETRY_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_SERVER_URL, clean)
                .apply()
        }
    }

    fun getHardwareHostId(): String = attestationManager.getHardwareHostId()

    fun getDeviceFingerprint(): String = attestationManager.getDeviceFingerprint()

    fun getKeystoreDescription(): String = attestationManager.getKeystoreSecurityLevelDescription()

    fun getLastKnownGps(): Pair<Double, Double>? = getLastKnownGps(appContext)

    private fun resolveGpsCoordinates(latitude: Double?, longitude: Double?): Pair<Double?, Double?> {
        if (latitude != null && longitude != null) {
            return latitude to longitude
        }
        if (latitude == null && longitude == null) {
            val saved = getLastKnownGps()
            if (saved != null) return saved
        }
        return latitude to longitude
    }

    suspend fun activate(
        licenseKey: String,
        baseUrl: String = getServerUrl(),
        latitude: Double? = null,
        longitude: Double? = null,
        onStatus: ((String) -> Unit)? = null
    ): LicensePayload {
        setServerUrl(baseUrl)
        onStatus?.invoke("Conectando...")

        val (effectiveLat, effectiveLon) = resolveGpsCoordinates(latitude, longitude)

        val challengeHex = client.requestChallenge(baseUrl)
        val challengeBytes = challengeHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        onStatus?.invoke("Conectado. Verificando...")
        val certChain = attestationManager.generateHardwareKeyWithAttestation(challengeBytes)
        val deviceFingerprint = attestationManager.getDeviceFingerprint()
        val hostId = attestationManager.getHardwareHostId()
        val serialNumber = attestationManager.getDeviceSerialNumber()
        val appVersion = getAppVersion()

        val pkg = client.activateLicense(
            baseUrl = baseUrl,
            licenseKey = licenseKey.trim(),
            challengeNonce = challengeHex,
            deviceFingerprint = deviceFingerprint,
            certificateChainBase64 = certChain,
            hostId = hostId,
            serialNumber = serialNumber,
            appVersion = appVersion,
            latitude = effectiveLat,
            longitude = effectiveLon
        )

        installVerifiedLicensePackage(pkg)
        onStatus?.invoke("Verificado")
        return pkg.payload
    }

    private fun installVerifiedLicensePackage(pkg: IssuedLicensePackage) {
        val canonicalJson = pkg.canonicalPayloadJson ?: pkg.payload.toCanonicalJson()
        if (!verifyLicenseSignature(canonicalJson, pkg.signature, pkg.serverPublicKeyPem)) {
            throw SecurityException("Firma digital Ed25519 del servidor inválida. Paquete rechazado.")
        }

        if (pkg.serverTime != null &&
            !antiRollbackManager.verifyAndAnchorServerTime(pkg.serverTime, MAX_SERVER_CLOCK_SKEW_SECONDS)
        ) {
            throw SecurityException(
                "La fecha/hora del dispositivo presenta un desfase superior a 24h respecto al servidor. Ajusta el reloj del terminal."
            )
        }

        val keyBytes = attestationManager.decryptWrappedKeyLib(pkg.wrappedKeyLib)
        inMemoryKeyLib = keyBytes

        val loaded = SecureModuleLoader.loadSecureModule(appContext, keyBytes)
        if (!loaded) {
            throw SecurityException("No se pudo descifrar ni cargar el módulo protegido en RAM.")
        }

        SecureModuleLoader.syncSessionState(pkg.payload.allowedModules, unlocked = true)
        persistLicensePackage(pkg)

        val nowSeconds = pkg.serverTime
            ?: (antiRollbackManager.getCurrentTrustedTimeMs()?.div(1000L) ?: (System.currentTimeMillis() / 1000L))
        securePrefs.edit().putLong(KEY_LAST_ONLINE_VALIDATION, nowSeconds).apply()
        antiRollbackManager.verifyAndUpdateTime()
    }

    private fun hasRemoteLicenseChanged(local: LicensePayload, response: JSONObject): Boolean {
        if (response.optBoolean("reassigned", false)) return true
        val remoteKey = response.optString("licenseKey", "")
        if (remoteKey.isNotEmpty() && remoteKey != local.licenseKey) return true

        val remoteValidFrom = if (response.has("validFromEpoch")) response.getLong("validFromEpoch") else null
        if (remoteValidFrom != null && remoteValidFrom != local.validFrom) return true

        val remoteExpiresAt = if (response.has("expiresAtEpoch")) response.getLong("expiresAtEpoch") else null
        if (remoteExpiresAt != null && remoteExpiresAt != local.expiresAt) return true

        val remoteMaxOffline = if (response.has("maxOfflineDays")) response.getInt("maxOfflineDays") else null
        if (remoteMaxOffline != null && remoteMaxOffline != local.maxOfflineDays) return true

        val remoteModulesArr = response.optJSONArray("allowedModules")
        if (remoteModulesArr != null) {
            val remoteModules = (0 until remoteModulesArr.length()).map { remoteModulesArr.getString(it) }
            if (remoteModules.toSet() != local.allowedModules.toSet()) return true
        }
        return false
    }

    private suspend fun registerWithAttestationAndCheckIn(
        baseUrl: String,
        deviceFingerprint: String,
        hostId: String,
        appVersion: String,
        latitude: Double?,
        longitude: Double?
    ): JSONObject {
        val challengeHex = client.requestChallenge(baseUrl)
        val challengeBytes = challengeHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val certChain = attestationManager.generateHardwareKeyWithAttestation(challengeBytes)

        return client.checkInLicense(
            baseUrl = baseUrl,
            licenseKey = null,
            deviceFingerprint = deviceFingerprint,
            hostId = hostId,
            serialNumber = attestationManager.getDeviceSerialNumber(),
            appVersion = appVersion,
            latitude = latitude,
            longitude = longitude,
            challengeNonce = challengeHex,
            certificateChainBase64 = certChain
        )
    }

    suspend fun checkIn(
        baseUrl: String = getServerUrl(),
        latitude: Double? = null,
        longitude: Double? = null,
        onStatus: ((String) -> Unit)? = null
    ): JSONObject {
        setServerUrl(baseUrl)
        onStatus?.invoke("Conectando...")
        val (effectiveLat, effectiveLon) = resolveGpsCoordinates(latitude, longitude)
        val existingPayload = getLoadedPayload()
        val deviceFingerprint = attestationManager.getDeviceFingerprint()
        val hostId = attestationManager.getHardwareHostId()
        val serialNumber = attestationManager.getDeviceSerialNumber()
        val appVersion = getAppVersion()

        if (existingPayload == null) {
            var response = if (attestationManager.hasHardwareKey()) {
                val challengeHex = client.requestChallenge(baseUrl)
                onStatus?.invoke("Conectado. Verificando...")
                val keySig = attestationManager.signChallengeWithHardwareKey(challengeHex)
                client.checkInLicense(
                    baseUrl = baseUrl,
                    licenseKey = null,
                    deviceFingerprint = deviceFingerprint,
                    hostId = hostId,
                    serialNumber = serialNumber,
                    appVersion = appVersion,
                    latitude = effectiveLat,
                    longitude = effectiveLon,
                    challengeNonce = challengeHex,
                    keySignatureBase64 = keySig
                )
            } else {
                onStatus?.invoke("Conectando...")
                registerWithAttestationAndCheckIn(
                    baseUrl, deviceFingerprint, hostId, appVersion, effectiveLat, effectiveLon
                )
            }

            if (response.optString("status", "") == "NOT_REGISTERED") {
                onStatus?.invoke("Conectado. Verificando...")
                response = registerWithAttestationAndCheckIn(
                    baseUrl, deviceFingerprint, hostId, appVersion, effectiveLat, effectiveLon
                )
            }

            val pkgObj = response.optJSONObject("licensePackage")
            if (pkgObj != null) {
                onStatus?.invoke("Verificando...")
                val pkg = client.parseLicensePackage(pkgObj)
                installVerifiedLicensePackage(pkg)
                onStatus?.invoke("Verificado")
                return response
            }

            val serverTime = if (response.has("serverTime")) response.getLong("serverTime") else null
            if (serverTime != null &&
                !antiRollbackManager.verifyAndAnchorServerTime(serverTime, MAX_SERVER_CLOCK_SKEW_SECONDS)
            ) {
                throw SecurityException(
                    "La fecha/hora del dispositivo presenta un desfase superior a 24h respecto al servidor."
                )
            }
            return response
        }

        val challengeHex: String?
        val keySig: String?
        if (attestationManager.hasHardwareKey()) {
            challengeHex = client.requestChallenge(baseUrl)
            onStatus?.invoke("Conectado. Verificando...")
            keySig = attestationManager.signChallengeWithHardwareKey(challengeHex)
        } else {
            challengeHex = null
            keySig = null
            onStatus?.invoke("Conectando...")
        }

        val response = client.checkInLicense(
            baseUrl = baseUrl,
            licenseKey = existingPayload.licenseKey,
            deviceFingerprint = deviceFingerprint,
            hostId = hostId,
            serialNumber = serialNumber,
            appVersion = appVersion,
            latitude = effectiveLat,
            longitude = effectiveLon,
            challengeNonce = challengeHex,
            keySignatureBase64 = keySig
        )

        val pkgObj = response.optJSONObject("licensePackage")
        if (pkgObj != null && response.optString("status", "") == "ACTIVE") {
            onStatus?.invoke("Verificando...")
            val pkg = client.parseLicensePackage(pkgObj)
            installVerifiedLicensePackage(pkg)
            onStatus?.invoke("Verificado")
            return response
        }

        val serverTime = if (response.has("serverTime")) response.getLong("serverTime") else null
        if (serverTime != null &&
            !antiRollbackManager.verifyAndAnchorServerTime(serverTime, MAX_SERVER_CLOCK_SKEW_SECONDS)
        ) {
            throw SecurityException(
                "La fecha/hora del dispositivo presenta un desfase superior a 24h respecto al servidor."
            )
        }

        val status = response.optString("status", "")
        when (status) {
            "ACTIVE" -> {
                val targetKey = response.optString("licenseKey", existingPayload.licenseKey)
                if (hasRemoteLicenseChanged(existingPayload, response) &&
                    !response.optBoolean("alreadyDownloaded", false) &&
                    targetKey.isNotEmpty()
                ) {
                    activate(targetKey, baseUrl, effectiveLat, effectiveLon)
                } else {
                    val nowSeconds = serverTime
                        ?: (antiRollbackManager.getCurrentTrustedTimeMs()?.div(1000L) ?: (System.currentTimeMillis() / 1000L))
                    securePrefs.edit().putLong(KEY_LAST_ONLINE_VALIDATION, nowSeconds).apply()
                    antiRollbackManager.verifyAndUpdateTime()
                }
            }
            "REVOKED", "EXPIRED", "UNASSIGNED", "UNBOUND", "NOT_REGISTERED" -> {
                purgeLicenseCache()
            }
        }

        return response
    }

    private fun lockAllSessions() {
        inMemoryKeyLib = null
        SecureModuleLoader.lockSession()
    }

    fun updateGpsTime(gpsUtcMillis: Long) {
        antiRollbackManager.updateGpsTime(gpsUtcMillis)
    }

    fun hasTrustedTime(): Boolean = antiRollbackManager.hasTrustedTime()

    @Synchronized
    fun checkLicenseStatus(): LicenseStatusResult {
        val allowDbg = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!NativeSecureBridge.isEnvironmentSafe(allowDbg)) {
            lockAllSessions()
            return LicenseStatusResult.HardwareMismatch("Entorno comprometido detectado.")
        }

        val payloadJsonStr = securePrefs.getString(KEY_PAYLOAD_JSON, null)
        if (payloadJsonStr == null) {
            lockAllSessions()
            return LicenseStatusResult.NotActivated()
        }

        val payload = LicensePayload.fromJson(JSONObject(payloadJsonStr))

        val signature = securePrefs.getString(KEY_SIGNATURE, null)
        val serverPubKey = securePrefs.getString(KEY_SERVER_PUB_KEY, null)
        val canonicalJson = securePrefs.getString(KEY_CANONICAL_JSON, null) ?: payload.toCanonicalJson()

        if (signature.isNullOrEmpty() || serverPubKey.isNullOrEmpty() ||
            !verifyLicenseSignature(canonicalJson, signature, serverPubKey)
        ) {
            lockAllSessions()
            return LicenseStatusResult.InvalidSignature(
                "La firma digital Ed25519 de la licencia es inválida o fue manipulada."
            )
        }

        val trustedTimeMs = antiRollbackManager.getCurrentTrustedTimeMs()
        if (trustedTimeMs != null) {
            if (!antiRollbackManager.verifyAndUpdateTime()) {
                lockAllSessions()
                return LicenseStatusResult.ClockRollbackDetected(
                    "Se ha detectado una alteración o retroceso en el reloj del dispositivo."
                )
            }

            val currentTimeSeconds = trustedTimeMs / 1000L
            if (currentTimeSeconds < payload.validFrom) {
                lockAllSessions()
                return LicenseStatusResult.NotYetValid(payload.validFrom)
            }

            if (currentTimeSeconds > payload.expiresAt) {
                lockAllSessions()
                return LicenseStatusResult.Expired(payload.expiresAt)
            }

            val lastOnlineValidation = securePrefs.getLong(KEY_LAST_ONLINE_VALIDATION, payload.issuedAt)
            val maxOfflineSeconds = payload.maxOfflineDays * 86400L
            val elapsedOfflineSeconds = currentTimeSeconds - lastOnlineValidation
            if (elapsedOfflineSeconds > maxOfflineSeconds) {
                lockAllSessions()
                val daysOffline = (elapsedOfflineSeconds / 86400L).toInt()
                return LicenseStatusResult.OfflineGracePeriodExceeded(
                    daysOffline = daysOffline,
                    maxDays = payload.maxOfflineDays,
                    lastCheckInDate = lastOnlineValidation
                )
            }
        }

        if (inMemoryKeyLib == null) {
            val wrappedKey = securePrefs.getString(KEY_WRAPPED_KEY_LIB, null)
            if (wrappedKey != null) {
                try {
                    inMemoryKeyLib = attestationManager.decryptWrappedKeyLib(wrappedKey)
                } catch (_: Exception) {
                    lockAllSessions()
                    return LicenseStatusResult.HardwareMismatch(
                        "No se pudo descifrar K_lib con el Keystore hardware."
                    )
                }
            }
        }

        val keyBytes = inMemoryKeyLib ?: run {
            lockAllSessions()
            return LicenseStatusResult.HardwareMismatch("Clave K_lib no disponible.")
        }

        if (!SecureModuleLoader.isCoreLoaded()) {
            if (!SecureModuleLoader.loadSecureModule(appContext, keyBytes)) {
                lockAllSessions()
                return LicenseStatusResult.HardwareMismatch("Fallo cargando el núcleo protegido en RAM.")
            }
        }

        SecureModuleLoader.syncSessionState(payload.allowedModules, unlocked = true)

        return LicenseStatusResult.Valid(payload, keyBytes)
    }

    fun isLicenseValid(): Boolean = checkLicenseStatus() is LicenseStatusResult.Valid

    fun isModuleAuthorized(moduleId: String = MODULE_PLANTADORA): Boolean {
        val status = checkLicenseStatus()
        return status is LicenseStatusResult.Valid && status.payload.allowedModules.contains(moduleId)
    }

    fun getLoadedPayload(): LicensePayload? {
        val payloadJsonStr = securePrefs.getString(KEY_PAYLOAD_JSON, null) ?: return null
        return try {
            LicensePayload.fromJson(JSONObject(payloadJsonStr))
        } catch (_: Exception) {
            null
        }
    }

    fun getLastOnlineValidationSeconds(): Long {
        return securePrefs.getLong(KEY_LAST_ONLINE_VALIDATION, 0L)
    }

    fun purgeLicenseCache() {
        lockAllSessions()
        securePrefs.edit()
            .remove(KEY_PAYLOAD_JSON)
            .remove(KEY_CANONICAL_JSON)
            .remove(KEY_SIGNATURE)
            .remove(KEY_WRAPPED_KEY_LIB)
            .remove(KEY_SERVER_PUB_KEY)
            .remove(KEY_LAST_ONLINE_VALIDATION)
            .apply()
    }

    private fun persistLicensePackage(pkg: IssuedLicensePackage) {
        val payloadObj = JSONObject().apply {
            put("licenseId", pkg.payload.licenseId)
            put("licenseKey", pkg.payload.licenseKey)
            put("customerName", pkg.payload.customerName)
            put("deviceFingerprint", pkg.payload.deviceFingerprint)
            put("allowedModules", JSONArray(pkg.payload.allowedModules))
            put("validFrom", pkg.payload.validFrom)
            put("expiresAt", pkg.payload.expiresAt)
            put("issuedAt", pkg.payload.issuedAt)
            put("nonce", pkg.payload.nonce)
            put("maxOfflineDays", pkg.payload.maxOfflineDays)
        }

        val canonicalJson = pkg.canonicalPayloadJson ?: pkg.payload.toCanonicalJson()

        securePrefs.edit()
            .putString(KEY_PAYLOAD_JSON, payloadObj.toString())
            .putString(KEY_CANONICAL_JSON, canonicalJson)
            .putString(KEY_SIGNATURE, pkg.signature)
            .putString(KEY_WRAPPED_KEY_LIB, pkg.wrappedKeyLib)
            .putString(KEY_SERVER_PUB_KEY, pkg.serverPublicKeyPem)
            .apply()
    }

    fun verifyLicenseSignature(canonicalJson: String, signatureBase64: String, serverPubKeyPem: String): Boolean {
        return try {
            val rawKey = extractRawEd25519PublicKey(serverPubKeyPem)
            val pinned = pinnedServerPublicKeyPem
            if (pinned != null) {
                val rawPinned = extractRawEd25519PublicKey(pinned)
                if (!rawKey.contentEquals(rawPinned)) {
                    Log.e(TAG, "Public Key Pinning falló.")
                    return false
                }
            }
            val verifier = Ed25519Verify(rawKey)
            val sigBytes = Base64.decode(signatureBase64, Base64.DEFAULT)
            verifier.verify(sigBytes, canonicalJson.toByteArray(Charsets.UTF_8))
            true
        } catch (e: Exception) {
            Log.e(TAG, "Fallo al verificar firma Ed25519: ${e.message}")
            false
        }
    }

    private fun extractRawEd25519PublicKey(pem: String): ByteArray {
        val cleanBase64 = pem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s".toRegex(), "")
        val der = Base64.decode(cleanBase64, Base64.DEFAULT)
        return when (der.size) {
            44 -> der.copyOfRange(12, 44)
            32 -> der
            else -> throw IllegalArgumentException("Longitud clave pública Ed25519 inválida: ${der.size}")
        }
    }
}
