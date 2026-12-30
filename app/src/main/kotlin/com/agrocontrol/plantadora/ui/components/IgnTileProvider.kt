package com.agrocontrol.plantadora.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.util.LruCache
import com.agrocontrol.plantadora.R
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Capas base opacas WMTS disponibles del IGN/IDEE España (GoogleMapsCompatible, EPSG:3857).
 * Se excluyen deliberadamente las capas transparentes de superposición.
 */
enum class IgnMapType(
    val labelResId: Int,
    val baseUrl: String,
    val layer: String,
    val format: String,
    val fileExt: String,
    val cacheFolder: String,
    val attributionResId: Int,
    val applyVeil: Boolean,
    val darkBackground: Boolean,
    val minZoom: Int = 1,
    val maxZoom: Int = 19
) {
    NONE(
        labelResId = R.string.mapa_tipo_ninguno,
        baseUrl = "",
        layer = "",
        format = "",
        fileExt = "",
        cacheFolder = "",
        attributionResId = 0,
        applyVeil = false,
        darkBackground = false
    ),
    PNOA(
        labelResId = R.string.mapa_tipo_pnoa,
        baseUrl = "https://www.ign.es/wmts/pnoa-ma",
        layer = "OI.OrthoimageCoverage",
        format = "image/jpeg",
        fileExt = "jpg",
        cacheFolder = "pnoa",
        attributionResId = R.string.mapa_ign_atribucion,
        applyVeil = true,
        darkBackground = true
    ),
    IGN_BASE_TODO(
        labelResId = R.string.mapa_tipo_base_todo,
        baseUrl = "https://www.ign.es/wmts/ign-base",
        layer = "IGNBaseTodo",
        format = "image/jpeg",
        fileExt = "jpg",
        cacheFolder = "ign_base_todo",
        attributionResId = R.string.mapa_ign_base_atribucion,
        applyVeil = false,
        darkBackground = false
    ),
    IGN_BASE_GRIS(
        labelResId = R.string.mapa_tipo_base_gris,
        baseUrl = "https://www.ign.es/wmts/ign-base",
        layer = "IGNBase-gris",
        format = "image/jpeg",
        fileExt = "jpg",
        cacheFolder = "ign_base_gris",
        attributionResId = R.string.mapa_ign_base_atribucion,
        applyVeil = false,
        darkBackground = false
    ),
    IGN_BASE_SIMPLIFICADO(
        labelResId = R.string.mapa_tipo_base_simplificado,
        baseUrl = "https://www.ign.es/wmts/ign-base",
        layer = "IGNBaseSimplificado",
        format = "image/png",
        fileExt = "png",
        cacheFolder = "ign_base_simplificado",
        attributionResId = R.string.mapa_ign_base_atribucion,
        applyVeil = false,
        darkBackground = false
    ),
    MTN_RASTER(
        labelResId = R.string.mapa_tipo_mtn,
        baseUrl = "https://www.ign.es/wmts/mapa-raster",
        layer = "MTN",
        format = "image/jpeg",
        fileExt = "jpg",
        cacheFolder = "mtn_raster",
        attributionResId = R.string.mapa_ign_mtn_atribucion,
        applyVeil = false,
        darkBackground = false
    ),
    MDT_RELIEVE(
        labelResId = R.string.mapa_tipo_mdt,
        baseUrl = "https://servicios.idee.es/wmts/mdt",
        layer = "Relieve",
        format = "image/jpeg",
        fileExt = "jpg",
        cacheFolder = "mdt_relieve",
        attributionResId = R.string.mapa_ign_mdt_atribucion,
        applyVeil = false,
        darkBackground = false
    );

    val isEnabled: Boolean get() = this != NONE

    companion object {
        fun fromConfigValue(value: String, legacyEnabled: Boolean): IgnMapType {
            if (value.isNotBlank()) {
                entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }?.let { return it }
            }
            return if (legacyEnabled) PNOA else NONE
        }
    }
}

/**
 * Proveedor ligero de teselas WMTS de mapas base del IGN/IDEE España.
 *
 * - Proyección: GoogleMapsCompatible (EPSG:3857), teselas 256×256 (JPEG o PNG según capa).
 * - Caché en dos niveles: memoria (LruCache ~16 MB) y disco (cacheDir/ign_tiles/<capa>, TTL 30 días).
 * - Descargas asíncronas fuera del hilo de renderizado y de UI.
 */
class IgnTileProvider(
    context: Context,
    private val onTileLoaded: () -> Unit
) {
    companion object {
        const val TILE_SIZE_PX = 256

        private const val CACHE_ROOT_DIR_NAME = "ign_tiles"
        private const val CACHE_TTL_MS = 30L * 24L * 60L * 60L * 1000L
        private const val MAX_DISK_CACHE_BYTES = 100L * 1024L * 1024L
        private const val RETRY_AFTER_FAILURE_MS = 30_000L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val USER_AGENT = "AGC-Plantadora-Android/1.0"
        private const val MEMORY_CACHE_BYTES = 16 * 1024 * 1024

        private fun buildTileUrl(mapType: IgnMapType, z: Int, x: Int, y: Int): String =
            mapType.baseUrl +
                "?SERVICE=WMTS&REQUEST=GetTile&VERSION=1.0.0" +
                "&LAYER=${mapType.layer}&STYLE=default" +
                "&FORMAT=${mapType.format}&TILEMATRIXSET=GoogleMapsCompatible" +
                "&TILEMATRIX=$z&TILEROW=$y&TILECOL=$x"
    }

    private val diskCacheBaseDir = File(context.applicationContext.cacheDir, CACHE_ROOT_DIR_NAME)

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
    fun getTile(mapType: IgnMapType, z: Int, x: Int, y: Int): Bitmap? {
        if (!mapType.isEnabled || z !in mapType.minZoom..mapType.maxZoom) return null
        val maxIndex = 1 shl z
        if (x !in 0 until maxIndex || y !in 0 until maxIndex) return null

        val key = "${mapType.name}/$z/$x/$y"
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
                    val bmp = loadFromDiskOrNetwork(mapType, z, x, y)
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

    private fun loadFromDiskOrNetwork(mapType: IgnMapType, z: Int, x: Int, y: Int): Bitmap? {
        val file = File(diskCacheBaseDir, "${mapType.cacheFolder}/$z/$x/$y.${mapType.fileExt}")
        val now = System.currentTimeMillis()

        // 1. Caché en disco vigente
        if (file.exists() && file.length() > 0L) {
            val isFresh = now - file.lastModified() < CACHE_TTL_MS
            val cached = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
            if (cached != null && isFresh) {
                return cached
            }
            // Si caducó pero falla la red (campo sin cobertura), devolvemos la copia antigua
            val downloaded = downloadTile(mapType, z, x, y, file)
            return downloaded ?: cached
        }

        // 2. Descarga directa del WMTS del IGN
        return downloadTile(mapType, z, x, y, file)
    }

    private fun downloadTile(mapType: IgnMapType, z: Int, x: Int, y: Int, targetFile: File): Bitmap? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(buildTileUrl(mapType, z, x, y)).openConnection() as HttpURLConnection).apply {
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
        if (!diskCacheBaseDir.exists()) return
        val files = diskCacheBaseDir.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".jpg") || it.name.endsWith(".png")) }
            .toList()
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
