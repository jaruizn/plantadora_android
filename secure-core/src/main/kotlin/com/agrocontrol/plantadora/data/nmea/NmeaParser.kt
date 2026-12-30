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

    private fun mergeDecimal(p: List<String>, start: Int, endExclusive: Int): String? {
        if (start < 0 || endExclusive <= start || endExclusive > p.size) return null
        return when (endExclusive - start) {
            1 -> p[start].trim().ifEmpty { null }
            2 -> {
                val integer = p[start].trim()
                val frac = p[start + 1].trim()
                if (integer.isEmpty() && frac.isEmpty()) null else "$integer.$frac"
            }
            else -> null
        }
    }

    private fun parseDecimalPair(
        p: List<String>,
        start: Int,
        endExclusive: Int
    ): Pair<Double?, Double?> {
        val count = endExclusive - start
        return when (count) {
            2 -> Pair(
                p[start].trim().toDoubleOrNull(),
                p[start + 1].trim().toDoubleOrNull()
            )
            4 -> Pair(
                mergeDecimal(p, start, start + 2)?.toDoubleOrNull(),
                mergeDecimal(p, start + 2, endExclusive)?.toDoubleOrNull()
            )
            3 -> Pair(
                mergeDecimal(p, start, start + 2)?.toDoubleOrNull(),
                p[start + 2].trim().toDoubleOrNull()
            )
            1 -> Pair(p[start].trim().toDoubleOrNull(), null)
            else -> Pair(null, null)
        }
    }

    private fun indexOfToken(p: List<String>, start: Int, endExclusive: Int, vararg targets: String): Int {
        val limit = endExclusive.coerceAtMost(p.size)
        for (i in start.coerceAtLeast(0) until limit) {
            val token = p[i].trim()
            if (targets.any { token.equals(it, ignoreCase = true) }) {
                return i
            }
        }
        return -1
    }

    private fun parsearGGA(p: List<String>): TramaGGA? {
        if (p.size < 10) return null
        return try {
            val latDirIdx = indexOfToken(p, 2, p.size, "N", "S")
            if (latDirIdx == -1) return null
            val lonDirIdx = indexOfToken(p, latDirIdx + 2, p.size, "E", "W")
            if (lonDirIdx == -1) return null

            val latStart = if (
                latDirIdx >= 4 &&
                p[latDirIdx - 2].trim().all { it.isDigit() } &&
                p[latDirIdx - 1].trim().all { it.isDigit() }
            ) {
                latDirIdx - 2
            } else {
                latDirIdx - 1
            }
            val timeStr = mergeDecimal(p, 1, latStart).orEmpty()
            val latStr = mergeDecimal(p, latStart, latDirIdx) ?: return null
            val lonStr = mergeDecimal(p, latDirIdx + 1, lonDirIdx) ?: return null

            val lat = parsearLatitud(latStr, p[latDirIdx]) ?: return null
            val lon = parsearLongitud(lonStr, p[lonDirIdx]) ?: return null

            val qualIdx = lonDirIdx + 1
            val satsIdx = lonDirIdx + 2
            if (qualIdx >= p.size) return null

            val quality = when (p[qualIdx].trim()) {
                "1" -> FixQuality.GPS
                "2" -> FixQuality.DGPS
                "4" -> FixQuality.RTK
                "5" -> FixQuality.FLOTANTE
                "6" -> FixQuality.OMNI
                else -> FixQuality.INVALIDO
            }
            val timeMs = strToTime(timeStr)
            val sats = p.getOrNull(satsIdx)?.trim()?.toIntOrNull() ?: 0

            val firstMIdx = indexOfToken(p, satsIdx + 1, p.size, "M")
            val hdop: Double
            val altitud: Double
            val undulation: Double
            val age: Double
            if (firstMIdx != -1) {
                val (h, a) = parseDecimalPair(p, satsIdx + 1, firstMIdx)
                hdop = h ?: 0.0
                altitud = a ?: 0.0
                val secondMIdx = indexOfToken(p, firstMIdx + 1, p.size, "M")
                if (secondMIdx != -1) {
                    undulation = mergeDecimal(p, firstMIdx + 1, secondMIdx)?.toDoubleOrNull() ?: 0.0
                    age = mergeDecimal(p, secondMIdx + 1, p.size - 1)?.toDoubleOrNull() ?: 0.0
                } else {
                    undulation = 0.0
                    age = 0.0
                }
            } else {
                hdop = p.getOrNull(satsIdx + 1)?.trim()?.toDoubleOrNull() ?: 0.0
                altitud = p.getOrNull(satsIdx + 2)?.trim()?.toDoubleOrNull() ?: 0.0
                undulation = p.getOrNull(satsIdx + 4)?.trim()?.toDoubleOrNull() ?: 0.0
                age = p.getOrNull(satsIdx + 6)?.trim()?.toDoubleOrNull() ?: 0.0
            }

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
            val isStandardWithK = p.size >= 9 && p[8].trim().equals("K", ignoreCase = true)
            if (isStandardWithK || p.size == 8) {
                val velocidadKm = p[7].trim().toDoubleOrNull() ?: return null
                val rumboVerdadero = p[1].trim().toDoubleOrNull() ?: 0.0
                return TramaVTG(rumboVerdadero = rumboVerdadero, velocidadKm = velocidadKm)
            }

            // Soporte para tramas con coma decimal (p. ej. $GPVTG,1,69,T,1,69,M,0,65,N,1,20,K*4E)
            val idxN = indexOfToken(p, 1, p.size, "N")
            if (idxN == -1) return null
            val idxK = indexOfToken(p, idxN + 1, p.size, "K")
            if (idxK == -1) return null
            val velocidadKm = mergeDecimal(p, idxN + 1, idxK)?.toDoubleOrNull() ?: return null
            val idxT = indexOfToken(p, 1, idxN, "T")
            val rumboVerdadero = if (idxT != -1) {
                mergeDecimal(p, 1, idxT)?.toDoubleOrNull() ?: 0.0
            } else {
                0.0
            }
            TramaVTG(rumboVerdadero = rumboVerdadero, velocidadKm = velocidadKm)
        } catch (_: Exception) {
            null
        }
    }

    private fun parsearHDT(p: List<String>): TramaHDT? {
        if (p.size < 2) return null
        return try {
            val idxT = indexOfToken(p, 1, p.size, "T")
            val headingStr = if (idxT != -1) mergeDecimal(p, 1, idxT) else p[1].trim()
            val heading = headingStr?.toDoubleOrNull() ?: return null
            TramaHDT(heading = heading)
        } catch (_: Exception) {
            null
        }
    }

    private fun parsearRMC(p: List<String>): TramaRMC? {
        if (p.size < 10) return null
        return try {
            val statusIdx = indexOfToken(p, 2, p.size, "A", "V")
            if (statusIdx == -1) return null
            val estado = p[statusIdx].trim()
            if (!estado.equals("A", ignoreCase = true)) return null

            val latDirIdx = indexOfToken(p, statusIdx + 2, p.size, "N", "S")
            if (latDirIdx == -1) return null
            val lonDirIdx = indexOfToken(p, latDirIdx + 2, p.size, "E", "W")
            if (lonDirIdx == -1) return null

            val timeStr = mergeDecimal(p, 1, statusIdx).orEmpty()
            val latStr = mergeDecimal(p, statusIdx + 1, latDirIdx) ?: return null
            val lonStr = mergeDecimal(p, latDirIdx + 1, lonDirIdx) ?: return null

            val lat = parsearLatitud(latStr, p[latDirIdx]) ?: return null
            val lon = parsearLongitud(lonStr, p[lonDirIdx]) ?: return null

            var dateIdx = -1
            for (i in (lonDirIdx + 2) until p.size) {
                val token = p[i].trim()
                if (token.length == 6 && token.all { it.isDigit() }) {
                    dateIdx = i
                    break
                }
            }

            val velocidadNudos: Double
            val rumbo: Double
            val dateStr: String
            if (dateIdx != -1) {
                val (vel, r) = parseDecimalPair(p, lonDirIdx + 1, dateIdx)
                velocidadNudos = vel ?: 0.0
                rumbo = r ?: 0.0
                dateStr = p[dateIdx]
            } else {
                velocidadNudos = p.getOrNull(lonDirIdx + 1)?.trim()?.toDoubleOrNull() ?: 0.0
                rumbo = p.getOrNull(lonDirIdx + 2)?.trim()?.toDoubleOrNull() ?: 0.0
                dateStr = p.getOrNull(lonDirIdx + 3).orEmpty()
            }

            val velocidadKm = velocidadNudos * 1.852
            val timeMs = strToTime(timeStr)
            val utcMillis = parsearRmcUtcMillis(timeStr, dateStr)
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
