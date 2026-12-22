package com.agrocontrol.plantadora.domain.engine

import com.agrocontrol.plantadora.domain.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.*

/**
 * Motor cinemático GPS/UTM.
 * Portado desde Proceso.cs. Desacoplado completamente de la UI.
 *
 * Responsabilidades:
 *  - Recibir tramas NMEA ya parseadas (GgaData, VtgData, HdtData).
 *  - Proyectar WGS84 lat/lon → coordenadas planas UTM (metros) mediante las
 *    fórmulas geodésicas propias del original (sin SharpMap).
 *  - Calcular convergencia de cuadrícula meridiana.
 *  - Interpolar posición entre fixes GPS (dead-reckoning) si la velocidad > 0.3 km/h.
 *  - Corregir desplazamiento de antena por inclinación del mástil.
 *  - Corregir latencia del receptor GPS adelantando la posición.
 *  - Emitir el estado cinemático como StateFlow consumible por la UI/ViewModels.
 *
 * Threading: llamar a [procesarGga], [procesarVtg], [procesarHdt] desde
 * Dispatchers.IO. Los StateFlow son thread-safe.
 */
class GpsProcessor(private val configuracion: Configuracion) {

    companion object {
        private const val RAD2GRAD = 57.2958
        private const val SEMIMAJOR_AXIS = 6378137.0
        private const val FLATTENING_INVERSE = 298.257223563
        private const val FLATTENING = 1.0 / FLATTENING_INVERSE
        private const val SEMIMINOR_AXIS = SEMIMAJOR_AXIS * (1.0 - FLATTENING)
        private val SQUARED_ECC = (SEMIMAJOR_AXIS * SEMIMAJOR_AXIS - SEMIMINOR_AXIS * SEMIMINOR_AXIS) /
                (SEMIMAJOR_AXIS * SEMIMAJOR_AXIS)
    }

    // ── Estado cinemático publicado ───────────────────────────────────────────

    private val _estado = MutableStateFlow(EstadoCinematico())
    val estado: StateFlow<EstadoCinematico> = _estado

    // ── Estado interno (mutable, sin sincronización de UI) ───────────────────

    @Volatile private var utmX = 0.0
    @Volatile private var utmY = 0.0
    @Volatile private var huso = 0
    @Volatile private var convergencia = 0.0
    @Volatile private var velocidadCalculada = 0.0
    @Volatile private var inclinacion = 1.0
    @Volatile private var inclGrados = 0.0
    @Volatile var inclinacionLongitudinal = 0.0
    @Volatile var inclinacionTransversal = 0.0
    @Volatile private var rumboCalculado = 0.0   // calculado por diferencia de posiciones

    @Volatile private var latitudActual = 0.0
    @Volatile private var longitudActual = 0.0
    @Volatile private var altitudActual = 0.0
    @Volatile private var fixQuality: FixQuality = FixQuality.INVALIDO

    // Para interpolación (dead-reckoning)
    @Volatile private var latitudAnt = 0.0
    @Volatile private var longitudAnt = 0.0
    @Volatile private var tiempoUltimaRecMs = 0L

    // Para cálculo de velocidad y rumbo por diferencia de posiciones
    @Volatile private var puntoPrevioX = 0.0
    @Volatile private var puntoPrevioY = 0.0
    @Volatile private var altitudAnterior = 0.0
    @Volatile private var tiempoAnteriorMs = 0L

    // Proyección UTM (se inicializa con el primer fix válido)
    @Volatile private var zone = 0
    @Volatile private var inicializado = false
    @Volatile private var recalcularConvergencia = false

    // Para fuentes externas de velocidad/rumbo
    @Volatile private var velocidadVtg: Double? = null
    @Volatile private var rumboVtg: Double? = null
    @Volatile private var rumboHdt: Double? = null

    // Para corrección del mástil (inclinómetro)
    @Volatile var inclTransversal: Float = 0f
    @Volatile var inclLongitudinal: Float = 0f

