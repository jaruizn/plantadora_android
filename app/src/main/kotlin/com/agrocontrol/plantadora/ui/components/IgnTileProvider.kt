package com.agrocontrol.plantadora.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Proveedor ligero de teselas WMTS de ortofotos PNOA Máxima Actualidad (IGN España).
 *
 * - Proyección: GoogleMapsCompatible (EPSG:3857), teselas JPEG 256×256.
 * - Caché en dos niveles: memoria (LruCache ~16 MB) y disco (cacheDir/ign_tiles/pnoa, TTL 30 días).
 * - Descargas asíncronas fuera del hilo de renderizado y de UI.
 */
class IgnTileProvider(
    context: Context,
    private val onTileLoaded: () -> Unit
) {
    companion object {
        const val TILE_SIZE_PX = 256
        const val MIN_ZOOM = 1
        const val MAX_ZOOM = 19

        private const val CACHE_DIR_NAME = "ign_tiles/pnoa"
        private const val CACHE_TTL_MS = 30L * 24L * 60L * 60L * 1000L
        private const val MAX_DISK_CACHE_BYTES = 100L * 1024L * 1024L
        private const val RETRY_AFTER_FAILURE_MS = 30_000L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val USER_AGENT = "AGC-Plantadora-Android/1.0"
        private const val MEMORY_CACHE_BYTES = 16 * 1024 * 1024

        private fun buildTileUrl(z: Int, x: Int, y: Int): String =
            "https://www.ign.es/wmts/pnoa-ma" +
                "?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0" +
                "&LAYER=OI.OrthoimageCoverage&STYLE=default" +
                "&FORMAT=image/jpeg&TILEMATRIXSET=GoogleMapsCompatible" +
                "&TILEMATRIX=$z&TILEROW=$y&TILECOL=$x"
    }

    private val diskCacheDir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)

    private val memoryCache = object : LruCache<String, Bitmap>(MEMORY_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val inFlight: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val failedAtMs = ConcurrentHashMap<String, Long>()
    private val cleanupStarted = AtomicBoolean(false)

    private val executor = Executors.newFixedThreadPool(4) { runnable ->
        Thread {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            runnable.run()
        }.apply {
            name = "IgnTileLoader"
            isDaemon = true
        }
    }

    /**
     * Devuelve el Bitmap si ya está en memoria; en caso contrario lanza su carga desde
     * disco o red en segundo plano y devuelve null hasta que esté listo.
     */
    fun getTile(z: Int, x: Int, y: Int): Bitmap? {
        if (z !in MIN_ZOOM..MAX_ZOOM) return null
        val maxIndex = 1 shl z
        if (x !in 0 until maxIndex || y !in 0 until maxIndex) return null

        val key = "$z/$x/$y"
        memoryCache.get(key)?.let { return it }

        val now = System.currentTimeMillis()
        val lastFail = failedAtMs[key]
        if (lastFail != null && now - lastFail < RETRY_AFTER_FAILURE_MS) {
            return null
        }

        if (cleanupStarted.compareAndSet(false, true)) {
            executor.execute { runCatching { enforceDiskCacheLimit() } }
        }

        if (inFlight.add(key)) {
            executor.execute {
                try {
                    val bmp = loadFromDiskOrNetwork(z, x, y, key)
                    if (bmp != null) {
                        failedAtMs.remove(key)
                        memoryCache.put(key, bmp)
                        onTileLoaded()
                    } else {
                        failedAtMs[key] = System.currentTimeMillis()
                    }
                } catch (_: Exception) {
                    failedAtMs[key] = System.currentTimeMillis()
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return null
    }

    private fun loadFromDiskOrNetwork(z: Int, x: Int, y: Int, key: String): Bitmap? {
        val file = File(diskCacheDir, "$key.jpg")
        val now = System.currentTimeMillis()

        // 1. Caché en disco vigente
        if (file.exists() && file.length() > 0L) {
            val isFresh = now - file.lastModified() < CACHE_TTL_MS
            val cached = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (cached != null && isFresh) {
                return cached
            }
            // Si caducó pero falla la red (campo sin cobertura), devolvemos la copia antigua
            val downloaded = downloadTile(z, x, y, file)
            return downloaded ?: cached
        }

        // 2. Descarga directa del WMTS del IGN
        return downloadTile(z, x, y, file)
    }

    private fun downloadTile(z: Int, x: Int, y: Int, targetFile: File): Bitmap? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(buildTileUrl(z, x, y)).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null

            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null

            runCatching {
                targetFile.parentFile?.mkdirs()
                val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
                tmpFile.writeBytes(bytes)
                if (!tmpFile.renameTo(targetFile)) {
                    targetFile.writeBytes(bytes)
                    tmpFile.delete()
                }
            }
            bmp
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun enforceDiskCacheLimit() {
        if (!diskCacheDir.exists()) return
        val files = diskCacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".jpg") }.toList()
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= MAX_DISK_CACHE_BYTES) return

        for (file in files.sortedBy { it.lastModified() }) {
            if (totalBytes <= MAX_DISK_CACHE_BYTES * 8 / 10) break
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
            }
        }
    }
}
