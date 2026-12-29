package com.agrocontrol.plantadora.data.nmea

import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.GgaData
import com.agrocontrol.plantadora.domain.model.NmeaTrama
import com.agrocontrol.plantadora.domain.model.TramaGGA
import com.agrocontrol.plantadora.domain.model.TramaHDT
import com.agrocontrol.plantadora.domain.model.TramaRMC
import com.agrocontrol.plantadora.domain.model.TramaVTG
import com.agrocontrol.plantadora.secureapi.NmeaParserApi
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * Parser de tramas NMEA 0183 y validación de checksum (migrado de `niveladora_develop`).
 *
 * Tramas soportadas:
 *   $GxGGA : Fix de posición, calidad, satélites, HDOP, edad diferencial, tiempo
 *   $GxVTG : Velocidad y rumbo verdadero
 *   $GPHDT : Rumbo por compás/gyro
 *   $GxRMC : Posición, velocidad, rumbo y fecha/hora UTC
 */
object NmeaParser : NmeaParserApi {

    private const val MIN_VALID_GPS_YEAR = 2024
    private const val MAX_VALID_GPS_YEAR = 2079
    private const val CRC32_POLYNOMIAL: Long = 0xEDB88320L

    override fun parsear(linea: String): NmeaTrama? {
        val trimmed = linea.trim()
        if (!trimmed.startsWith("$")) return null
        if (!isChecksumOk(trimmed)) return null

        val partes = trimmed.substringBefore('*').split(',')
        if (partes.isEmpty()) return null

        return when {
            partes[0].endsWith("GGA") -> parsearGGA(partes)
            partes[0].endsWith("VTG") -> parsearVTG(partes)
            partes[0] == "\$GPHDT" -> parsearHDT(partes)
            partes[0].endsWith("RMC") -> parsearRMC(partes)
            else -> null
        }
    }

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
            val timeMs = strToTime(p.getOrNull(1).orEmpty())
            val sats = p.getOrNull(7)?.trim()?.toIntOrNull() ?: 0
            val hdop = p.getOrNull(8)?.trim()?.toDoubleOrNull() ?: 0.0
            val altitud = p.getOrNull(9)?.trim()?.toDoubleOrNull() ?: 0.0
            val undulation = p.getOrNull(11)?.trim()?.toDoubleOrNull() ?: 0.0
            val age = p.getOrNull(13)?.trim()?.toDoubleOrNull() ?: 0.0
            TramaGGA(
                data = GgaData(
                    latitud = lat,
                    longitud = lon,
                    altitud = altitud,
                    fixQuality = quality,
                    timeMs = timeMs,
                    sats = sats,
                    hdop = hdop,
                    age = age,
                    undulation = undulation
                )
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parsearVTG(p: List<String>): TramaVTG? {
        if (p.size < 8) return null
        return try {
            val rumboVerdadero = p[1].toDoubleOrNull() ?: return null
            val velocidadKm = p[7].toDoubleOrNull() ?: 0.0
            TramaVTG(rumboVerdadero = rumboVerdadero, velocidadKm = velocidadKm)
        } catch (_: Exception) {
            null
        }
    }

    private fun parsearHDT(p: List<String>): TramaHDT? {
        if (p.size < 2) return null
        return try {
            val heading = p[1].toDoubleOrNull() ?: return null
            TramaHDT(heading = heading)
        } catch (_: Exception) {
            null
        }
    }

    private fun parsearRMC(p: List<String>): TramaRMC? {
        if (p.size < 10) return null
        return try {
            val estado = p[2].trim()
            if (estado != "A") return null

            val lat = parsearLatitud(p[3], p[4]) ?: return null
            val lon = parsearLongitud(p[5], p[6]) ?: return null
            val velocidadNudos = p[7].toDoubleOrNull() ?: 0.0
            val velocidadKm = velocidadNudos * 1.852
            val rumbo = p[8].toDoubleOrNull() ?: 0.0
            val timeMs = strToTime(p[1])
            val utcMillis = parsearRmcUtcMillis(p[1], p[9])
            TramaRMC(
                latitud = lat,
                longitud = lon,
                velocidadKm = velocidadKm,
                rumbo = rumbo,
                timeMs = timeMs,
                utcMillis = utcMillis
            )
        } catch (_: Exception) {
            null
        }
    }

    fun strToTime(str: String): Int {
        val trimmed = str.trim()
        if (trimmed.length >= 6) {
            return try {
                val hour = trimmed.substring(0, 2).toInt()
                val min = trimmed.substring(2, 4).toInt()
                val sec = trimmed.substring(4, 6).toInt()
                val dotIdx = trimmed.indexOf('.')
                val mili = if (dotIdx >= 0 && dotIdx + 1 < trimmed.length) {
                    trimmed.substring(dotIdx + 1).take(3).padEnd(3, '0').toIntOrNull() ?: 0
                } else {
                    0
                }
                hour * 3600000 + min * 60000 + sec * 1000 + mili
            } catch (_: Exception) {
                0
            }
        }
        return 0
    }

    private fun parsearRmcUtcMillis(timeStr: String, dateStr: String): Long? {
        val cleanDate = dateStr.trim()
        val cleanTime = timeStr.trim()
        if (cleanDate.length != 6 || !cleanDate.all { it.isDigit() }) return null
        if (cleanTime.length < 6 || !cleanTime.substring(0, 6).all { it.isDigit() }) return null

        return try {
            val day = cleanDate.substring(0, 2).toInt()
            val month = cleanDate.substring(2, 4).toInt()
            val year = 2000 + cleanDate.substring(4, 6).toInt()
            if (year !in MIN_VALID_GPS_YEAR..MAX_VALID_GPS_YEAR) return null

            val hour = cleanTime.substring(0, 2).toInt()
            val minute = cleanTime.substring(2, 4).toInt()
            val secondRaw = cleanTime.substring(4, 6).toInt()
            if (hour !in 0..23 || minute !in 0..59 || secondRaw !in 0..60) return null
            val second = secondRaw.coerceAtMost(59)

            val dotIdx = cleanTime.indexOf('.')
            val millis = if (dotIdx >= 0 && dotIdx + 1 < cleanTime.length) {
                cleanTime.substring(dotIdx + 1).take(3).padEnd(3, '0').toIntOrNull() ?: return null
            } else {
                0
            }

            val cal = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                isLenient = false
                clear()
                set(GregorianCalendar.YEAR, year)
                set(GregorianCalendar.MONTH, month - 1)
                set(GregorianCalendar.DAY_OF_MONTH, day)
                set(GregorianCalendar.HOUR_OF_DAY, hour)
                set(GregorianCalendar.MINUTE, minute)
                set(GregorianCalendar.SECOND, second)
                set(GregorianCalendar.MILLISECOND, millis)
            }
            cal.timeInMillis
        } catch (_: Exception) {
            null
        }
    }

