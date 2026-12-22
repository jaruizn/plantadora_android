package com.agrocontrol.plantadora.data.hardware

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.agrocontrol.plantadora.domain.model.AxPullMode
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.EstadoHardware
import com.agrocontrol.plantadora.secureapi.Ax021911Api
import com.agrocontrol.plantadora.secureapi.CanControllerApi
import com.agrocontrol.plantadora.secureapi.SecureModules
import com.agrocontrol.plantadora.security.SecureModuleLoader
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Servicio de control de hardware.
 * Delega la comunicación CANopen (`CanController` / `Ax021911`) a `:secure-core` vía `SecureModules`.
 */
class HardwareIoService(
    private val usbManager: UsbManager,
    private val configuracion: Configuracion,
    private val context: Context? = null
) {
    private val _estadoHw = MutableStateFlow(EstadoHardware())
    val estadoHw: StateFlow<EstadoHardware> = _estadoHw

    private var puertoGps: UsbSerialPort? = null
    private var puertoInclinometro: UsbSerialPort? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val canController: CanControllerApi
        get() = SecureModules.canController

    private val ax021911: Ax021911Api
        get() = SecureModules.ax021911

    suspend fun abrirPuertoControl(): Boolean = withContext(Dispatchers.IO) {
        if (!SecureModuleLoader.isSessionUnlocked()) {
            return@withContext false
        }
        registrarCallbacksAx()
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

    suspend fun abrirPuertoDesplazador(): Boolean = withContext(Dispatchers.IO) {
        if (!configuracion.desplazador) return@withContext true
        if (!SecureModuleLoader.isSessionUnlocked()) return@withContext false
        if (canController.isOpen) {
            if (!ax021911.controllDetected) iniciarControladorAx()
            publicarEstado()
            return@withContext true
        }
        abrirPuertoControl()
    }

    suspend fun abrirPuertoGps(baudRate: Int): UsbSerialPort? = withContext(Dispatchers.IO) {
        abrirPuerto(configuracion.puertoGps, baudRate).also {
            puertoGps = it
            publicarEstado()
        }
    }

    suspend fun abrirPuertoInclinometro(): UsbSerialPort? = withContext(Dispatchers.IO) {
        abrirPuerto(configuracion.puertoInclinometro, 9600).also { puertoInclinometro = it }
    }

    private fun resolverInterfazCan(): String {
        val fromLegacy = configuracion.puertoControl.trim()
        if (fromLegacy.startsWith("can", ignoreCase = true)) return fromLegacy
        return configuracion.canInterface.ifBlank { "can0" }
    }

    private fun registrarCallbacksAx() {
        val ax = ax021911
        canController.onFrameReceived = { canId, len, data ->
            if (ax.handlesCobId(canId)) {
                ax.onDataRead(canId, len, data)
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

    private fun abrirPuerto(identificador: String, baudRate: Int): UsbSerialPort? {
        if (identificador.isBlank()) return null
        val availableDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        val driver = availableDrivers.firstOrNull { drv ->
            drv.device.deviceName == identificador ||
                drv.device.productId.toString() == identificador
        } ?: return null

        val connection = usbManager.openDevice(driver.device) ?: return null
        val port = driver.ports.firstOrNull() ?: return null
        return try {
            port.open(connection)
            port.setParameters(baudRate, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port
        } catch (_: Exception) {
            null
        }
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

    private var contadorDesplazador = 0

    fun actualizarDesplazador() {
        if (configuracion.desplazador) {
            contadorDesplazador = (contadorDesplazador + 1) % 10
        }
    }

    fun salidaIzq(estado: Boolean) {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        if (configuracion.desplazador && (canController.isOpen || ax021911.configured)) {
            val activo = estado && contadorDesplazador < configuracion.pulsosDesplazador
            ax021911.setDigitalOutput(Ax021911Api.OUTPUT_DESPLAZADOR_IZQ, activo)
            publicarEstado()
        }
    }

    fun salidaDer(estado: Boolean) {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        if (configuracion.desplazador && (canController.isOpen || ax021911.configured)) {
            val activo = estado && contadorDesplazador < configuracion.pulsosDesplazador
            ax021911.setDigitalOutput(Ax021911Api.OUTPUT_DESPLAZADOR_DER, activo)
            publicarEstado()
        }
    }

    fun listarDispositivosUsb(): List<UsbDevice> =
        usbManager.deviceList.values.toList()

    private fun publicarEstado() {
        if (!SecureModuleLoader.isSessionUnlocked()) return
        val ax = ax021911
        val can = canController
        _estadoHw.value = EstadoHardware(
            sensor1 = entrada1(),
            sensor2 = entrada2(),
            valvulaActiva = ax.getDigitalOutput(Ax021911Api.OUTPUT_SALIDA_1),
            desplazadorIzq = ax.getDigitalOutput(Ax021911Api.OUTPUT_DESPLAZADOR_IZQ),
            desplazadorDer = ax.getDigitalOutput(Ax021911Api.OUTPUT_DESPLAZADOR_DER),
            puertoControlAbierto = can.isOpen || ax.configured,
            puertoGpsAbierto = puertoGps?.isOpen ?: false,
            controladorCanDetectado = ax.controllDetected,
            controladorCanConfigurado = ax.configured
        )
    }

    fun cerrar() {
        scope.cancel()
        if (SecureModuleLoader.isSessionUnlocked()) {
            ax021911.onDigitalInputsChangedCallback = null
            ax021911.onDetectedCallback = null
            ax021911.onConfiguredCallback = null
            ax021911.destroy()
            canController.onFrameReceived = null
            canController.stop()
        }
        listOf(puertoGps, puertoInclinometro)
            .forEach { try { it?.close() } catch (_: Exception) {} }
    }
}
