package com.agrocontrol.plantadora.domain

import com.agrocontrol.plantadora.data.hardware.IMUCalibrator
import com.agrocontrol.plantadora.data.nmea.NmeaParser
import com.agrocontrol.plantadora.domain.engine.AngleBuffer
import com.agrocontrol.plantadora.domain.engine.GpsProcessor
import com.agrocontrol.plantadora.domain.engine.PlantingEngine
import com.agrocontrol.plantadora.domain.engine.VehicleTransform
import com.agrocontrol.plantadora.domain.model.Campo
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.EstadoPlantado
import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.GgaData
import com.agrocontrol.plantadora.domain.model.IMUData
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.domain.model.PointD
import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.domain.model.TramaGGA
import com.agrocontrol.plantadora.domain.model.TramaHDT
import com.agrocontrol.plantadora.domain.model.TramaRMC
import com.agrocontrol.plantadora.domain.model.TramaVTG
import com.agrocontrol.plantadora.domain.model.Vector3D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class VehicleTransformAndImuTest {

    private val tol = 1e-4

    @Test
    fun `VehicleTransform yaw 90 roll 10 pitch 10 matches sequential rotation`() {
        val gps = PointD(1000.0, 2000.0, 100.0)
        val offset = Vector3D(2.0, 1.0, 0.5)
        val yaw = 90.0
        val roll = 10.0
        val pitch = 10.0

        val vt = VehicleTransform(
            gps = gps,
            headingRad = Math.toRadians(yaw),
            rollRad = Math.toRadians(roll),
            pitchRad = Math.toRadians(pitch)
        )
        val res = vt.gpsPoint(offset)

        // Sequential: Roll -> Pitch -> Yaw
        val y = Math.toRadians(yaw)
        val r = Math.toRadians(roll)
        val p = Math.toRadians(pitch)
        val x1 = cos(r) * offset.x + sin(r) * offset.z
        val y1 = offset.y
        val z1 = -sin(r) * offset.x + cos(r) * offset.z

        val x2 = x1
        val y2 = cos(p) * y1 + sin(p) * z1
        val z2 = -sin(p) * y1 + cos(p) * z1

        val x3 = cos(y) * x2 + sin(y) * y2
        val y3 = -sin(y) * x2 + cos(y) * y2
        val z3 = z2

        assertEquals(gps.x + x3, res.x, tol)
        assertEquals(gps.y + y3, res.y, tol)
        assertEquals(gps.z + z3, res.z, tol)
    }

    @Test
    fun `AngleBuffer weighted mean across 0-360 wraparound`() {
        val buf = AngleBuffer(20)
        buf.add(350.0)
        buf.add(10.0)
        // With weights 1 and 2, mean is slightly past 0° (~3.3°)
        val mean = buf.weightedMeanAngle()
        assertTrueInRange(mean, 0.0, 10.0)
    }

    @Test
    fun `IMUCalibrator removes static accel and gyro bias`() {
        val cal = IMUCalibrator()
        val samples = List(10) {
            IMUData(gx = 0.02f, gy = -0.01f, gz = 0.005f, ax = 0.05f, ay = -0.03f, az = 1.02f)
        }
        cal.calibrateStatic(samples)
        val corrected = cal.correct(IMUData(gx = 0.02f, gy = -0.01f, gz = 0.005f, ax = 0.05f, ay = -0.03f, az = 1.02f))
        assertEquals(0f, corrected.gx, 1e-5f)
        assertEquals(0f, corrected.gy, 1e-5f)
        assertEquals(0f, corrected.gz, 1e-5f)
        assertEquals(0f, corrected.ax, 1e-5f)
        assertEquals(0f, corrected.ay, 1e-5f)
        assertEquals(1f, corrected.az, 1e-5f)
    }

    @Test
    fun `GpsProcessor applies XYZ offset and IMU roll pitch to planting point`() {
        val cfg = Configuracion(inclinometro = true)
        val proc = GpsProcessor(cfg)
        proc.setPlantingOffset(x = 0.0, y = -2.0, z = -1.5)
        proc.procesarVtg(velocidadKm = 5.0, rumboVerdadero = 0.0)
        proc.procesarGga(
            GgaData(latitud = 41.65606, longitud = -4.72896, altitud = 650.0, fixQuality = FixQuality.RTK, timeMs = 1000)
        )

        val flat = proc.estado.value
        // At heading ~0° (North), Y=-2m shifts North by -2m, Z=-1.5m shifts altitude by -1.5m
        assertEquals(flat.yGps - 2.0, flat.utmY, 0.1)
        assertEquals(650.0 - 1.5, flat.altitud, 1e-4)

        // Apply 10° roll: Z=-1.5m tilts East by sin(10°)*(-1.5)
        proc.updateImu(rollDeg = 10.0, pitchDeg = 0.0, calibrated = true)
        val tilted = proc.estado.value
        assertEquals(tilted.xGps + (-1.5) * sin(Math.toRadians(10.0)), tilted.utmX, 0.1)
    }

    @Test
    fun `GpsProcessor extrapolarPosicion advances smoothly between 10Hz fixes without accumulating error`() {
        val cfg = Configuracion(inclinometro = false)
        val proc = GpsProcessor(cfg)
        // 36 km/h = 10 m/s -> 0.01 m/ms -> in 50 ms advances 0.5 m North (rumbo = 0°)
        proc.procesarVtg(velocidadKm = 36.0, rumboVerdadero = 0.0)
        val t0 = 1000L
        proc.procesarGga(
            GgaData(latitud = 41.65606, longitud = -4.72896, altitud = 650.0, fixQuality = FixQuality.RTK, timeMs = 1000),
            ahora = t0
        )
        val baseY = proc.getUtmY()

        // Extrapolate at t0 + 50 ms
        assertEquals(true, proc.extrapolarPosicion(t0 + 50L))
        assertEquals(baseY + 0.5, proc.getUtmY(), 0.05)

        // Extrapolate again at t0 + 80 ms (must be relative to t0, not cumulative on t0+50)
        assertEquals(true, proc.extrapolarPosicion(t0 + 80L))
        assertEquals(baseY + 0.8, proc.getUtmY(), 0.05)
    }

    @Test
    fun `NmeaParser parses longitude without leading zeros to UTM zone 30`() {
        val raw = "\$GPGGA,120000.00,4139.3636,N,443.7376,W,4,12,0.8,650.0,M,45.0,M,1.0,0000"
        val checksum = raw.substring(1).fold(0) { acc, c -> acc xor c.code }
        val nmea = "$raw*${Integer.toHexString(checksum).padStart(2, '0').uppercase()}"
        val trama = NmeaParser.parsear(nmea) as TramaGGA
        assertEquals(-4.72896, trama.data.longitud, 1e-4)

        val proc = GpsProcessor(Configuracion())
        proc.procesarGga(trama.data)
        assertEquals(30, proc.getHuso())
    }

    @Test
    fun `GpsProcessor rumbo is calculated from AngleBuffer and coordinates instead of fixed VTG 90`() {
        val proc = GpsProcessor(Configuracion())
        // Even if VTG reports 90°, rumbo must come from AngleBuffer + coordinates
        proc.procesarVtg(velocidadKm = 5.0, rumboVerdadero = 90.0)
        proc.procesarGga(GgaData(41.65600, -4.72896, 650.0, FixQuality.RTK, timeMs = 1000))
        // Move ~11m North (latitude +0.0001°) -> heading should be ~0° (North), not 90°
        proc.procesarGga(GgaData(41.65610, -4.72896, 650.0, FixQuality.RTK, timeMs = 2000))
        assertTrueInRange(proc.rumbo(), 0.0, 2.0)
    }

    @Test
    fun `PlantingEngine triggers onDisparoInmediato for each planting point along row`() {
        val cfg = Configuracion(plantarConDgps = true)
        val engine = PlantingEngine(cfg)
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.0)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.3)
        val malla = listOf(Punto(0.0, 1.0), Punto(0.0, 2.0))

        var disparos = 0
        engine.onDisparoInmediato = { disparos++ }

        // Move straight North along x=0.0 from y=0.5 to y=2.3 in 0.1m steps
        var y = 0.5
        while (y <= 2.31) {
            engine.actualizarPosicion(
                puntoActual = Punto(0.0, y),
                velocidad = 3.6,
                inclinacion = 1.0,
                malla = malla,
                plantadora = plantadora,
                campo = campo,
                retardo2 = 0.0,
                correccionGps = true
            )
            y += 0.1
        }
        assertEquals(2, disparos)
    }

    @Test
    fun `PlantingEngine does not trigger at midpoint when hysteresis exceeds half plant spacing`() {
        val cfg = Configuracion(plantarConDgps = true)
        val engine = PlantingEngine(cfg)
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.0)
        // histeresis=0.6 > 0.5 (mitad de distanciaPlantas=1.0)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.6)
        val malla = listOf(Punto(0.0, 1.0), Punto(0.0, 2.0), Punto(0.0, 3.0), Punto(0.0, 4.0))

        val posicionesDisparo = mutableListOf<Double>()
        var currentY = 0.0
        engine.onDisparoInmediato = { posicionesDisparo.add(currentY) }

        var y = 0.5
        while (y <= 4.31) {
            currentY = y
            engine.actualizarPosicion(
                puntoActual = Punto(0.0, y),
                velocidad = 3.6,
                inclinacion = 1.0,
                malla = malla,
                plantadora = plantadora,
                campo = campo,
                retardo2 = 0.0,
                correccionGps = true
            )
            y += 0.08
        }

        assertEquals(4, posicionesDisparo.size)
        posicionesDisparo.forEachIndexed { idx, pos ->
            assertEquals((idx + 1).toDouble(), pos, 0.12)
        }
    }

    @Test
    fun `PlantingEngine ignores backwards GPS jitter between plants`() {
        val cfg = Configuracion(plantarConDgps = true)
        val engine = PlantingEngine(cfg)
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.0)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.6)
        val malla = listOf(Punto(0.0, 1.0), Punto(0.0, 2.0))

        val posicionesDisparo = mutableListOf<Double>()
        var currentY = 0.0
        engine.onDisparoInmediato = { posicionesDisparo.add(currentY) }

        val pasos = listOf(0.8, 0.9, 1.0, 1.1, 1.4, 1.58, 1.54, 1.65, 1.8, 1.9, 1.98, 2.08)
        for (y in pasos) {
            currentY = y
            engine.actualizarPosicion(
                puntoActual = Punto(0.0, y),
                velocidad = 3.6,
                inclinacion = 1.0,
                malla = malla,
                plantadora = plantadora,
                campo = campo,
                retardo2 = 0.0,
                correccionGps = true
            )
        }

        assertEquals(2, posicionesDisparo.size)
        assertEquals(1.0, posicionesDisparo[0], 0.1)
        assertEquals(2.0, posicionesDisparo[1], 0.1)
    }

    @Test
    fun `PlantingEngine compensates delay forward along East heading and records xComp on target`() {
        val cfg = Configuracion(plantarConDgps = true)
        val engine = PlantingEngine(cfg)
        // 3.6 km/h = 1.0 m/s, retardo = 0.5 s -> distanciaPulso = 0.5 m forward (+X)
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.5)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.4)
        val malla = listOf(Punto(2.0, 0.0), Punto(3.0, 0.0))

        val xComps = mutableListOf<Double>()
        engine.onDisparoInmediato = {
            xComps.add(engine.estadoPlantado.value.xComp)
        }

        var x = 1.0
        while (x <= 2.81) {
            engine.actualizarPosicion(
                puntoActual = Punto(x, 0.0),
                velocidad = 3.6,
                inclinacion = 1.0,
                malla = malla,
                plantadora = plantadora,
                campo = campo,
                retardo2 = 0.0,
                correccionGps = true
            )
            x += 0.1
        }

        assertEquals(2, xComps.size)
        assertEquals(2.0, xComps[0], 0.1)
        assertEquals(3.0, xComps[1], 0.1)
    }

    @Test
    fun `PlantingEngine usarEjePatron evita picos y cambios de signo al corregir lateralmente`() {
        val engine = PlantingEngine(Configuracion())
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.0)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.3)
        val malla = listOf(Punto(0.0, 1.0), Punto(0.0, 2.0), Punto(0.0, 3.0))

        // Simula la secuencia del log: avance lento en +Y corrigiendo de +25cm -> +20.6cm -> +11cm
        val trayectoria = listOf(
            Punto(0.25, 0.50),
            Punto(0.25, 0.60),
            Punto(0.206, 0.64),
            Punto(0.206, 0.74),
            Punto(0.110, 0.79),
            Punto(0.110, 0.89)
        )
        val desviosCm = mutableListOf<Double>()
        for (pt in trayectoria) {
            engine.actualizarPosicion(
                puntoActual = pt,
                velocidad = 3.6,
                inclinacion = 1.0,
                malla = malla,
                plantadora = plantadora,
                campo = campo,
                retardo2 = 0.0,
                correccionGps = true,
                usarEjePatron = true
            )
            val st = engine.estadoPlantado.value
            val desvio = st.desviacionLateral * (if (st.signoPosicion > 0) 100.0 else -100.0)
            desviosCm.add(desvio)
        }

        // Siempre en el mismo lado (negativo = a la derecha de X=0 en sentido +Y), sin picos espurios
        assertEquals(-25.0, desviosCm[0], 0.01)
        assertEquals(-25.0, desviosCm[1], 0.01)
        assertEquals(-20.6, desviosCm[2], 0.01)
        assertEquals(-20.6, desviosCm[3], 0.01)
        assertEquals(-11.0, desviosCm[4], 0.01)
        assertEquals(-11.0, desviosCm[5], 0.01)
    }

    @Test
    fun `PlantingEngine usarEjePatron invierte signo al circular B hacia A pero ignora jitter`() {
        val engine = PlantingEngine(Configuracion())
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.0)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.3)
        val malla = listOf(Punto(0.0, 1.0), Punto(0.0, 2.0))

        // Avanzando en +Y a la derecha (X = +0.15) -> signo negativo
        engine.actualizarPosicion(Punto(0.15, 1.0), 3.6, 1.0, malla, plantadora, campo, 0.0, true, usarEjePatron = true)
        engine.actualizarPosicion(Punto(0.15, 1.2), 3.6, 1.0, malla, plantadora, campo, 0.0, true, usarEjePatron = true)
        assertTrue(engine.estadoPlantado.value.signoPosicion < 0.0)

        // Pequeño jitter atrás (-3 cm) no debe invertir el signo
        engine.actualizarPosicion(Punto(0.15, 1.17), 3.6, 1.0, malla, plantadora, campo, 0.0, true, usarEjePatron = true)
        assertTrue(engine.estadoPlantado.value.signoPosicion < 0.0)

        // Al recorrer >35 cm en sentido -Y (vuelta B -> A), el signo se invierte (+0.15 queda a la izquierda del tractor)
        engine.actualizarPosicion(Punto(0.15, 0.9), 3.6, 1.0, malla, plantadora, campo, 0.0, true, usarEjePatron = true)
        engine.actualizarPosicion(Punto(0.15, 0.7), 3.6, 1.0, malla, plantadora, campo, 0.0, true, usarEjePatron = true)
        assertTrue(engine.estadoPlantado.value.signoPosicion > 0.0)
        assertEquals(0.15, engine.estadoPlantado.value.desviacionLateral, 1e-9)
    }

    @Test
    fun `NmeaParser parses VTG speed even when heading field is empty`() {
        val raw = "\$GPVTG,,T,,M,2.50,N,4.63,K,D"
        val checksum = raw.substring(1).fold(0) { acc, c -> acc xor c.code }
        val nmea = "$raw*${Integer.toHexString(checksum).padStart(2, '0').uppercase()}"
        val trama = NmeaParser.parsear(nmea) as TramaVTG
        assertEquals(4.63, trama.velocidadKm, 1e-6)
        assertEquals(0.0, trama.rumboVerdadero, 1e-6)
    }

    @Test
    fun `GpsProcessor computes speed from GGA-only fixes and publishes VTG immediately`() {
        val proc = GpsProcessor(Configuracion())
        // GGA without advancing timeMs falls back to ahoraMs
        proc.procesarGga(GgaData(41.65600, -4.72896, 650.0, FixQuality.RTK, timeMs = 0), ahora = 1000L)
        // ~11.1 m North in 10 seconds -> ~4.0 km/h
        proc.procesarGga(GgaData(41.65610, -4.72896, 650.0, FixQuality.RTK, timeMs = 0), ahora = 11000L)
        assertTrueInRange(proc.estado.value.velocidad, 3.5, 4.5)

        // Stationary for >2 s drops calculated speed back to 0
        proc.procesarGga(GgaData(41.65610, -4.72896, 650.0, FixQuality.RTK, timeMs = 0), ahora = 14000L)
        assertEquals(0.0, proc.estado.value.velocidad, 1e-6)

        // procesarVtg publishes immediately into estado StateFlow
        proc.procesarVtg(velocidadKm = 4.5, rumboVerdadero = 90.0)
        assertEquals(4.5, proc.estado.value.velocidad, 1e-6)
    }

    private fun withChecksum(raw: String): String {
        val checksum = raw.substring(1).fold(0) { acc, c -> acc xor c.code }
        return "$raw*${Integer.toHexString(checksum).padStart(2, '0').uppercase()}"
    }

    @Test
    fun `NmeaParser parses GGA VTG RMC and HDT with comma decimals`() {
        val vtgRaw = "\$GPVTG,1,69,T,1,69,M,0,65,N,1,20,K"
        val vtg = NmeaParser.parsear(withChecksum(vtgRaw)) as TramaVTG
        assertEquals(1.69, vtg.rumboVerdadero, 1e-6)
        assertEquals(1.20, vtg.velocidadKm, 1e-6)

        val ggaRaw = "\$GPGGA,134401.60,4151.1434978,N,00157.6506435,W,4,08,1,8,100,00,M,50,00,M,30,0000"
        val gga = NmeaParser.parsear(withChecksum(ggaRaw)) as TramaGGA
        assertEquals(41.8523916, gga.data.latitud, 1e-5)
        assertEquals(-1.9608441, gga.data.longitud, 1e-5)
        assertEquals(FixQuality.RTK, gga.data.fixQuality)
        assertEquals(8, gga.data.sats)
        assertEquals(1.8, gga.data.hdop, 1e-6)
        assertEquals(100.0, gga.data.altitud, 1e-6)
        assertEquals(50.0, gga.data.undulation, 1e-6)
        assertEquals(30.0, gga.data.age, 1e-6)

        val rmcRaw = "\$GPRMC,134401,60,A,4151,1434978,N,00157,6506435,W,2,50,90,0,291226,0,0,W"
        val rmc = NmeaParser.parsear(withChecksum(rmcRaw)) as TramaRMC
        assertEquals(41.8523916, rmc.latitud, 1e-5)
        assertEquals(-1.9608441, rmc.longitud, 1e-5)
        assertEquals(2.50 * 1.852, rmc.velocidadKm, 1e-4)
        assertEquals(90.0, rmc.rumbo, 1e-6)

        val hdtRaw = "\$GPHDT,123,45,T"
        val hdt = NmeaParser.parsear(withChecksum(hdtRaw)) as TramaHDT
        assertEquals(123.45, hdt.heading, 1e-6)
    }

    @Test
    fun `PlantingEngine piston keeps salida2 active from sensor2 until sensor1 or timeout`() {
        val cfg = Configuracion(valvulaMaximo = 2000)
        val engine = PlantingEngine(cfg)
        val plantadora = Plantadora(piston = true)

        // Start piston cycle -> salida1 active
        engine.activarSalida1(ahoraMs = 1000L, plantadora = plantadora)
        assertEquals(Pair(true, false), engine.actualizarEstadoActuador(false, false, 1050L, plantadora, 5))

        // Sensor 2 detected (even if sensor 1 also reads true on same tick) -> salida1 off, salida2 on
        assertEquals(Pair(false, true), engine.actualizarEstadoActuador(true, true, 1200L, plantadora, 5))

        // Subsequent ticks with both sensors false -> salida2 must STAY active
        assertEquals(Pair(false, true), engine.actualizarEstadoActuador(false, false, 1210L, plantadora, 5))
        assertEquals(Pair(false, true), engine.actualizarEstadoActuador(false, false, 1500L, plantadora, 5))

        // Sensor 1 detected -> salida2 off and cycle completed
        assertEquals(Pair(false, false), engine.actualizarEstadoActuador(true, false, 1600L, plantadora, 5))
        assertEquals(Pair(false, false), engine.actualizarEstadoActuador(false, false, 1610L, plantadora, 5))

        // Second cycle: verify valvulaMaximo timeout clears salida2 if sensor 1 never arrives
        engine.activarSalida1(ahoraMs = 2000L, plantadora = plantadora)
        assertEquals(Pair(false, true), engine.actualizarEstadoActuador(false, true, 2100L, plantadora, 5))
        assertEquals(Pair(false, true), engine.actualizarEstadoActuador(false, false, 4099L, plantadora, 5))
        assertEquals(Pair(false, false), engine.actualizarEstadoActuador(false, false, 4101L, plantadora, 5))
    }

    @Test
    fun `GpsProcessor updateImu publishes tilt values even without GPS fix`() {
        val proc = GpsProcessor(Configuracion(inclinometro = true))
        proc.updateImu(rollDeg = 3.0, pitchDeg = 4.0, calibrated = true)

        val st = proc.estado.value
        assertEquals(true, st.imuCalibrated)
        assertEquals(3.0, st.roll, 1e-6)
        assertEquals(4.0, st.pitch, 1e-6)
        assertEquals(3.0, st.inclinacionTransversal, 1e-6)
        assertEquals(4.0, st.inclinacionLongitudinal, 1e-6)
        assertEquals(5.0, st.inclGrados, 1e-6)
    }

    @Test
    fun `PlantingEngine resetSeguimiento clears tracking state and preserves retardo2sensor`() {
        val cfg = Configuracion(plantarConDgps = true)
        val engine = PlantingEngine(cfg)
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.0)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.3)
        val malla = listOf(Punto(0.0, 1.0))

        var disparos = 0
        engine.onDisparoInmediato = { disparos++ }
        engine.retardo2sensor = 0.25

        // First job: pass (0.0, 1.0) and trigger once
        var y = 0.5
        while (y <= 1.31) {
            engine.actualizarPosicion(
                puntoActual = Punto(0.0, y),
                velocidad = 3.6,
                inclinacion = 1.0,
                malla = malla,
                plantadora = plantadora,
                campo = campo,
                retardo2 = 0.0,
                correccionGps = true
            )
            y += 0.1
        }
        assertEquals(1, disparos)
        assertEquals(true, engine.eventoPlantar.value)

        // Reset tracking for a new job
        engine.resetSeguimiento()

        assertEquals(false, engine.eventoPlantar.value)
        assertEquals(EstadoPlantado(), engine.estadoPlantado.value)
        assertEquals(0.25, engine.retardo2sensor, 1e-6)

        // New job: same local coordinate (0.0, 1.0) must trigger again
        y = 0.5
        while (y <= 1.31) {
            engine.actualizarPosicion(
                puntoActual = Punto(0.0, y),
                velocidad = 3.6,
                inclinacion = 1.0,
                malla = malla,
                plantadora = plantadora,
                campo = campo,
                retardo2 = 0.0,
                correccionGps = true
            )
            y += 0.1
        }
        assertEquals(2, disparos)
    }

    @Test
    fun `PlantingEngine rumboGrados computes signed lateral offset perpendicular to heading`() {
        val cfg = Configuracion(plantarConDgps = true)
        val engine = PlantingEngine(cfg)
        val plantadora = Plantadora(tiempo = true, tiempoApertura = 0.1, pulsoTiempo = 0.0)
        val campo = Campo(anchoPasadas = 1.0, distanciaPlantas = 1.0, histeresis = 0.3)

        // Heading 0° (North): target 0.25m East -> to the RIGHT (+)
        engine.actualizarPosicion(
            puntoActual = Punto(400000.0, 4400000.0, huso = 30),
            velocidad = 3.6,
            inclinacion = 1.0,
            malla = listOf(Punto(400000.25, 4400001.0, huso = 30, z = 650.0)),
            plantadora = plantadora,
            campo = campo,
            retardo2 = 0.0,
            correccionGps = true,
            usarEjePatron = false,
            rumboGrados = 0.0
        )
        assertEquals(0.25, engine.estadoPlantado.value.desviacionLateral, 1e-6)
        assertTrue(engine.estadoPlantado.value.signoPosicion > 0.0)

        // Heading 90° (East): target 0.40m South -> to the RIGHT (+)
        engine.resetSeguimiento()
        engine.actualizarPosicion(
            puntoActual = Punto(400000.0, 4400000.0, huso = 30),
            velocidad = 3.6,
            inclinacion = 1.0,
            malla = listOf(Punto(400001.0, 4399999.60, huso = 30, z = 650.0)),
            plantadora = plantadora,
            campo = campo,
            retardo2 = 0.0,
            correccionGps = true,
            usarEjePatron = false,
            rumboGrados = 90.0
        )
        assertEquals(0.40, engine.estadoPlantado.value.desviacionLateral, 1e-6)
        assertTrue(engine.estadoPlantado.value.signoPosicion > 0.0)

        // Heading 90° (East): target 0.30m North -> to the LEFT (-)
        engine.resetSeguimiento()
        engine.actualizarPosicion(
            puntoActual = Punto(400000.0, 4400000.0, huso = 30),
            velocidad = 3.6,
            inclinacion = 1.0,
            malla = listOf(Punto(400001.0, 4400000.30, huso = 30, z = 650.0)),
            plantadora = plantadora,
            campo = campo,
            retardo2 = 0.0,
            correccionGps = true,
            usarEjePatron = false,
            rumboGrados = 90.0
        )
        assertEquals(0.30, engine.estadoPlantado.value.desviacionLateral, 1e-6)
        assertTrue(engine.estadoPlantado.value.signoPosicion < 0.0)

        // Heading 180° (South): target 0.20m West -> to the RIGHT (+)
        engine.resetSeguimiento()
        engine.actualizarPosicion(
            puntoActual = Punto(400000.0, 4400000.0, huso = 30),
            velocidad = 3.6,
            inclinacion = 1.0,
            malla = listOf(Punto(399999.80, 4399999.0, huso = 30, z = 650.0)),
            plantadora = plantadora,
            campo = campo,
            retardo2 = 0.0,
            correccionGps = true,
            usarEjePatron = false,
            rumboGrados = 180.0
        )
        assertEquals(0.20, engine.estadoPlantado.value.desviacionLateral, 1e-6)
        assertTrue(engine.estadoPlantado.value.signoPosicion > 0.0)
    }

    private fun assertTrueInRange(value: Double, min: Double, max: Double) {
        assert(value in min..max) { "Expected $value in [$min, $max]" }
    }
}
