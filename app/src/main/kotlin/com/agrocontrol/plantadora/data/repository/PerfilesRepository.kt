package com.agrocontrol.plantadora.data.repository

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.agrocontrol.plantadora.domain.model.Campo
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.domain.model.Punto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * Repositorio de persistencia de perfiles: Patrones, Plantadoras, Campos y Configuracion.
 *
 * Almacena todos los archivos JSON en el almacenamiento externo dentro de un directorio
 * "Plantadora" creado a partir de la carpeta seleccionada por el usuario mediante
 * Storage Access Framework (ACTION_OPEN_DOCUMENT_TREE):
 *
 *   <Carpeta seleccionada>/Plantadora/
 *     ├── patrones/       → archivos *.json de Patron
 *     ├── plantadoras/    → archivos *.json de Plantadora
 *     ├── campos/         → archivos *.json de Campo
 *     ├── configuracion.json
 *     └── configuracion.bak
 */
class PerfilesRepository(context: Context) {

    companion object {
        private const val TAG = "PerfilesRepository"
        private const val PREFS_NAME = "plantadora_storage_prefs"
        private const val KEY_TREE_URI = "external_tree_uri"
        const val CARPETA_PLANTADORA = "Plantadora"
        private const val CARPETA_PATRONES = "patrones"
        private const val CARPETA_MALLAS = "mallas"
        private const val CARPETA_PLANTADORAS = "plantadoras"
        private const val CARPETA_CAMPOS = "campos"
        private const val CONFIG_FILE = "configuracion.json"
        private const val CONFIG_BAK = "configuracion.bak"
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ── Permisos y carpeta externa ────────────────────────────────────────────

    fun tienePermisosAlmacenamiento(): Boolean {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.S_V2) {
            return true
        }
        val readGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        val writeGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        return readGranted && writeGranted
    }

    fun tieneCarpetaSeleccionada(): Boolean {
        val uriStr = prefs.getString(KEY_TREE_URI, null) ?: return false
        val treeUri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return false

        val tienePermisoPersistente = appContext.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isReadPermission && perm.isWritePermission
        }
        if (!tienePermisoPersistente) return false

