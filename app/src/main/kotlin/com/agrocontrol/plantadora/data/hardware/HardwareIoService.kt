package com.agrocontrol.plantadora.data.hardware

import android.content.Context
import com.agrocontrol.plantadora.domain.model.AxPullMode
import com.agrocontrol.plantadora.domain.model.CanConstants
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.EstadoHardware
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.secureapi.Ax021911Api
import com.agrocontrol.plantadora.secureapi.CanControllerApi
import com.agrocontrol.plantadora.secureapi.GiroControllerApi
import com.agrocontrol.plantadora.secureapi.PlantingEngineApi
import com.agrocontrol.plantadora.secureapi.SecureModules
import com.agrocontrol.plantadora.security.SecureModuleLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Servicio de control de hardware.
 * Orquesta el bus CAN (`CanController`), el módulo de válvulas/entradas (`Ax021911`)
 * y el inclinómetro IMU por CANbus (`GiroController`).
 */
class HardwareIoService(
    @Volatile private var configuracion: Configuracion,
    private val context: Context? = null
) {
    private val _estadoHw = MutableStateFlow(EstadoHardware())
    val estadoHw: StateFlow<EstadoHardware> = _estadoHw

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val actuatorRunning = AtomicBoolean(false)
    private var actuatorThread: Thread? = null

    @Volatile private var testManualIzq = false
    @Volatile private var testManualDer = false
    private val testManualActivo: Boolean
        get() = testManualIzq || testManualDer

    fun configActual(): Configuracion = configuracion

    fun actualizarConfiguracion(nuevaConfig: Configuracion) {
        configuracion = nuevaConfig
        if (!nuevaConfig.desplazador && !testManualActivo) {
            aplicarPwmDesplazador(izqDuty = 0, derDuty = 0, respetarConfig = false)
        }
    }

    fun iniciarBucleActuador(
        plantingEngineProvider: () -> PlantingEngineApi?,
        plantadoraProvider: () -> Plantadora?,
        enMarchaProvider: () -> Boolean = { false }
    ) {
        if (actuatorRunning.getAndSet(true)) return
        val thread = Thread({
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            }
            while (actuatorRunning.get()) {
                val engine = plantingEngineProvider()
                val pl = plantadoraProvider()
                if (engine != null && pl != null && SecureModuleLoader.isSessionUnlocked()) {
                    val (s1, s2) = engine.actualizarEstadoActuador(
                        entrada1 = entrada1(),
                        entrada2 = entrada2(),
                        ahoraMs = System.currentTimeMillis(),
                        plantadora = pl,
                        medidasSensor = configuracion.medidasSensor
                    )
                    if (s1 != ax021911.getDigitalOutput(Ax021911Api.OUTPUT_SALIDA_1)) {
                        salida1(s1)
                    }
                    if (s2 != ax021911.getDigitalOutput(Ax021911Api.OUTPUT_SALIDA_2)) {
                        salida2(s2)
                    }

                    // Control automático del desplazador lateral (PWM por hardware en AX021911 vía RPDO1)
                    if (!testManualActivo) {
                        if (configuracion.desplazador && enMarchaProvider()) {
                            val duty = configuracion.dutyPwmDesplazador()
                            val st = engine.estadoPlantado.value
                            val desvioCm = st.desviacionLateral * 100.0
                            if (st.puntoCercano != null && desvioCm > configuracion.bandaMuerta) {
                                when {
                                    st.signoPosicion > 0.0 -> aplicarPwmDesplazador(izqDuty = 0, derDuty = duty, respetarConfig = true)
                                    st.signoPosicion < 0.0 -> aplicarPwmDesplazador(izqDuty = duty, derDuty = 0, respetarConfig = true)
                                    else -> aplicarPwmDesplazador(izqDuty = 0, derDuty = 0, respetarConfig = true)
                                }
                            } else {
                                aplicarPwmDesplazador(izqDuty = 0, derDuty = 0, respetarConfig = true)
                            }
                        } else {
                            aplicarPwmDesplazador(izqDuty = 0, derDuty = 0, respetarConfig = false)
                        }
                    }
                }
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "ActuatorControlThread").apply { isDaemon = true }
        actuatorThread = thread
        thread.start()
    }

    fun activarValvulaInmediata(plantadora: Plantadora, plantingEngine: PlantingEngineApi) {
        plantingEngine.activarSalida1(System.currentTimeMillis(), plantadora)
        salida1(true)
    }

    private val canController: CanControllerApi
        get() = SecureModules.canController

    private val ax021911: Ax021911Api
        get() = SecureModules.ax021911

    private val giroController: GiroControllerApi
        get() = SecureModules.giroController

    suspend fun abrirBusCan(): Boolean = withContext(Dispatchers.IO) {
        if (!SecureModuleLoader.isSessionUnlocked()) {
            return@withContext false
        }
        giroController.configure(configuracion)
        registrarCallbacksCan()
        val iface = resolverInterfazCan()
        val opened = canController.start(
            context = context,
            interfaceName = iface,
            baudRate = configuracion.canBaudRate
        )
        if (!opened) {
            publicarEstado()
            return@withContext false
        }
        iniciarControladorAx()
        publicarEstado()
        true
    }

    suspend fun reiniciarBusCan(nuevaConfig: Configuracion): Boolean = withContext(Dispatchers.IO) {
        configuracion = nuevaConfig
        if (!SecureModuleLoader.isSessionUnlocked()) {
            return@withContext false
        }
        ax021911.destroy()
        canController.stop()
        abrirBusCan()
    }

    suspend fun abrirPuertoDesplazador(): Boolean = withContext(Dispatchers.IO) {
        if (!configuracion.desplazador) return@withContext true
        if (!SecureModuleLoader.isSessionUnlocked()) return@withContext false
        if (canController.isOpen) {
            if (!ax021911.controllDetected) iniciarControladorAx()
            publicarEstado()
            return@withContext true
        }
        abrirBusCan()
    }

    private fun resolverInterfazCan(): String {
        val fromLegacy = configuracion.puertoControl.trim()
        if (fromLegacy.startsWith("can", ignoreCase = true)) return fromLegacy
        return configuracion.canInterface.ifBlank { "can0" }
    }

    private fun registrarCallbacksCan() {
        val ax = ax021911
        val giro = giroController
        canController.onFrameReceived = { canId, len, data ->
            when {
                canId == CanConstants.GIROSCOPE_WIT -> {
                    giro.onDataRead(len, data)
                }
                ax.handlesCobId(canId) -> {
                    ax.onDataRead(canId, len, data)
                }
            }
        }
        ax.onDigitalInputsChangedCallback = { _, _, _ ->
            publicarEstado()
        }
        ax.onDetectedCallback = {
            publicarEstado()
        }
        ax.onConfiguredCallback = {
            publicarEstado()
        }
    }

    private fun iniciarControladorAx() {
        val pullMode = when (configuracion.entradasPullMode) {
            AxPullMode.DISABLED.code -> AxPullMode.DISABLED
            AxPullMode.PULLUP.code -> AxPullMode.PULLUP
            else -> AxPullMode.PULLDOWN
        }
        ax021911.initNode(
            targetNodeId = configuracion.canNodeId.coerceIn(1, 127),
            pullMode = pullMode,
            debounceMs = configuracion.entradasDebounceMs
        )
    }

    fun salida1(estado: Boolean) {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        ax021911.setDigitalOutput(Ax021911Api.OUTPUT_SALIDA_1, estado)
        publicarEstado()
    }

    fun salida2(estado: Boolean) {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        ax021911.setDigitalOutput(Ax021911Api.OUTPUT_SALIDA_2, estado)
        publicarEstado()
    }

    fun entrada1(): Boolean =
        if (SecureModuleLoader.isSessionUnlocked()) ax021911.getDigitalInput(Ax021911Api.INPUT_SENSOR_1) else false

    fun entrada2(): Boolean =
        if (SecureModuleLoader.isSessionUnlocked()) ax021911.getDigitalInput(Ax021911Api.INPUT_SENSOR_2) else false

    fun salidaIzq(estado: Boolean) {
        val duty = if (estado) configuracion.dutyPwmDesplazador() else 0
        aplicarPwmDesplazador(izqDuty = duty, derDuty = 0, respetarConfig = true)
    }

    fun salidaDer(estado: Boolean) {
        val duty = if (estado) configuracion.dutyPwmDesplazador() else 0
        aplicarPwmDesplazador(izqDuty = 0, derDuty = duty, respetarConfig = true)
    }

    fun testManualDesplazadorIzq(activo: Boolean) {
        testManualIzq = activo
        if (activo) testManualDer = false
        val duty = if (activo) configuracion.dutyPwmDesplazador() else 0
        aplicarPwmDesplazador(izqDuty = duty, derDuty = 0, respetarConfig = false)
    }

    fun testManualDesplazadorDer(activo: Boolean) {
        testManualDer = activo
        if (activo) testManualIzq = false
        val duty = if (activo) configuracion.dutyPwmDesplazador() else 0
        aplicarPwmDesplazador(izqDuty = 0, derDuty = duty, respetarConfig = false)
    }

    private fun aplicarPwmDesplazador(izqDuty: Int, derDuty: Int, respetarConfig: Boolean) {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        if (!canController.isOpen && !ax021911.configured) return

        val habilitado = !respetarConfig || configuracion.desplazador
        val rawIzq = if (habilitado) izqDuty.coerceIn(0, 100) else 0
        val rawDer = if (habilitado) derDuty.coerceIn(0, 100) else 0
        val (targetIzq, targetDer) = when {
            rawIzq > 0 && rawDer > 0 -> 0 to 0
            else -> rawIzq to rawDer
        }

        val curIzq = ax021911.getPwmOutput(Ax021911Api.OUTPUT_DESPLAZADOR_IZQ)
        val curDer = ax021911.getPwmOutput(Ax021911Api.OUTPUT_DESPLAZADOR_DER)
        if (targetIzq != curIzq || targetDer != curDer) {
            ax021911.setShifterPwm(targetIzq, targetDer)
            publicarEstado()
        }
    }

    fun publicarEstado() {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        val ax = ax021911
        val can = canController
        val giro = giroController
        _estadoHw.value = EstadoHardware(
            sensor1 = entrada1(),
            sensor2 = entrada2(),
            valvulaActiva = ax.getDigitalOutput(Ax021911Api.OUTPUT_SALIDA_1),
            valvula2Activa = ax.getDigitalOutput(Ax021911Api.OUTPUT_SALIDA_2),
            desplazadorIzq = ax.getDigitalOutput(Ax021911Api.OUTPUT_DESPLAZADOR_IZQ),
            desplazadorDer = ax.getDigitalOutput(Ax021911Api.OUTPUT_DESPLAZADOR_DER),
            puertoControlAbierto = can.isOpen || ax.configured,
            puertoGpsAbierto = GpsServiceManager.portOpen.value,
            controladorCanDetectado = ax.controllDetected,
            controladorCanConfigurado = ax.configured,
            imuDetectado = giro.isConfigured,
            imuCalibrado = giro.imuState.value.calibrated
        )
    }

    fun cerrar() {
        actuatorRunning.set(false)
        actuatorThread?.interrupt()
        actuatorThread = null
        scope.cancel()
        if (SecureModuleLoader.isSessionUnlocked()) {
            ax021911.onDigitalInputsChangedCallback = null
            ax021911.onDetectedCallback = null
            ax021911.onConfiguredCallback = null
            ax021911.destroy()
            giroController.destroy()
            canController.onFrameReceived = null
            canController.stop()
        }
    }
}
