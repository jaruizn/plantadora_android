package com.agrocontrol.plantadora.security

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class LicenseClient {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun requestChallenge(baseUrl: String): String = withContext(Dispatchers.IO) {
        val cleanUrl = baseUrl.trim().removeSuffix("/")
        val request = Request.Builder()
            .url("$cleanUrl/api/v1/license/challenge")
            .post("{}".toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Error del servidor al solicitar challenge: HTTP ${response.code}")
            }
            val bodyStr = response.body?.string() ?: throw IOException("Respuesta vacía del servidor.")
            val json = JSONObject(bodyStr)
            if (!json.optBoolean("success", false)) {
                throw IOException(json.optString("error", "Error desconocido al solicitar challenge."))
            }
            json.getString("challenge")
        }
    }

    suspend fun activateLicense(
        baseUrl: String,
        licenseKey: String,
        challengeNonce: String,
        deviceFingerprint: String,
        certificateChainBase64: List<String>,
        hostId: String? = null,
        serialNumber: String? = null,
        appVersion: String? = null,
        latitude: Double? = null,
        longitude: Double? = null
    ): IssuedLicensePackage = withContext(Dispatchers.IO) {
        val cleanUrl = baseUrl.trim().removeSuffix("/")
        val payloadJson = JSONObject().apply {
            put("licenseKey", licenseKey)
            put("challengeNonce", challengeNonce)
            put("deviceFingerprint", deviceFingerprint)
            if (hostId != null) put("hostId", hostId)
            if (!serialNumber.isNullOrBlank()) put("serialNumber", serialNumber)
            put("certificateChainBase64", JSONArray(certificateChainBase64))
            if (appVersion != null) put("appVersion", appVersion)
            if (latitude != null) put("latitude", latitude)
            if (longitude != null) put("longitude", longitude)
        }

        val request = Request.Builder()
            .url("$cleanUrl/api/v1/license/activate")
            .post(payloadJson.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: throw IOException("Respuesta vacía del servidor.")
            val json = JSONObject(bodyStr)

            if (!response.isSuccessful || !json.optBoolean("success", false)) {
                val errorMsg = json.optString("error", "Error durante la activación HTTP ${response.code}")
                throw IOException(errorMsg)
            }

            val dataObj = json.getJSONObject("data")
            parseLicensePackage(dataObj)
        }
    }

    fun parseLicensePackage(dataObj: JSONObject): IssuedLicensePackage {
        val payloadObj = dataObj.getJSONObject("payload")
        val signature = dataObj.getString("signature")
        val wrappedKeyLib = dataObj.getString("wrappedKeyLib")
        val serverPublicKeyPem = dataObj.getString("serverPublicKeyPem")
        val canonicalPayloadJson = if (dataObj.has("canonicalPayloadJson")) dataObj.getString("canonicalPayloadJson") else null
        val serverTime = if (dataObj.has("serverTime")) dataObj.getLong("serverTime") else null

        return IssuedLicensePackage(
            payload = LicensePayload.fromJson(payloadObj),
            signature = signature,
            wrappedKeyLib = wrappedKeyLib,
            serverPublicKeyPem = serverPublicKeyPem,
            canonicalPayloadJson = canonicalPayloadJson,
            serverTime = serverTime
        )
    }

    suspend fun checkInLicense(
        baseUrl: String,
        licenseKey: String? = null,
        deviceFingerprint: String,
        hostId: String? = null,
        serialNumber: String? = null,
        appVersion: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
        challengeNonce: String? = null,
        certificateChainBase64: List<String>? = null,
        keySignatureBase64: String? = null
    ): JSONObject = withContext(Dispatchers.IO) {
        val cleanUrl = baseUrl.trim().removeSuffix("/")
        val payloadJson = JSONObject().apply {
            if (!licenseKey.isNullOrBlank()) put("licenseKey", licenseKey)
            put("deviceFingerprint", deviceFingerprint)
            if (hostId != null) put("hostId", hostId)
            if (!serialNumber.isNullOrBlank()) put("serialNumber", serialNumber)
            if (appVersion != null) put("appVersion", appVersion)
            if (latitude != null) put("latitude", latitude)
            if (longitude != null) put("longitude", longitude)
            if (!challengeNonce.isNullOrBlank()) put("challengeNonce", challengeNonce)
            if (!certificateChainBase64.isNullOrEmpty()) {
                put("certificateChainBase64", JSONArray(certificateChainBase64))
            }
            if (!keySignatureBase64.isNullOrBlank()) {
                put("keySignatureBase64", keySignatureBase64)
            }
        }

        val request = Request.Builder()
            .url("$cleanUrl/api/v1/license/checkin")
            .post(payloadJson.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string() ?: throw IOException("Respuesta vacía del servidor.")
            val json = JSONObject(bodyStr)

            if (!response.isSuccessful || !json.optBoolean("success", false)) {
                val errorMsg = json.optString("error", "Error en check-in HTTP ${response.code}")
                throw IOException(errorMsg)
            }

            json.getJSONObject("data")
        }
    }
}
