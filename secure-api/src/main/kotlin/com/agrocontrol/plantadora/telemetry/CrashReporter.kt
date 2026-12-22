package com.agrocontrol.plantadora.telemetry

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import com.agrocontrol.plantadora.security.KeyAttestationManager
import com.agrocontrol.plantadora.security.LicenseManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit

object CrashReporter {

    private const val TAG = "CrashReporter"
    private const val CRASH_DIR_NAME = "crash_reports"
    private const val MAX_BREADCRUMBS = 30

    private var appContext: Context? = null
    private var defaultHandler: Thread.UncaughtExceptionHandler? = null
    private val breadcrumbsDeque = ConcurrentLinkedDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun init(context: Context) {
        val ctx = context.applicationContext
        this.appContext = ctx

        val currentHandler = Thread.getDefaultUncaughtExceptionHandler()
        if (currentHandler !is PlantadoraExceptionHandler) {
            defaultHandler = currentHandler
            Thread.setDefaultUncaughtExceptionHandler(PlantadoraExceptionHandler())
            Log.i(TAG, "Plantadora CrashReporter Offline-First inicializado.")
        }
    }

    fun addBreadcrumb(message: String) {
        try {
            val timestamp = timeFormat.format(Date())
            breadcrumbsDeque.addLast("[$timestamp] $message")
            while (breadcrumbsDeque.size > MAX_BREADCRUMBS) {
                breadcrumbsDeque.pollFirst()
            }
        } catch (_: Exception) {
        }
    }

    private fun getCrashDirectory(context: Context): File {
        val dir = File(context.filesDir, CRASH_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun captureLogcatTail(lines: Int = 100): String {
        return try {
            val process = Runtime.getRuntime().exec("logcat -d -t $lines")
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val log = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                log.append(line).append('\n')
            }
            log.toString()
        } catch (_: Exception) {
            ""
        }
    }

    private fun buildCrashReport(throwable: Throwable, thread: Thread): CrashReport {
        val ctx = appContext
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val logcat = captureLogcatTail(100)

        val fullTrace = buildString {
            appendLine(sw.toString().trimEnd())
            appendLine("\n--- Contexto Plantadora ---")
            appendLine("Fecha: ${Calendar.getInstance().time}")
            if (logcat.isNotBlank()) {
                appendLine("\n--- Logcat (últimas líneas) ---")
                append(logcat)
            }
        }

        var licenseKey = "UNACTIVATED"
        var deviceFingerprint = "UNKNOWN"
        var hostId: String? = null
        var appVersion = "1.0"

        if (ctx != null) {
            try {
                val payload = LicenseManager.getInstance(ctx).getLoadedPayload()
                if (payload != null && payload.licenseKey.isNotEmpty()) {
                    licenseKey = payload.licenseKey
                }
            } catch (_: Exception) {}

            try {
                val att = KeyAttestationManager(ctx)
                hostId = att.getHardwareHostId()
                deviceFingerprint = att.getDeviceFingerprint()
            } catch (_: Exception) {}

            try {
                val pInfo = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                val code = PackageInfoCompat.getLongVersionCode(pInfo)
                appVersion = "${pInfo.versionName ?: "1.0"}.$code"
            } catch (_: Exception) {}
        }

        return CrashReport(
            crashId = UUID.randomUUID().toString(),
            licenseKey = licenseKey,
            deviceFingerprint = deviceFingerprint,
            hostId = hostId,
            appVersion = appVersion,
            osVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            threadName = thread.name,
            exceptionType = throwable.javaClass.name,
            message = throwable.message ?: throwable.javaClass.simpleName,
            stackTrace = fullTrace,
            breadcrumbs = ArrayList(breadcrumbsDeque),
            occurredAt = CrashReport.currentIso8601()
        )
    }

    fun persistCrashLocally(report: CrashReport): Boolean {
        val ctx = appContext ?: return false
        return try {
            val dir = getCrashDirectory(ctx)
            val fileName = "crash_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.json"
            val file = File(dir, fileName)
            FileOutputStream(file).use { fos ->
                fos.write(report.toJson().toString(2).toByteArray(Charsets.UTF_8))
                fos.flush()
                fos.fd.sync()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error persistiendo informe de crash: ${e.message}", e)
            false
        }
    }

    fun getPendingCrashesCount(): Int {
        val ctx = appContext ?: return 0
        val files = getCrashDirectory(ctx).listFiles { _, name ->
            name.startsWith("crash_") && name.endsWith(".json")
        }
        return files?.size ?: 0
    }

    suspend fun syncPendingCrashes(
        serverUrl: String = appContext?.let { LicenseManager.getInstance(it).getServerUrl() }
            ?: LicenseManager.DEFAULT_SERVER_URL
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val ctx = appContext ?: return@withContext Pair(0, 0)
        val dir = getCrashDirectory(ctx)
        val files = dir.listFiles { _, name ->
            name.startsWith("crash_") && name.endsWith(".json")
        } ?: return@withContext Pair(0, 0)

        if (files.isEmpty()) return@withContext Pair(0, 0)

        val cleanBaseUrl = serverUrl.trim().removeSuffix("/")
        var sentCount = 0
        var failedCount = 0

        for (file in files) {
            val jsonObj = try {
                JSONObject(file.readText(Charsets.UTF_8))
            } catch (_: Exception) {
                file.delete()
                continue
            }

            val request = Request.Builder()
                .url("$cleanBaseUrl/api/v1/telemetry/crash")
                .post(jsonObj.toString().toRequestBody(jsonMediaType))
                .build()

            try {
                httpClient.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string() ?: ""
                    val resJson = try { JSONObject(bodyStr) } catch (_: Exception) { null }
                    if (response.isSuccessful && resJson?.optBoolean("success", false) == true) {
                        file.delete()
                        sentCount++
                    } else {
                        failedCount++
                    }
                }
            } catch (_: Exception) {
                failedCount++
            }
        }

        Pair(sentCount, failedCount)
    }

    private class PlantadoraExceptionHandler : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, throwable: Throwable) {
            try {
                addBreadcrumb("FATAL CRASH [${thread.name}]: ${throwable.javaClass.simpleName}: ${throwable.message}")
                val report = buildCrashReport(throwable, thread)
                persistCrashLocally(report)
            } catch (_: Throwable) {
            } finally {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}
