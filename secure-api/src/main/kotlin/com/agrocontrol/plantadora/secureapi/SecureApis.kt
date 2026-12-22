package com.agrocontrol.plantadora.secureapi

import android.content.Context
import com.agrocontrol.plantadora.domain.model.AxPullMode
import com.agrocontrol.plantadora.domain.model.Campo
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.EstadoCinematico
import com.agrocontrol.plantadora.domain.model.EstadoPlantado
import com.agrocontrol.plantadora.domain.model.FixQuality
import com.agrocontrol.plantadora.domain.model.GgaData
import com.agrocontrol.plantadora.domain.model.NmeaTrama
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.security.SecureModuleLoader
import kotlinx.coroutines.flow.StateFlow

interface GpsProcessorApi {
    val estado: StateFlow<EstadoCinematico>
    var alturaMastil: Double
    var inclTransversal: Float
    var inclLongitudinal: Float
    var inclinacionLongitudinal: Double
    var inclinacionTransversal: Double

    fun procesarGga(gga: GgaData, ahora: Long = System.currentTimeMillis())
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
    fun getInclinacion(): Double
    fun getInclGrados(): Double
    fun actualizarInclinacionEjes(longitudinal: Double, transversal: Double)
    fun programarRecalculoConvergencia()
}

interface PlantingEngineApi {
    val estadoPlantado: StateFlow<EstadoPlantado>
    val eventoPlantar: StateFlow<Boolean>
    var retardo2sensor: Double

    fun actualizarPosicion(
        puntoActual: Punto,
        velocidad: Double,
        inclinacion: Double,
        malla: List<Punto>,
        plantadora: Plantadora,
        campo: Campo,
        retardo2: Double,
        correccionGps: Boolean
    )

    fun dispararManual()
    fun confirmarPlantado()

    fun actualizarEstadoActuador(
        entrada1: Boolean,
        entrada2: Boolean,
        ahoraMs: Long,
        plantadora: Plantadora,
        medidasSensor: Int
    ): Pair<Boolean, Boolean>

    fun activarSalida1(ahoraMs: Long, plantadora: Plantadora)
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
}

interface CanControllerApi {
    val isOpen: Boolean
    var onFrameReceived: ((canId: Int, len: Long, data: LongArray) -> Unit)?

    fun isInterfaceAvailable(interfaceName: String = "can0"): Boolean
    fun start(context: Context? = null, interfaceName: String = "can0", baudRate: Int = 250_000): Boolean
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
    fun getDigitalInput(channel: Int): Boolean
    fun getDigitalOutput(channel: Int): Boolean
    fun destroy()
}

interface SecureCoreFactory {
    fun verifyIntegrity(context: Context)
    fun createGpsProcessor(configuracion: Configuracion): GpsProcessorApi
    fun createPlantingEngine(configuracion: Configuracion): PlantingEngineApi
    fun calculos(): CalculosApi
    fun puntoCLogic(): PuntoCLogicApi
    fun nmeaParser(): NmeaParserApi
    fun canController(): CanControllerApi
    fun ax021911(): Ax021911Api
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
}
