package com.agrocontrol.plantadora.secureapi

import android.content.Context
import com.agrocontrol.plantadora.domain.model.AxPullMode
import com.agrocontrol.plantadora.domain.model.Campo
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.EstadoCinematico
import com.agrocontrol.plantadora.domain.model.EstadoPlantado
import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.GgaData
import com.agrocontrol.plantadora.domain.model.IMUCalibrationProfile
import com.agrocontrol.plantadora.domain.model.IMUData
import com.agrocontrol.plantadora.domain.model.IMUResponsivenessPreset
import com.agrocontrol.plantadora.domain.model.ImuState
import com.agrocontrol.plantadora.domain.model.NmeaTrama
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.domain.model.PointD
import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.domain.model.Vector3D
import com.agrocontrol.plantadora.security.SecureModuleLoader
import kotlinx.coroutines.flow.StateFlow

interface GpsProcessorApi {
    val estado: StateFlow<EstadoCinematico>

    fun setPlantingOffset(x: Double, y: Double, z: Double)
    fun updateImu(rollDeg: Double, pitchDeg: Double, calibrated: Boolean)

    fun procesarGga(gga: GgaData, ahora: Long = System.currentTimeMillis())
    fun extrapolarPosicion(ahoraMs: Long = System.currentTimeMillis()): Boolean
    fun procesarRmc(velocidadKm: Double, rumbo: Double, timeMs: Int = 0)
    fun procesarVtg(velocidadKm: Double, rumboVerdadero: Double)
    fun procesarHdt(heading: Double)
    fun resetGps()
    fun velocidad(): Double
    fun rumbo(): Double
    fun correccion(): FixQuality
    fun latitud(): Double
    fun longitud(): Double
    fun altitud(): Double
    fun getUtmX(): Double
    fun getUtmY(): Double
    fun getHuso(): Int
    fun setMedidasRumbo(maxPuntos: Int)
    fun programarRecalculoConvergencia()
    fun actualizarConfiguracion(configuracion: Configuracion)
}

interface VehicleTransformApi {
    fun point(reference: PointD, offset: Vector3D): PointD
    fun gpsPoint(offset: Vector3D): PointD
}

interface AngleBufferApi {
    fun add(angleDeg: Double)
    fun clear()
    fun weightedMeanAngle(): Double
}

interface GiroControllerApi {
    val imuState: StateFlow<ImuState>
    val isConfigured: Boolean
    var onImuDataCallback: ((ImuState) -> Unit)?

    fun configure(configuracion: Configuracion)
    fun onDataRead(can0len: Long, can0data: LongArray)
    fun setResponsiveness(percent: Int)
    fun setResponsivenessPreset(preset: IMUResponsivenessPreset)
    fun importCalibration(profile: IMUCalibrationProfile)
    fun exportCalibration(): IMUCalibrationProfile
    fun calibrateStatic(samples: List<IMUData>)
    fun correct(raw: IMUData): IMUData
    fun rotateZ(data: IMUData, position: Int): IMUData
    fun calcRollPitchYawDegrees(imuData: IMUData): Triple<Double, Double, Double>
    fun destroy()
}

interface PlantingEngineApi {
    val estadoPlantado: StateFlow<EstadoPlantado>
    val eventoPlantar: StateFlow<Boolean>
    var retardo2sensor: Double
    /** Callback síncrono invocado inmediatamente en el hilo de cálculo al disparar plantado */
    var onDisparoInmediato: (() -> Unit)?

    fun actualizarPosicion(
        puntoActual: Punto,
        velocidad: Double,
        inclinacion: Double,
        malla: List<Punto>,
        plantadora: Plantadora,
        campo: Campo,
        retardo2: Double,
        correccionGps: Boolean,
        usarEjePatron: Boolean = false,
        rumboGrados: Double? = null
    )

    fun dispararManual()
    fun confirmarPlantado()
    /** Reinicia el estado de seguimiento de posición y objetivos sin afectar la calibración del actuador */
    fun resetSeguimiento()

