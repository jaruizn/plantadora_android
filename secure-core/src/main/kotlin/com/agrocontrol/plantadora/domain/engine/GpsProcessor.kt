package com.agrocontrol.plantadora.domain.engine

import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.EstadoCinematico
import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.GgaData
import com.agrocontrol.plantadora.domain.model.Matrix2D
import com.agrocontrol.plantadora.domain.model.PointD
import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.domain.model.Vector3D
import com.agrocontrol.plantadora.secureapi.GpsProcessorApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Motor cinemático GPS/UTM con transformación 3D del punto de plantado.
 *
 * Responsabilidades:
 *  - Proyectar WGS84 lat/lon → coordenadas planas UTM (metros).
 *  - Calcular rumbo suavizado mediante [AngleBuffer] (migrado de `niveladora_develop`).
 *  - Interpolar posición entre fixes GPS (dead-reckoning) si la velocidad > 0.3 km/h.
 *  - Corregir latencia del receptor GPS adelantando la posición.
 *  - Aplicar el desplazamiento XYZ del punto de plantado y la corrección de inclinómetro
 *    (roll/pitch por CANbus) mediante [VehicleTransform].
 */
class GpsProcessor(
    @Volatile private var configuracion: Configuracion
) : GpsProcessorApi {

    companion object {
        private const val SEMIMAJOR_AXIS = 6378137.0
        private const val FLATTENING_INVERSE = 298.257223563
        private const val FLATTENING = 1.0 / FLATTENING_INVERSE
        private const val SEMIMINOR_AXIS = SEMIMAJOR_AXIS * (1.0 - FLATTENING)
        private val SQUARED_ECC = (SEMIMAJOR_AXIS * SEMIMAJOR_AXIS - SEMIMINOR_AXIS * SEMIMINOR_AXIS) /
            (SEMIMAJOR_AXIS * SEMIMAJOR_AXIS)
        private const val EXTERNAL_SPEED_TIMEOUT_MS = 2_000L
        private const val STATIONARY_TIMEOUT_MS = 2_000L
        private const val MS_PER_DAY = 86_400_000
    }

    private val _estado = MutableStateFlow(EstadoCinematico())
    override val estado: StateFlow<EstadoCinematico> = _estado

    // Coordenadas UTM base del último fix GGA real (sin extrapolación)
    @Volatile private var xGpsBase = 0.0
    @Volatile private var yGpsBase = 0.0

    // Coordenadas UTM de la antena GPS (tras extrapolación/latencia)
    @Volatile private var xGps = 0.0
    @Volatile private var yGps = 0.0
    @Volatile private var zGps = 0.0
    private val stateLock = Any()

    // Coordenadas UTM corregidas del punto de plantado
    @Volatile private var utmX = 0.0
    @Volatile private var utmY = 0.0
    @Volatile private var altitudActual = 0.0

    @Volatile private var huso = 0
    @Volatile private var convergencia = 0.0
    @Volatile private var velocidadCalculada = 0.0
    @Volatile private var rumboCalculado = 0.0

    @Volatile private var latitudActual = 0.0
    @Volatile private var longitudActual = 0.0
    @Volatile private var fixQuality: FixQuality = FixQuality.INVALIDO
    @Volatile private var sats = 0
    @Volatile private var age = 0.0

    // Cálculo de rumbo (AngleBuffer de niveladora_develop)
    private val angleBuffer = AngleBuffer(configuracion.medidasRumbo.coerceIn(1, 100))
    private var puntoAnteriorRumbo = PointD()
    private var tiempoAnteriorRumboMs = 0
    private var tiempoAnteriorRumboAhoraMs = 0L
    private var hasPrevRumboPoint = false

    // Para interpolación (dead-reckoning)
    @Volatile private var latitudAnt = 0.0
    @Volatile private var longitudAnt = 0.0
    @Volatile private var tiempoUltimaRecMs = 0L

    // Proyección UTM
    @Volatile private var zone = 0
    @Volatile private var inicializado = false
    @Volatile private var recalcularConvergencia = false

    // Fuentes externas de velocidad/rumbo
    @Volatile private var velocidadRmc: Double? = null
    @Volatile private var velocidadVtg: Double? = null
    @Volatile private var ultimoRmcMs = 0L
    @Volatile private var ultimoVtgMs = 0L
    @Volatile private var rumboVtg: Double? = null
    @Volatile private var rumboHdt: Double? = null

    // Objetos reutilizables para evitar asignaciones en cada fix GPS
    private val scratchDesplaz = Punto(0.0, 0.0)
    private val scratchMat = Matrix2D()
    private val puntoActualRumbo = PointD()

    // Desplazamiento XYZ del punto de plantado respecto a la antena (coordenadas vehículo)
    @Volatile private var offsetX = 0.0
    @Volatile private var offsetY = 0.0
    @Volatile private var offsetZ = 0.0

    // Datos del inclinómetro CANbus (en grados)
    @Volatile private var rollDeg = 0.0
    @Volatile private var pitchDeg = 0.0
    @Volatile private var imuCalibrated = false

    override fun setPlantingOffset(x: Double, y: Double, z: Double) {
        offsetX = x
        offsetY = y
        offsetZ = z
        if (inicializado) {
            aplicarTransformacionPuntoPlantado()
            publicarEstado()
        }
    }

    override fun updateImu(rollDeg: Double, pitchDeg: Double, calibrated: Boolean) {
        synchronized(stateLock) {
            this.rollDeg = rollDeg
            this.pitchDeg = pitchDeg
            this.imuCalibrated = calibrated
            if (inicializado) {
                aplicarTransformacionPuntoPlantado()
                publicarEstado()
            }
        }
    }

    override fun procesarGga(gga: GgaData, ahora: Long) {
        synchronized(stateLock) {
            latitudActual = gga.latitud
            longitudActual = gga.longitud
            zGps = gga.altitud
            fixQuality = gga.fixQuality
            sats = gga.sats
            age = gga.age

            transformToUtm(gga.latitud, gga.longitud, gga.fixQuality, ahora)
            calcRumbo(gga.timeMs, ahora)
            aplicarTransformacionPuntoPlantado()
            publicarEstado()
        }
    }

    override fun extrapolarPosicion(ahoraMs: Long): Boolean {
        synchronized(stateLock) {
            if (!inicializado || tiempoUltimaRecMs == 0L) return false
            val vel = velocidad()
            if (vel <= 0.3) return false
            val transcurrido = ahoraMs - tiempoUltimaRecMs
            if (transcurrido <= 0L || transcurrido > 500L) return false

            val distanciaExtrapolada = transcurrido * (vel * 1000.0 / 3_600_000.0)
            val distanciaLatencia = if (configuracion.retardoGps > 0.001) {
                configuracion.retardoGps * (vel * 1000.0) / 3600.0
            } else {
                0.0
            }

            val rumboActual = rumbo()
            scratchDesplaz.x = 0.0
            scratchDesplaz.y = 0.0
            scratchMat.reset()
            scratchMat.translate(0.0, distanciaExtrapolada + distanciaLatencia)
            scratchMat.rotate(360.0 - rumboActual)
            scratchMat.transform(scratchDesplaz)

            xGps = xGpsBase + scratchDesplaz.x
            yGps = yGpsBase + scratchDesplaz.y

            aplicarTransformacionPuntoPlantado()
            publicarEstado()
            return true
        }
    }

    override fun procesarRmc(velocidadKm: Double, rumbo: Double, timeMs: Int) {
        synchronized(stateLock) {
            velocidadRmc = if (velocidadKm < 0) -velocidadKm else velocidadKm
            ultimoRmcMs = System.currentTimeMillis()
            if (inicializado) {
                publicarEstado()
            }
        }
    }

    override fun procesarVtg(velocidadKm: Double, rumboVerdadero: Double) {
        synchronized(stateLock) {
            velocidadVtg = if (velocidadKm < 0) -velocidadKm else velocidadKm
            ultimoVtgMs = System.currentTimeMillis()
            if (inicializado) {
                publicarEstado()
            }
        }
    }

    override fun procesarHdt(heading: Double) {
        // El rumbo se calcula exclusivamente con AngleBuffer a partir de las coordenadas
    }

    override fun resetGps() {
        synchronized(stateLock) {
            inicializado = false
            hasPrevRumboPoint = false
            tiempoAnteriorRumboMs = 0
            tiempoAnteriorRumboAhoraMs = 0L
            rumboCalculado = 0.0
            velocidadCalculada = 0.0
            velocidadRmc = null
            velocidadVtg = null
            ultimoRmcMs = 0L
            ultimoVtgMs = 0L
            rumboVtg = null
            rumboHdt = null
            angleBuffer.clear()
        }
    }

    override fun velocidad(): Double {
        val now = System.currentTimeMillis()
        val rmc = velocidadRmc?.takeIf { now - ultimoRmcMs <= EXTERNAL_SPEED_TIMEOUT_MS }
        if (rmc != null) return rmc
        val vtg = velocidadVtg?.takeIf { now - ultimoVtgMs <= EXTERNAL_SPEED_TIMEOUT_MS }
        if (vtg != null) return vtg
        return velocidadCalculada
    }

    override fun rumbo(): Double = rumboCalculado

    override fun correccion(): FixQuality = fixQuality
    override fun latitud(): Double = latitudActual
    override fun longitud(): Double = longitudActual
    override fun altitud(): Double = altitudActual
    override fun getUtmX(): Double = utmX
    override fun getUtmY(): Double = utmY
    override fun getHuso(): Int = huso

    private fun transformToUtm(
        latitud: Double,
        longitud: Double,
        fixQuality: FixQuality,
        ahoraMs: Long
    ) {
        if (!inicializado) {
            zone = floor((longitud + 186.0) / 6.0).toInt()
            if (fixQuality == FixQuality.DGPS || fixQuality == FixQuality.RTK ||
                fixQuality == FixQuality.OMNI || fixQuality == FixQuality.GPS
            ) {
                inicializado = true
            }
            convergencia = convergenciaDeCuadricula(latitud, longitud, zone)
        } else if (recalcularConvergencia) {
            convergencia = convergenciaDeCuadricula(latitud, longitud, zone)
            recalcularConvergencia = false
        }

        val utm = wgs84ToUtm(latitud, longitud, zone)
        xGpsBase = utm.first
        yGpsBase = utm.second
        xGps = xGpsBase
        yGps = yGpsBase
        huso = zone

        // Interpolación (dead-reckoning)
        if (longitud != longitudAnt || latitud != latitudAnt) {
            tiempoUltimaRecMs = ahoraMs
            longitudAnt = longitud
            latitudAnt = latitud
        } else if (velocidad() > 0.3) {
            val transcurrido = (ahoraMs - tiempoUltimaRecMs).coerceIn(0L, 500L)
            val mms = velocidad() * 1000.0 / 3_600_000.0
            val distancia = transcurrido * mms

            scratchDesplaz.x = 0.0
            scratchDesplaz.y = 0.0
            scratchMat.reset()
            scratchMat.translate(0.0, distancia)
            scratchMat.rotate(360.0 - rumbo())
            scratchMat.transform(scratchDesplaz)
            xGps += scratchDesplaz.x
            yGps += scratchDesplaz.y
        }

        // Corrección de latencia GPS
        if (configuracion.retardoGps > 0.001) {
            val distancia = configuracion.retardoGps * (velocidad() * 1000.0) / 3600.0
            scratchDesplaz.x = 0.0
            scratchDesplaz.y = 0.0
            scratchMat.reset()
            scratchMat.translate(0.0, distancia)
            scratchMat.rotate(rumbo())
            scratchMat.flipX()
            scratchMat.transform(scratchDesplaz)
            xGps += scratchDesplaz.x
            yGps += scratchDesplaz.y
        }
    }

    private fun calcRumbo(timeMs: Int, ahoraMs: Long) {
        puntoActualRumbo.x = xGpsBase
        puntoActualRumbo.y = yGpsBase
        puntoActualRumbo.z = zGps
        if (!hasPrevRumboPoint) {
            if (xGpsBase != 0.0 || yGpsBase != 0.0) {
                puntoAnteriorRumbo.x = xGpsBase
                puntoAnteriorRumbo.y = yGpsBase
                puntoAnteriorRumbo.z = zGps
                tiempoAnteriorRumboMs = timeMs
                tiempoAnteriorRumboAhoraMs = ahoraMs
                hasPrevRumboPoint = true
            }
            return
        }

        var dtGga = timeMs - tiempoAnteriorRumboMs
        if (dtGga < -(MS_PER_DAY / 2)) dtGga += MS_PER_DAY
        val dtEfectivoMs = if (dtGga > 0) {
            dtGga.toLong()
        } else {
            ahoraMs - tiempoAnteriorRumboAhoraMs
        }

        val distancia = puntoActualRumbo.distanceXY(puntoAnteriorRumbo)
        if (distancia > 0.50) {
            if (dtEfectivoMs > 0L) {
                velocidadCalculada = distancia * 3600.0 / dtEfectivoMs
            }
            val radians = atan2(xGpsBase - puntoAnteriorRumbo.x, yGpsBase - puntoAnteriorRumbo.y)
            var r = Math.toDegrees(radians)
            if (r < 0) r += 360.0

            angleBuffer.add(r)
            rumboCalculado = angleBuffer.weightedMeanAngle()

            puntoAnteriorRumbo.x = xGpsBase
            puntoAnteriorRumbo.y = yGpsBase
            puntoAnteriorRumbo.z = zGps
            tiempoAnteriorRumboMs = timeMs
            tiempoAnteriorRumboAhoraMs = ahoraMs
        } else if (dtEfectivoMs > STATIONARY_TIMEOUT_MS) {
            velocidadCalculada = 0.0
        }
    }

    private fun aplicarTransformacionPuntoPlantado() {
        val headingRad = Math.toRadians(rumbo())
        val useImu = configuracion.inclinometro && imuCalibrated
        val rollRad = if (useImu) Math.toRadians(rollDeg) else 0.0
        val pitchRad = if (useImu) Math.toRadians(pitchDeg) else 0.0

        val ch = cos(headingRad)
        val sh = sin(headingRad)
        val cr = cos(rollRad)
        val sr = sin(rollRad)
        val cp = cos(pitchRad)
        val sp = sin(pitchRad)

        val r00 = ch * cr - sh * sp * sr
        val r01 = sh * cp
        val r02 = ch * sr + sh * sp * cr

        val r10 = -sh * cr - ch * sp * sr
        val r11 = ch * cp
        val r12 = -sh * sr + ch * sp * cr

        val r20 = -cp * sr
        val r21 = -sp
        val r22 = cp * cr

        utmX = xGps + (r00 * offsetX + r01 * offsetY + r02 * offsetZ)
        utmY = yGps + (r10 * offsetX + r11 * offsetY + r12 * offsetZ)
        altitudActual = zGps + (r20 * offsetX + r21 * offsetY + r22 * offsetZ)
    }

    fun wgs84ToUtm(lat: Double, lon: Double, zone: Int): Pair<Double, Double> {
        val k0 = 0.9996
        val e2 = SQUARED_ECC
        val e4 = e2 * e2
        val e6 = e4 * e2

        val lonRad = toRadians(lon)
        val latRad = toRadians(lat)
        val lonOrigin = toRadians(((zone - 1) * 6 - 180 + 3).toDouble())

        val n = SEMIMAJOR_AXIS / sqrt(1 - e2 * sin(latRad).pow(2))
        val t = tan(latRad).pow(2)
        val c = e2 / (1 - e2) * cos(latRad).pow(2)
        val a = cos(latRad) * (lonRad - lonOrigin)

        val m = SEMIMAJOR_AXIS * (
            (1 - e2 / 4 - 3 * e4 / 64 - 5 * e6 / 256) * latRad -
                (3 * e2 / 8 + 3 * e4 / 32 + 45 * e6 / 1024) * sin(2 * latRad) +
                (15 * e4 / 256 + 45 * e6 / 1024) * sin(4 * latRad) -
                (35 * e6 / 3072) * sin(6 * latRad)
            )

        val easting = k0 * n * (
            a + (1 - t + c) * a.pow(3) / 6 +
                (5 - 18 * t + t * t + 72 * c - 58 * e2 / (1 - e2)) * a.pow(5) / 120
            ) + 500000.0

        val northingBase = k0 * (
            m + n * tan(latRad) * (
                a * a / 2 +
                    (5 - t + 9 * c + 4 * c * c) * a.pow(4) / 24 +
                    (61 - 58 * t + t * t + 600 * c - 330 * e2 / (1 - e2)) * a.pow(6) / 720
                )
            )

        val northing = if (lat < 0) northingBase + 10_000_000.0 else northingBase
        return Pair(easting, northing)
    }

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
        val term3 = (o5 / 15.0) * s * c4 * (
            psi4 * (11.0 - 24.0 * t2) - psi3 * (11.0 - 36.0 * t2) +
                2.0 * psi2 * (1.0 - 7.0 * t2) + psi * t2
            )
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

    private fun publicarEstado() {
        val tiltMag = hypot(rollDeg, pitchDeg)
        _estado.value = EstadoCinematico(
            utmX = utmX,
            utmY = utmY,
            huso = huso,
            latitud = latitudActual,
            longitud = longitudActual,
            altitud = altitudActual,
            xGps = xGps,
            yGps = yGps,
            zGps = zGps,
            velocidad = velocidad(),
            rumbo = rumbo(),
            fixQuality = fixQuality,
            sats = sats,
            age = age,
            roll = rollDeg,
            pitch = pitchDeg,
            imuCalibrated = imuCalibrated,
            inclinacion = cos(toRadians(tiltMag)),
            inclGrados = tiltMag,
            inclinacionLongitudinal = pitchDeg,
            inclinacionTransversal = rollDeg
        )
    }

    override fun setMedidasRumbo(maxPuntos: Int) {
        angleBuffer.setMaxSize(maxPuntos)
    }

    override fun programarRecalculoConvergencia() {
        recalcularConvergencia = true
    }

    override fun actualizarConfiguracion(configuracion: Configuracion) {
        synchronized(stateLock) {
            this.configuracion = configuracion
            angleBuffer.setMaxSize(configuracion.medidasRumbo.coerceIn(1, 100))
            if (inicializado) {
                aplicarTransformacionPuntoPlantado()
                publicarEstado()
            }
        }
    }
}

private fun toRadians(deg: Double) = deg * PI / 180.0
private fun toDegrees(rad: Double) = rad * 180.0 / PI