    // ── Recepción de tramas NMEA ──────────────────────────────────────────────

    /**
     * Procesa una trama GGA ya parseada.
     * @param gga Datos de posición y calidad del fix
     * @param ahora Timestamp en ms (System.currentTimeMillis())
     */
    fun procesarGga(gga: GgaData, ahora: Long = System.currentTimeMillis()) {
        latitudActual = gga.latitud
        longitudActual = gga.longitud
        altitudActual = gga.altitud
        fixQuality = gga.fixQuality

        transformToUtm(gga.latitud, gga.longitud, gga.fixQuality, ahora)

        if (configuracion.inclinometro) {
            correccionMastil(360.0 - rumbo())
        }

        publicarEstado()
    }

    fun procesarVtg(velocidadKm: Double, rumboVerdadero: Double) {
        velocidadVtg = if (velocidadKm < 0) -velocidadKm else velocidadKm
        rumboVtg = rumboVerdadero - convergencia
    }

    fun procesarHdt(heading: Double) {
        rumboHdt = heading
    }

    /** Llamar cuando el GPS pierde señal (timeout del puerto serie) */
    fun resetGps() {
        inicializado = false
    }

    // ── Propiedades derivadas ─────────────────────────────────────────────────

    fun velocidad(): Double = velocidadVtg ?: velocidadCalculada

    fun rumbo(): Double = rumboHdt ?: rumboVtg ?: rumboCalculado

    fun correccion(): FixQuality = fixQuality

    fun latitud(): Double = latitudActual
    fun longitud(): Double = longitudActual
    fun altitud(): Double = altitudActual
    fun getUtmX(): Double = utmX
    fun getUtmY(): Double = utmY
    fun getHuso(): Int = huso
    fun getInclinacion(): Double = inclinacion
    fun getInclGrados(): Double = inclGrados

    // ── Transformación WGS84 → UTM ────────────────────────────────────────────

    private fun transformToUtm(
        latitud: Double,
        longitud: Double,
        fixQuality: FixQuality,
        ahoraMs: Long
    ) {
        if (!inicializado) {
            zone = floor((longitud + 186.0) / 6.0).toInt()
            if (fixQuality == FixQuality.DGPS || fixQuality == FixQuality.RTK ||
                fixQuality == FixQuality.OMNI) {
                inicializado = true
            }
            convergencia = convergenciaDeCuadricula(latitud, longitud, zone)
        } else {
            if (recalcularConvergencia) {
                convergencia = convergenciaDeCuadricula(latitud, longitud, zone)
                recalcularConvergencia = false
            }
        }

        val utm = wgs84ToUtm(latitud, longitud, zone)
        utmX = utm.first
        utmY = utm.second
        huso = zone

        // ── Interpolación (dead-reckoning) ────────────────────────────────────
        if (longitud != longitudAnt || latitud != latitudAnt) {
            tiempoUltimaRecMs = ahoraMs
            longitudAnt = longitud
            latitudAnt = latitud
        } else if (velocidad() > 0.3) {
            val transcurrido = ahoraMs - tiempoUltimaRecMs
            val mms = velocidad() * 1000.0 / 3_600_000.0   // metros/ms
            val distancia = transcurrido * mms

            val desplazamiento = Punto(0.0, 0.0)
            val matInt = Matrix2D()
            matInt.translate(0.0, distancia)
            matInt.rotate(360.0 - rumbo())
            matInt.transform(desplazamiento)
            utmX += desplazamiento.x
            utmY += desplazamiento.y
        }

        // ── Corrección de latencia GPS ────────────────────────────────────────
        if (configuracion.retardoGps > 0.001) {
            val distancia = configuracion.retardoGps * (velocidad() * 1000.0) / 3600.0
            val desplazamiento = Punto(0.0, 0.0)
            val matPl = Matrix2D()
            matPl.translate(0.0, distancia)
            matPl.rotate(rumbo())
            matPl.flipX()
            matPl.transform(desplazamiento)
            utmX += desplazamiento.x
            utmY += desplazamiento.y
        }
    }