    fun actualizarEstadoActuador(
        entrada1: Boolean,
        entrada2: Boolean,
        ahoraMs: Long,
        plantadora: Plantadora,
        medidasSensor: Int
    ): Pair<Boolean, Boolean>

    fun activarSalida1(ahoraMs: Long, plantadora: Plantadora)
    fun actualizarConfiguracion(configuracion: Configuracion)
}

interface CalculosApi {
    fun calcularMalla(
        p: Punto,
        xmin: Double,
        ymin: Double,
        angulo: Double,
        campo: Campo
    ): List<Punto>

    fun buscarCercano(qx: Double, qy: Double, puntos: List<Punto>): Punto?
}

interface PuntoCLogicApi {
    fun calcularAnguloC(patron: Patron, utmX: Double, utmY: Double): Double?
    fun desplazarPuntoA(patron: Patron, metros: Double): Punto?
    fun esAnguloValido(angulo: Double): Boolean
}

interface NmeaParserApi {
    fun parsear(linea: String): NmeaTrama?
    fun isChecksumOk(linea: String): Boolean
}

interface CanControllerApi {
    val isOpen: Boolean
    var onFrameReceived: ((canId: Int, len: Long, data: LongArray) -> Unit)?

    fun isInterfaceAvailable(interfaceName: String = "can0"): Boolean
    fun start(context: Context? = null, interfaceName: String = "can0", baudRate: Int = 500_000): Boolean
    fun sendBytes(address: Int, data: ByteArray): Boolean
    fun stop()
}

interface Ax021911Api {
    companion object {
        const val INPUT_SENSOR_1 = 1
        const val INPUT_SENSOR_2 = 2
        const val OUTPUT_SALIDA_1 = 1
        const val OUTPUT_SALIDA_2 = 2
        const val OUTPUT_DESPLAZADOR_IZQ = 3
        const val OUTPUT_DESPLAZADOR_DER = 4
    }

    var debugEnabled: Boolean
    val controllDetected: Boolean
    val configured: Boolean
    var onDetectedCallback: (() -> Unit)?
    var onConfiguredCallback: (() -> Unit)?
    var onDigitalInputsChangedCallback: ((entrada1: Boolean, entrada2: Boolean, bitmap: Int) -> Unit)?

    fun handlesCobId(addr: Int): Boolean
    fun onDataRead(addr: Int, can0len: Long, can0data: LongArray)
    fun initNode(targetNodeId: Int, pullMode: AxPullMode, debounceMs: Int)
    fun setDigitalOutput(channel: Int, state: Boolean)
    fun setPwmOutput(channel: Int, dutyPercent: Int)
    fun setShifterPwm(leftDutyPercent: Int, rightDutyPercent: Int)
    fun getDigitalInput(channel: Int): Boolean
    fun getDigitalOutput(channel: Int): Boolean
    fun getPwmOutput(channel: Int): Int
    fun destroy()
}

interface SecureCoreFactory {
    fun verifyIntegrity(context: Context)
    fun createGpsProcessor(configuracion: Configuracion): GpsProcessorApi
    fun createPlantingEngine(configuracion: Configuracion): PlantingEngineApi
    fun createVehicleTransform(
        gps: PointD,
        headingRad: Double,
        rollRad: Double = 0.0,
        pitchRad: Double = 0.0
    ): VehicleTransformApi
    fun createAngleBuffer(maxSize: Int = 20): AngleBufferApi
    fun calculos(): CalculosApi
    fun puntoCLogic(): PuntoCLogicApi
    fun nmeaParser(): NmeaParserApi
    fun canController(): CanControllerApi
    fun ax021911(): Ax021911Api
    fun giroController(): GiroControllerApi
}

object SecureModules {
    val core: SecureCoreFactory
        get() = SecureModuleLoader.getCoreFactory()

    val calculos: CalculosApi
        get() = core.calculos()

    val puntoCLogic: PuntoCLogicApi
        get() = core.puntoCLogic()

    val nmeaParser: NmeaParserApi
        get() = core.nmeaParser()

    val canController: CanControllerApi
        get() = core.canController()

    val ax021911: Ax021911Api
        get() = core.ax021911()

    val giroController: GiroControllerApi
        get() = core.giroController()
}
