package com.agrocontrol.plantadora.security

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlin.math.abs

class AntiRollbackManager internal constructor(
    private val securePrefs: SharedPreferences,
    private val elapsedRealtimeProvider: () -> Long
) {

    constructor(context: Context) : this(
        securePrefs = createEncryptedPrefs(context.applicationContext),
        elapsedRealtimeProvider = { SystemClock.elapsedRealtime() }
    )

    companion object {
        private const val PREFS_FILE = "newlic_secure_time_store"
        private const val KEY_LAST_WALL_TIME = "last_verified_wall_time"
        private const val KEY_LAST_ELAPSED_TIME = "last_elapsed_time"
        private const val TOLERANCE_WINDOW_MS = 15 * 60 * 1000L
        internal const val MIN_FLASH_PERSIST_INTERVAL_MS = 60 * 60 * 1000L

        private fun createEncryptedPrefs(appContext: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                appContext,
                PREFS_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
    }

    private var lastPersistedWallTimeMs: Long = securePrefs.getLong(KEY_LAST_WALL_TIME, 0L)
    private var inMemoryLastWallTimeMs: Long = lastPersistedWallTimeMs
    private var inMemoryLastElapsedMs: Long = securePrefs.getLong(KEY_LAST_ELAPSED_TIME, 0L)

    private var trustedAnchorWallTimeMs: Long = 0L
    private var trustedAnchorElapsedMs: Long = 0L
    private var trustedByGps: Boolean = false
    private var trustedByServer: Boolean = false

    @Synchronized
    fun hasTrustedTime(): Boolean = trustedByGps || trustedByServer

    @Synchronized
    fun getCurrentTrustedTimeMs(): Long? {
        if (!hasTrustedTime()) return null
        val elapsedDelta = (elapsedRealtimeProvider() - trustedAnchorElapsedMs).coerceAtLeast(0L)
        return trustedAnchorWallTimeMs + elapsedDelta
    }

    @Synchronized
    fun updateGpsTime(gpsUtcMillis: Long) {
        if (gpsUtcMillis <= 0L) return
        trustedAnchorWallTimeMs = gpsUtcMillis
        trustedAnchorElapsedMs = elapsedRealtimeProvider()
        trustedByGps = true
    }

    @Synchronized
    fun verifyAndUpdateTime(): Boolean {
        val currentWallTime = getCurrentTrustedTimeMs() ?: return true
        val currentElapsed = elapsedRealtimeProvider()

        val lastWallTime = maxOf(lastPersistedWallTimeMs, inMemoryLastWallTimeMs)
        val lastElapsed = inMemoryLastElapsedMs

        if (lastWallTime == 0L) {
            inMemoryLastWallTimeMs = currentWallTime
            inMemoryLastElapsedMs = currentElapsed
            maybePersistTimestamps(currentWallTime, currentElapsed, forcePersist = true)
            return true
        }

        if (currentWallTime < (lastWallTime - TOLERANCE_WINDOW_MS)) {
            return false
        }

        if (lastElapsed > 0L && currentElapsed >= lastElapsed) {
            val deltaElapsed = currentElapsed - lastElapsed
            val deltaWall = currentWallTime - lastWallTime
            if (deltaElapsed > TOLERANCE_WINDOW_MS && deltaWall < -TOLERANCE_WINDOW_MS) {
                return false
            }
        }

        if (currentWallTime > inMemoryLastWallTimeMs) {
            inMemoryLastWallTimeMs = currentWallTime
            inMemoryLastElapsedMs = currentElapsed
            maybePersistTimestamps(currentWallTime, currentElapsed, forcePersist = false)
        }

        return true
    }

    @Synchronized
    fun verifyAndAnchorServerTime(serverTimeSeconds: Long, maxSkewSeconds: Long = 86400L): Boolean {
        val serverWallTimeMs = serverTimeSeconds * 1000L
        val currentElapsed = elapsedRealtimeProvider()
        val gpsTimeMs = if (trustedByGps) getCurrentTrustedTimeMs() else null

        if (gpsTimeMs != null) {
            val gpsSeconds = gpsTimeMs / 1000L
            if (abs(gpsSeconds - serverTimeSeconds) > maxSkewSeconds) {
                return false
            }
        }

        val lastWallTime = maxOf(lastPersistedWallTimeMs, inMemoryLastWallTimeMs)
        if (lastWallTime > 0L && serverWallTimeMs < (lastWallTime - TOLERANCE_WINDOW_MS)) {
            return false
        }

        trustedAnchorWallTimeMs = serverWallTimeMs
        trustedAnchorElapsedMs = currentElapsed
        trustedByServer = true

        val anchorWallTimeMs = maxOf(gpsTimeMs ?: 0L, serverWallTimeMs)
        if (anchorWallTimeMs > inMemoryLastWallTimeMs) {
            inMemoryLastWallTimeMs = anchorWallTimeMs
            inMemoryLastElapsedMs = currentElapsed
            maybePersistTimestamps(anchorWallTimeMs, currentElapsed, forcePersist = true)
        }

        return true
    }

    private fun maybePersistTimestamps(wallTime: Long, elapsedTime: Long, forcePersist: Boolean) {
        val shouldPersist = lastPersistedWallTimeMs == 0L ||
            forcePersist ||
            (wallTime - lastPersistedWallTimeMs) >= MIN_FLASH_PERSIST_INTERVAL_MS

        if (shouldPersist && wallTime > lastPersistedWallTimeMs) {
            securePrefs.edit()
                .putLong(KEY_LAST_WALL_TIME, wallTime)
                .putLong(KEY_LAST_ELAPSED_TIME, elapsedTime)
                .apply()
            lastPersistedWallTimeMs = wallTime
        }
    }
}