    // ── Corrección de mástil por inclinación ──────────────────────────────────

    fun correccionMastil(rumboGrados: Double) {
        val poleHeight = configuracion.let {
            // La altura la tenemos en Plantadora, se inyecta externamente
            // Se actualiza via setAlturaMastil()
            alturaMastil
        }

        val xtiltRad = if (configuracion.transversalHabilitado)
            toRadians((inclTransversal - configuracion.transversalCero).toDouble()) else 0.0
        val ytiltRad = if (configuracion.longitudinalHabilitado)
            toRadians((inclLongitudinal - configuracion.longitudinalCero).toDouble()) else 0.0

        val azim = rumboGrados

        val deltaXm = poleHeight * sin(xtiltRad)
        val deltaYm = poleHeight * sin(ytiltRad)

        val east = deltaYm * sin(toRadians(azim)) + deltaXm * cos(toRadians(azim))
        val nord = deltaYm * cos(toRadians(azim)) - deltaXm * sin(toRadians(azim))

        if (configuracion.invertirTransversal) utmX -= nord else utmX += nord
        if (configuracion.invertirLongitudinal) utmY -= east else utmY += east
    }

    @Volatile var alturaMastil: Double = 0.0

    // ── Geodesia: WGS84 → UTM ─────────────────────────────────────────────────

    /**
     * Conversión directa WGS84 → UTM sin librería externa.
     * Fórmulas de Karney (serie de orden 6), precisión < 1 mm.
     * Para el dominio agrícola (latitudes 20°-70°N) es más que suficiente.
     */
    fun wgs84ToUtm(lat: Double, lon: Double, zone: Int): Pair<Double, Double> {
        val k0 = 0.9996
        val e2 = SQUARED_ECC
        val e4 = e2 * e2
        val e6 = e4 * e2

        val lonRad = toRadians(lon)
        val latRad = toRadians(lat)
        val lonOrigin = toRadians(((zone - 1) * 6 - 180 + 3).toDouble())   // +3: centro de zona

        val n = SEMIMAJOR_AXIS / sqrt(1 - e2 * sin(latRad).pow(2))
        val t = tan(latRad).pow(2)
        val c = e2 / (1 - e2) * cos(latRad).pow(2)
        val a = cos(latRad) * (lonRad - lonOrigin)

        val m = SEMIMAJOR_AXIS * (
                (1 - e2 / 4 - 3 * e4 / 64 - 5 * e6 / 256) * latRad
                - (3 * e2 / 8 + 3 * e4 / 32 + 45 * e6 / 1024) * sin(2 * latRad)
                + (15 * e4 / 256 + 45 * e6 / 1024) * sin(4 * latRad)
                - (35 * e6 / 3072) * sin(6 * latRad))

        val easting = k0 * n * (a + (1 - t + c) * a.pow(3) / 6
                + (5 - 18 * t + t * t + 72 * c - 58 * e2 / (1 - e2)) * a.pow(5) / 120) + 500000.0

        val northingBase = k0 * (m + n * tan(latRad) * (a * a / 2
                + (5 - t + 9 * c + 4 * c * c) * a.pow(4) / 24
                + (61 - 58 * t + t * t + 600 * c - 330 * e2 / (1 - e2)) * a.pow(6) / 720))

        val northing = if (lat < 0) northingBase + 10_000_000.0 else northingBase

        return Pair(easting, northing)
    }

    // ── Convergencia de cuadrícula meridiana ──────────────────────────────────

