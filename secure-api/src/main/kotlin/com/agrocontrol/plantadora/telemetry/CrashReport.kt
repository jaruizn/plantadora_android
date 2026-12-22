package com.agrocontrol.plantadora.telemetry

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

data class CrashReport(
    val crashId: String = UUID.randomUUID().toString(),
    val licenseKey: String = "UNACTIVATED",
    val deviceFingerprint: String,
    val hostId: String? = null,
    val appVersion: String = "1.0",
    val osVersion: String,
    val deviceModel: String,
    val threadName: String = "main",
    val exceptionType: String,
    val message: String = "",
    val stackTrace: String,
    val breadcrumbs: List<String> = emptyList(),
    val occurredAt: String = currentIso8601()
) {
    fun toJson(): JSONObject {
        return JSONObject().apply {
            put("crashId", crashId)
            put("licenseKey", licenseKey)
            put("deviceFingerprint", deviceFingerprint)
            if (hostId != null) put("hostId", hostId)
            put("appVersion", appVersion)
            put("osVersion", osVersion)
            put("deviceModel", deviceModel)
            put("threadName", threadName)
            put("exceptionType", exceptionType)
            put("message", message)
            put("stackTrace", stackTrace)
            put("breadcrumbs", JSONArray(breadcrumbs))
            put("occurredAt", occurredAt)
        }
    }

    companion object {
        fun currentIso8601(): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date())
        }
    }
}
