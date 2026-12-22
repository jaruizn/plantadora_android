package com.agrocontrol.plantadora.data.nmea

import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.GgaData
import com.agrocontrol.plantadora.domain.model.NmeaTrama
import com.agrocontrol.plantadora.domain.model.TramaGGA
import com.agrocontrol.plantadora.domain.model.TramaHDT
import com.agrocontrol.plantadora.domain.model.TramaRMC
import com.agrocontrol.plantadora.domain.model.TramaVTG
import com.agrocontrol.plantadora.secureapi.NmeaParserApi
import java.util.Calendar
import java.util.TimeZone

/**
 * Parser de tramas NMEA 0183.
 * Reemplaza la dependencia de SharpGis.SharpGps.
 *
 * Tramas soportadas:
 *   $GPGGA / $GNGGA : Fix de posición y calidad
 *   $GPVTG / $GNVTG : Velocidad y rumbo verdadero
 *   $GPHDT          : Rumbo por compás/gyro
 *   $GPRMC          : Posición y velocidad mínima recomendada (alternativa a GGA+VTG)
 */
object NmeaParser : NmeaParserApi {

    /**
     * Parsea una línea NMEA cruda y devuelve la trama identificada o null.
     * @param linea Línea de texto recibida del puerto serie (sin \r\n)
     */
    override fun parsear(linea: String): NmeaTrama? {
        val trimmed = linea.trim()
        if (!trimmed.startsWith("$")) return null
        if (!validarChecksum(trimmed)) return null

        val partes = trimmed.substringBefore('*').split(',')
        if (partes.isEmpty()) return null

        return when {
            partes[0].endsWith("GGA") -> parsearGGA(partes)
            partes[0].endsWith("VTG") -> parsearVTG(partes)
            partes[0] == "\$GPHDT"    -> parsearHDT(partes)
            partes[0].endsWith("RMC") -> parsearRMC(partes)
            else -> null
        }
    }

    // ── GGA: Global Positioning System Fix Data ───────────────────────────────

    private fun parsearGGA(p: List<String>): TramaGGA? {
        if (p.size < 10) return null
        return try {
            val lat = parsearLatitud(p[2], p[3]) ?: return null
            val lon = parsearLongitud(p[4], p[5]) ?: return null
            val quality = when (p[6].trim()) {
                "1" -> FixQuality.GPS
                "2" -> FixQuality.DGPS
                "4" -> FixQuality.RTK
                "5" -> FixQuality.FLOTANTE
                "6" -> FixQuality.OMNI
                else -> FixQuality.INVALIDO
            }
            val altitud = p[9].toDoubleOrNull() ?: 0.0
            TramaGGA(
                data = GgaData(latitud = lat, longitud = lon, altitud = altitud, fixQuality = quality)
            )
        } catch (_: Exception) { null }
    }

    // ── VTG: Track Made Good and Ground Speed ────────────────────────────────

    private fun parsearVTG(p: List<String>): TramaVTG? {
        if (p.size < 8) return null
        return try {
            val rumboVerdadero = p[1].toDoubleOrNull() ?: return null
            val velocidadKm = p[7].toDoubleOrNull() ?: 0.0
            TramaVTG(rumboVerdadero = rumboVerdadero, velocidadKm = velocidadKm)
        } catch (_: Exception) { null }
    }

    // ── HDT: Heading, True ────────────────────────────────────────────────────

    private fun parsearHDT(p: List<String>): TramaHDT? {
        if (p.size < 2) return null
        return try {
            val heading = p[1].toDoubleOrNull() ?: return null
            TramaHDT(heading = heading)
        } catch (_: Exception) { null }
    }

    // ── RMC: Recommended Minimum Specific GPS/Transit Data ───────────────────

    private fun parsearRMC(p: List<String>): TramaRMC? {
        if (p.size < 10) return null
        return try {
            val estado = p[2].trim()
            if (estado != "A") return null   // A=activo, V=void

            val lat = parsearLatitud(p[3], p[4]) ?: return null
            val lon = parsearLongitud(p[5], p[6]) ?: return null
            val velocidadNudos = p[7].toDoubleOrNull() ?: 0.0
            val velocidadKm = velocidadNudos * 1.852
            val rumbo = p[8].toDoubleOrNull() ?: 0.0
            val utcMillis = parsearRmcUtcMillis(p[1], p[9])
            TramaRMC(
                latitud = lat,
                longitud = lon,
                velocidadKm = velocidadKm,
                rumbo = rumbo,
                utcMillis = utcMillis
            )
        } catch (_: Exception) { null }
    }

    private fun parsearRmcUtcMillis(timeStr: String, dateStr: String): Long? {
        val t = timeStr.trim()
        val d = dateStr.trim()
        if (t.length < 6 || d.length != 6) return null
        val hour = t.substring(0, 2).toIntOrNull() ?: return null
        val minute = t.substring(2, 4).toIntOrNull() ?: return null
        val second = t.substring(4, 6).toIntOrNull() ?: return null
        val day = d.substring(0, 2).toIntOrNull() ?: return null
        val month = d.substring(2, 4).toIntOrNull() ?: return null
        val year = 2000 + (d.substring(4, 6).toIntOrNull() ?: return null)
        if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        if (month !in 1..12 || day !in 1..31) return null

        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }
        return cal.timeInMillis
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun parsearLatitud(valor: String, hemisferio: String): Double? {
        if (valor.isEmpty()) return null
        val grados = valor.substring(0, 2).toIntOrNull() ?: return null
        val minutos = valor.substring(2).toDoubleOrNull() ?: return null
        val dd = grados + minutos / 60.0
        return if (hemisferio.trim() == "S") -dd else dd
    }

    private fun parsearLongitud(valor: String, hemisferio: String): Double? {
        if (valor.isEmpty()) return null
        val grados = valor.substring(0, 3).toIntOrNull() ?: return null
        val minutos = valor.substring(3).toDoubleOrNull() ?: return null
        val dd = grados + minutos / 60.0
        return if (hemisferio.trim() == "W") -dd else dd
    }

    fun validarChecksum(linea: String): Boolean {
        val inicio = linea.indexOf('$')
        val fin = linea.indexOf('*')
        if (inicio < 0 || fin < 0 || fin >= linea.length - 2) return true  // sin checksum: aceptar
        val contenido = linea.substring(inicio + 1, fin)
        val checksumEsperado = linea.substring(fin + 1, fin + 3)
                .toIntOrNull(16) ?: return false
        val checksum = contenido.fold(0) { acc, c -> acc xor c.code }
        return checksum == checksumEsperado
    }
}