    private fun parsearLatitud(valor: String, hemisferio: String): Double? {
        return parsearCoordenadaNmea(valor, hemisferio, "S")
    }

    private fun parsearLongitud(valor: String, hemisferio: String): Double? {
        return parsearCoordenadaNmea(valor, hemisferio, "W")
    }

    /**
     * Convierte formato NMEA (d)ddmm.mmmm a grados decimales tomando los 2 dígitos
     * previos al punto decimal como minutos (idéntico a GpsHelper.GPSToDecimalDegrees),
     * evitando errores cuando faltan ceros a la izquierda (p. ej. "443.73" en lugar de "00443.73").
     */
    private fun parsearCoordenadaNmea(valor: String, hemisferio: String, signoNegativo: String): Double? {
        val clean = valor.trim()
        if (clean.isEmpty()) return null
        val dotIdx = clean.indexOf('.')
        val splitIdx = if (dotIdx >= 2) dotIdx - 2 else clean.length - 2
        if (splitIdx < 0) return null
        val grados = if (splitIdx == 0) 0 else clean.substring(0, splitIdx).toIntOrNull() ?: return null
        val minutos = clean.substring(splitIdx).toDoubleOrNull() ?: return null
        val dd = grados + minutos / 60.0
        return if (hemisferio.trim().equals(signoNegativo, ignoreCase = true)) -dd else dd
    }

    private fun crc32Value(i: Long): Long {
        var ulCRC = i
        for (j in 8 downTo 1) {
            ulCRC = if (ulCRC and 1 != 0L) (ulCRC ushr 1) xor CRC32_POLYNOMIAL else ulCRC ushr 1
        }
        return ulCRC
    }

    override fun isChecksumOk(linea: String): Boolean {
        val trimmed = linea.trim()
        if (trimmed.length < 4) return false
        return try {
            val line = trimmed.substring(1)
            val end = line.indexOf('*')
            if (end == -1) return false

            if (trimmed.startsWith("$")) {
                var checksum = 0
                for (i in 0 until end) {
                    checksum = checksum xor line[i].code
                }
                val hex = Integer.toHexString(checksum).padStart(2, '0').uppercase(Locale.US)
                hex == line.substring(end + 1).trim().uppercase(Locale.US)
            } else if (trimmed.startsWith("#")) {
                var ulCRC = 0L
                for (i in 0 until end) {
                    val ulTemp1 = (ulCRC ushr 8) and 0x00FFFFFFL
                    val ulTemp2 = crc32Value((ulCRC xor line[i].code.toLong()) and 0xFFL)
                    ulCRC = ulTemp1 xor ulTemp2
                }
                val hex = Integer.toHexString(ulCRC.toInt()).padStart(2, '0').lowercase(Locale.US)
                hex == line.substring(end + 1).trim().lowercase(Locale.US)
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }
}
