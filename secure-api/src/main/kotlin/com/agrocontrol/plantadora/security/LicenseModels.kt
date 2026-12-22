package com.agrocontrol.plantadora.security

import org.json.JSONArray
import org.json.JSONObject

data class LicensePayload(
    val licenseId: String,
    val licenseKey: String,
    val customerName: String,
    val deviceFingerprint: String,
    val allowedModules: List<String>,
    val validFrom: Long,
    val expiresAt: Long,
    val issuedAt: Long,
    val nonce: String,
    val maxOfflineDays: Int = 270
) {
    /**
     * JSON canónico determinista con claves ordenadas alfabéticamente para validación de firma Ed25519.
     */
    fun toCanonicalJson(): String {
        val modulesFormatted = allowedModules.joinToString(",") { "\"$it\"" }
        return "{" +
            "\"allowedModules\":[$modulesFormatted]," +
            "\"customerName\":\"$customerName\"," +
            "\"deviceFingerprint\":\"$deviceFingerprint\"," +
            "\"expiresAt\":$expiresAt," +
            "\"issuedAt\":$issuedAt," +
            "\"licenseId\":\"$licenseId\"," +
            "\"licenseKey\":\"$licenseKey\"," +
            "\"maxOfflineDays\":$maxOfflineDays," +
            "\"nonce\":\"$nonce\"," +
            "\"validFrom\":$validFrom" +
            "}"
    }

    companion object {
        fun fromJson(json: JSONObject): LicensePayload {
            val modulesJson = json.optJSONArray("allowedModules") ?: JSONArray()
            val modulesList = mutableListOf<String>()
            for (i in 0 until modulesJson.length()) {
                modulesList.add(modulesJson.getString(i))
            }

            return LicensePayload(
                licenseId = json.getString("licenseId"),
                licenseKey = json.getString("licenseKey"),
                customerName = json.getString("customerName"),
                deviceFingerprint = json.getString("deviceFingerprint"),
                allowedModules = modulesList,
                validFrom = json.getLong("validFrom"),
                expiresAt = json.getLong("expiresAt"),
                issuedAt = json.getLong("issuedAt"),
                nonce = json.getString("nonce"),
                maxOfflineDays = json.optInt("maxOfflineDays", 270)
            )
        }
    }
}

data class IssuedLicensePackage(
    val payload: LicensePayload,
    val signature: String,
    val wrappedKeyLib: String,
    val serverPublicKeyPem: String,
    val canonicalPayloadJson: String? = null,
    val serverTime: Long? = null
)

sealed class LicenseStatusResult {
    data class Valid(val payload: LicensePayload, val decryptedKeyLib: ByteArray) : LicenseStatusResult() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as Valid
            return payload == other.payload && decryptedKeyLib.contentEquals(other.decryptedKeyLib)
        }

        override fun hashCode(): Int = 31 * payload.hashCode() + decryptedKeyLib.contentHashCode()
    }

    data class NotActivated(val reason: String = "No se ha registrado ninguna licencia.") : LicenseStatusResult()
    data class InvalidSignature(val reason: String = "Firma digital de la licencia inválida o manipulada.") : LicenseStatusResult()
    data class Expired(val expirationDate: Long) : LicenseStatusResult()
    data class NotYetValid(val validFromDate: Long) : LicenseStatusResult()
    data class OfflineGracePeriodExceeded(
        val daysOffline: Int,
        val maxDays: Int,
        val lastCheckInDate: Long
    ) : LicenseStatusResult()

    data class ClockRollbackDetected(val detail: String) : LicenseStatusResult()
    data class HardwareMismatch(val reason: String) : LicenseStatusResult()
}