        val rootDoc = DocumentFile.fromTreeUri(appContext, treeUri) ?: return false
        return rootDoc.exists() && rootDoc.canWrite()
    }

    /**
     * Persiste el acceso a la carpeta seleccionada por el usuario y crea el
     * directorio "Plantadora" junto con sus subcarpetas.
     */
    suspend fun configurarCarpetaExterna(treeUri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            appContext.contentResolver.takePersistableUriPermission(treeUri, flags)

            val rootDoc = DocumentFile.fromTreeUri(appContext, treeUri) ?: return@withContext false
            if (!rootDoc.exists() || !rootDoc.canWrite()) return@withContext false

            val plantadoraDir = rootDoc.findFile(CARPETA_PLANTADORA)?.takeIf { it.isDirectory }
                ?: rootDoc.createDirectory(CARPETA_PLANTADORA)
                ?: return@withContext false

            listOf(CARPETA_PATRONES, CARPETA_MALLAS, CARPETA_PLANTADORAS, CARPETA_CAMPOS).forEach { sub ->
                if (plantadoraDir.findFile(sub)?.takeIf { it.isDirectory } == null) {
                    plantadoraDir.createDirectory(sub)
                }
            }

            prefs.edit().putString(KEY_TREE_URI, treeUri.toString()).apply()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error configurando carpeta externa: ${e.message}", e)
            false
        }
    }

    private fun obtenerPlantadoraDir(): DocumentFile? {
        val uriStr = prefs.getString(KEY_TREE_URI, null) ?: return null
        val treeUri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
        val rootDoc = DocumentFile.fromTreeUri(appContext, treeUri) ?: return null
        if (!rootDoc.exists() || !rootDoc.canWrite()) return null

        return rootDoc.findFile(CARPETA_PLANTADORA)?.takeIf { it.isDirectory }
            ?: rootDoc.createDirectory(CARPETA_PLANTADORA)
    }

    private fun obtenerSubcarpeta(nombre: String): DocumentFile? {
        val plantadoraDir = obtenerPlantadoraDir() ?: return null
        return plantadoraDir.findFile(nombre)?.takeIf { it.isDirectory }
            ?: plantadoraDir.createDirectory(nombre)
    }

    private fun escribirTexto(dir: DocumentFile, nombreArchivo: String, contenido: String) {
        val archivo = dir.findFile(nombreArchivo)?.takeIf { it.isFile }
            ?: dir.createFile("*/*", nombreArchivo)
            ?: throw IOException("No se pudo crear el archivo $nombreArchivo")

        appContext.contentResolver.openOutputStream(archivo.uri, "wt")?.use { out ->
            out.write(contenido.toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: throw IOException("No se pudo abrir flujo de escritura para $nombreArchivo")
    }

    private fun leerTexto(dir: DocumentFile, nombreArchivo: String): String? {
        val archivo = dir.findFile(nombreArchivo)?.takeIf { it.isFile } ?: return null
        return appContext.contentResolver.openInputStream(archivo.uri)?.use { input ->
            input.bufferedReader(Charsets.UTF_8).readText()
        }
    }

    // ── Configuración ─────────────────────────────────────────────────────────

    suspend fun guardarConfiguracion(config: Configuracion) = withContext(Dispatchers.IO) {
        val dir = obtenerPlantadoraDir() ?: run {
            Log.w(TAG, "No hay carpeta externa seleccionada; no se guardó configuracion.json")
            return@withContext
        }
        val contenido = json.encodeToString(config)
        // Doble escritura (redundancia ante corte de alimentación del tractor)
        escribirTexto(dir, CONFIG_FILE, contenido)
        escribirTexto(dir, CONFIG_BAK, contenido)
    }

    suspend fun leerConfiguracion(): Configuracion = withContext(Dispatchers.IO) {
        val dir = obtenerPlantadoraDir() ?: return@withContext Configuracion()
        try {
            val textoPrincipal = leerTexto(dir, CONFIG_FILE)
            if (textoPrincipal != null) {
                json.decodeFromString<Configuracion>(textoPrincipal)
            } else {
                val textoBak = leerTexto(dir, CONFIG_BAK)
                if (textoBak != null) json.decodeFromString<Configuracion>(textoBak)
                else Configuracion()
            }
        } catch (_: Exception) {
            // Si el archivo está corrupto, intentar el backup
            try {
                val textoBak = leerTexto(dir, CONFIG_BAK)
                if (textoBak != null) json.decodeFromString<Configuracion>(textoBak)
                else Configuracion()
            } catch (_: Exception) {
                Configuracion()
            }
        }
    }

    // ── Patrones ──────────────────────────────────────────────────────────────

    suspend fun guardarPatron(patron: Patron) = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PATRONES) ?: return@withContext
        escribirTexto(dir, "${patron.nombre}.json", json.encodeToString(patron))
    }

    suspend fun leerPatron(nombre: String): Patron? = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PATRONES) ?: return@withContext null
        val contenido = leerTexto(dir, nombre) ?: return@withContext null
        try {
            val patron = json.decodeFromString<Patron>(contenido)
            patron.restaurarMatriz()
            patron
        } catch (_: Exception) {
            null
        }
    }

    suspend fun listarPatrones(): List<String> = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PATRONES) ?: return@withContext emptyList()
        dir.listFiles()
            .filter { it.isFile && it.name?.endsWith(".json", ignoreCase = true) == true }
            .mapNotNull { it.name?.substringBeforeLast('.') }
            .sorted()
    }

    suspend fun borrarPatron(nombre: String): Boolean = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PATRONES) ?: return@withContext false
        borrarMallaXyz("$nombre.xyz")
        dir.findFile("$nombre.json")?.delete() == true
    }

    // ── Mallas XYZ importadas ─────────────────────────────────────────────────

    suspend fun guardarMallaXyz(nombreArchivo: String, puntos: List<Punto>) = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_MALLAS) ?: return@withContext
        escribirTexto(dir, nombreArchivo, com.agrocontrol.plantadora.domain.MallaXyz.formatear(puntos))
    }

    suspend fun leerMallaXyz(nombreArchivo: String, husoDefecto: Int = 0): List<Punto> = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_MALLAS) ?: return@withContext emptyList()
        val contenido = leerTexto(dir, nombreArchivo) ?: return@withContext emptyList()
        com.agrocontrol.plantadora.domain.MallaXyz.parsearLineas(contenido.lineSequence(), husoDefecto)
    }

    suspend fun borrarMallaXyz(nombreArchivo: String): Boolean = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_MALLAS) ?: return@withContext false
        dir.findFile(nombreArchivo)?.delete() == true
    }

    suspend fun leerLineasDesdeUri(uri: Uri): List<String> = withContext(Dispatchers.IO) {
        appContext.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
            reader.readLines()
        } ?: emptyList()
    }

    // ── Plantadoras ───────────────────────────────────────────────────────────

    suspend fun guardarPlantadora(plantadora: Plantadora) = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PLANTADORAS) ?: return@withContext
        escribirTexto(dir, "${plantadora.nombre}.json", json.encodeToString(plantadora))
    }

    suspend fun leerPlantadora(nombre: String): Plantadora? = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PLANTADORAS) ?: return@withContext null
        val contenido = leerTexto(dir, nombre) ?: return@withContext null
        try {
            json.decodeFromString<Plantadora>(contenido)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun listarPlantadoras(): List<String> = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PLANTADORAS) ?: return@withContext emptyList()
        dir.listFiles()
            .filter { it.isFile && it.name?.endsWith(".json", ignoreCase = true) == true }
            .mapNotNull { it.name?.substringBeforeLast('.') }
            .sorted()
    }

    suspend fun borrarPlantadora(nombre: String): Boolean = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_PLANTADORAS) ?: return@withContext false
        dir.findFile("$nombre.json")?.delete() == true
    }

    // ── Campos ────────────────────────────────────────────────────────────────

    suspend fun guardarCampo(campo: Campo) = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_CAMPOS) ?: return@withContext
        escribirTexto(dir, "${campo.nombre}.json", json.encodeToString(campo))
    }

    suspend fun leerCampo(nombre: String): Campo? = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_CAMPOS) ?: return@withContext null
        val contenido = leerTexto(dir, nombre) ?: return@withContext null
        try {
            json.decodeFromString<Campo>(contenido)
        } catch (_: Exception) {
            null
        }
    }

    suspend fun listarCampos(): List<String> = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_CAMPOS) ?: return@withContext emptyList()
        dir.listFiles()
            .filter { it.isFile && it.name?.endsWith(".json", ignoreCase = true) == true }
            .mapNotNull { it.name?.substringBeforeLast('.') }
            .sorted()
    }

    suspend fun borrarCampo(nombre: String): Boolean = withContext(Dispatchers.IO) {
        val dir = obtenerSubcarpeta(CARPETA_CAMPOS) ?: return@withContext false
        dir.findFile("$nombre.json")?.delete() == true
    }

    // ── Exportación / Importación ─────────────────────────────────────────────

    suspend fun exportarTodo(destinoDir: File) = withContext(Dispatchers.IO) {
        val plantadoraDir = obtenerPlantadoraDir() ?: return@withContext
        for (subName in listOf(CARPETA_PATRONES, CARPETA_MALLAS, CARPETA_PLANTADORAS, CARPETA_CAMPOS)) {
            val origenSub = plantadoraDir.findFile(subName)?.takeIf { it.isDirectory } ?: continue
            val destSubdir = File(destinoDir, subName).also { it.mkdirs() }
            origenSub.listFiles().filter { it.isFile && it.name != null }.forEach { doc ->
                appContext.contentResolver.openInputStream(doc.uri)?.use { input ->
                    File(destSubdir, doc.name!!).outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
        val configDoc = plantadoraDir.findFile(CONFIG_FILE)?.takeIf { it.isFile }
        if (configDoc != null) {
            appContext.contentResolver.openInputStream(configDoc.uri)?.use { input ->
                File(destinoDir, CONFIG_FILE).outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    suspend fun importarTodo(origenDir: File) = withContext(Dispatchers.IO) {
        for (subName in listOf(CARPETA_PATRONES, CARPETA_MALLAS, CARPETA_PLANTADORAS, CARPETA_CAMPOS)) {
            val origen = File(origenDir, subName)
            val destSub = obtenerSubcarpeta(subName) ?: continue
            origen.listFiles()?.filter { it.isFile }?.forEach { file ->
                escribirTexto(destSub, file.name, file.readText(Charsets.UTF_8))
            }
        }
        val origenConfig = File(origenDir, CONFIG_FILE)
        val plantadoraDir = obtenerPlantadoraDir()
        if (origenConfig.exists() && plantadoraDir != null) {
            escribirTexto(plantadoraDir, CONFIG_FILE, origenConfig.readText(Charsets.UTF_8))
        }
    }
}