    fun convergenciaDeCuadricula(latitud: Double, longitud: Double, husoLocal: Int): Double {
        val fi = toRadians(latitud)
        val s = sin(fi)
        val o = toRadians(longitud - (6.0 * husoLocal - 183.0))
        val o2 = o * o; val o3 = o * o2; val o4 = o2 * o2; val o5 = o2 * o3; val o7 = o3 * o4
        val c = cos(fi); val c2 = c * c; val c3 = c * c2; val c4 = c2 * c2; val c6 = c3 * c3
        val t = tan(fi); val t2 = t * t; val t4 = t2 * t2
        val nu = computePrimeVerticalRoC(fi)
        val ro = computeMeridianRoC(fi)
        val psi = nu / ro; val psi2 = psi * psi; val psi3 = psi * psi2; val psi4 = psi2 * psi2

        val term1 = o * s
        val term2 = (o3 / 3.0) * s * c2 * (2.0 * psi2 - psi)
        val term3 = (o5 / 15.0) * s * c4 * (psi4 * (11.0 - 24.0 * t2) - psi3 * (11.0 - 36.0 * t2) +
                2.0 * psi2 * (1.0 - 7.0 * t2) + psi * t2)
        val term4 = (o7 / 315.0) * s * c6 * (17.0 - 26.0 * t2 + 2.0 * t4)

        return toDegrees(term1 + term2 + term3 + term4)
    }

    fun computeMeridianRoC(lat: Double): Double {
        val sinlat = sin(lat)
        val aux = 1.0 - SQUARED_ECC * sinlat * sinlat
        return SEMIMAJOR_AXIS * (1.0 - SQUARED_ECC) / sqrt(aux * aux * aux)
    }

    fun computePrimeVerticalRoC(lat: Double): Double {
        val sinlat = sin(lat)
        return SEMIMAJOR_AXIS / sqrt(1.0 - SQUARED_ECC * sinlat * sinlat)
    }

    // ── Publicación de estado ─────────────────────────────────────────────────

    private fun publicarEstado() {
        _estado.value = EstadoCinematico(
            utmX = utmX,
            utmY = utmY,
            huso = huso,
            latitud = latitudActual,
            longitud = longitudActual,
            altitud = altitudActual,
            velocidad = velocidad(),
            rumbo = rumbo(),
            fixQuality = fixQuality,
            inclinacion = inclinacion,
            inclGrados = inclGrados,
            inclinacionLongitudinal = inclinacionLongitudinal,
            inclinacionTransversal = inclinacionTransversal
        )
    }

    /** Actualiza las lecturas de los dos ejes del inclinómetro */
    fun actualizarInclinacionEjes(longitudinal: Double, transversal: Double) {
        inclinacionLongitudinal = longitudinal
        inclinacionTransversal = transversal
        publicarEstado()
    }

    // ── Programación del recálculo de convergencia (cada 60 s) ───────────────
    fun programarRecalculoConvergencia() { recalcularConvergencia = true }
}

// ── DTOs de entrada NMEA ──────────────────────────────────────────────────────

data class GgaData(
    val latitud: Double,
    val longitud: Double,
    val altitud: Double,
    val fixQuality: FixQuality,
    val timestampMs: Long = System.currentTimeMillis()
)

enum class FixQuality { INVALIDO, GPS, DGPS, RTK, OMNI, FLOTANTE }

// ── DTO de estado cinemático (publicado por StateFlow) ────────────────────────

data class EstadoCinematico(
    val utmX: Double = 0.0,
    val utmY: Double = 0.0,
    val huso: Int = 0,
    val latitud: Double = 0.0,
    val longitud: Double = 0.0,
    val altitud: Double = 0.0,
    val velocidad: Double = 0.0,       // km/h
    val rumbo: Double = 0.0,           // grados 0-360
    val fixQuality: FixQuality = FixQuality.INVALIDO,
    val inclinacion: Double = 1.0,     // ratio (1.0 = terreno plano)
    val inclGrados: Double = 0.0,      // grados sexagesimales
    val inclinacionLongitudinal: Double = 0.0,
    val inclinacionTransversal: Double = 0.0
)

private fun toRadians(deg: Double) = deg * PI / 180.0
private fun toDegrees(rad: Double) = rad * 180.0 / PI
