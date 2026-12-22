package com.agrocontrol.plantadora.data.hardware

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Servicio de control de hardware.
 *
 * Hardware controlado:
 *  - Bus CANopen (Axiomatic AX021911 vía SocketCAN `can0`):
 *      · Entrada 1 (UI1, bit 0 de 6000h:01) ← Sensor 1 (antes CTS)
 *      · Entrada 2 (UI2, bit 1 de 6000h:01) ← Sensor 2 (antes DSR)
 *      · Salida 1  (PO1, bit 0 de 6200h:01) → Electroválvula plantado / avanzar (antes RTS)
 *      · Salida 2  (PO2, bit 1 de 6200h:01) → Electroválvula retorno pistón (antes DTR)
 *      · Salida 3  (PO3, bit 2 de 6200h:01) → Desplazador lateral izquierda (antes RTS desplazador)
 *      · Salida 4  (PO4, bit 3 de 6200h:01) → Desplazador lateral derecha (antes DTR desplazador)
 *  - Puertos USB-Serial (usb-serial-for-android):
 *      · GPS NMEA y sensor inclinómetro
 */
@OptIn(ExperimentalUnsignedTypes::class)
class HardwareIoService(
    private val usbManager: UsbManager,
    private val configuracion: Configuracion,
    private val context: Context? = null
) {
    // ── Estado publicado ──────────────────────────────────────────────────────

    private val _estadoHw = MutableStateFlow(EstadoHardware())
    val estadoHw: StateFlow<EstadoHardware> = _estadoHw

    // ── Puertos USB-Serial (GPS e inclinómetro) ───────────────────────────────

    private var puertoGps: UsbSerialPort? = null
    private var puertoInclinometro: UsbSerialPort? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // ── Apertura de puertos y bus CAN ─────────────────────────────────────────

    suspend fun abrirPuertoControl(): Boolean = withContext(Dispatchers.IO) {
        registrarCallbacksAx()
        val iface = resolverInterfazCan()
        val opened = CanController.start(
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
        if (CanController.isOpen) {
            if (!Ax021911.controllDetected) iniciarControladorAx()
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
        CanController.onFrameReceived = { canId, len, data ->
            if (Ax021911.handlesCobId(canId)) {
                Ax021911.onDataRead(canId, len, data)
            }
        }
        Ax021911.onDigitalInputsChangedCallback = { _, _, _ ->
            publicarEstado()
        }
        Ax021911.onDetectedCallback = {
            publicarEstado()
        }
        Ax021911.onConfiguredCallback = {
            publicarEstado()
        }
    }

    private fun iniciarControladorAx() {
        val pullMode = when (configuracion.entradasPullMode) {
            Ax021911.PullMode.DISABLED.code -> Ax021911.PullMode.DISABLED
            Ax021911.PullMode.PULLUP.code -> Ax021911.PullMode.PULLUP
            else -> Ax021911.PullMode.PULLDOWN
        }
        Ax021911.init(
            targetNodeId = configuracion.canNodeId.coerceIn(1, 127).toUByte(),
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

    // ── Salidas digitales (Electroválvulas vía AX021911 PO1 y PO2) ────────────

    fun salida1(estado: Boolean) {
        Ax021911.setDigitalOutput(Ax021911.OUTPUT_SALIDA_1, estado)
        publicarEstado()
    }

    fun salida2(estado: Boolean) {
        Ax021911.setDigitalOutput(Ax021911.OUTPUT_SALIDA_2, estado)
        publicarEstado()
    }

    // ── Entradas digitales (Sensores vía AX021911 UI1 y UI2) ──────────────────

    fun entrada1(): Boolean = Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_1)

    fun entrada2(): Boolean = Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_2)

    // ── Desplazador hidráulico (vía AX021911 PO3 y PO4) ───────────────────────

    private var contadorDesplazador = 0

    fun actualizarDesplazador() {
        if (configuracion.desplazador) {
            contadorDesplazador = (contadorDesplazador + 1) % 10
        }
    }

    fun salidaIzq(estado: Boolean) {
        if (configuracion.desplazador && (CanController.isOpen || Ax021911.configured)) {
            val activo = estado && contadorDesplazador < configuracion.pulsosDesplazador
            Ax021911.setDigitalOutput(Ax021911.OUTPUT_DESPLAZADOR_IZQ, activo)
            publicarEstado()
        }
    }

    fun salidaDer(estado: Boolean) {
        if (configuracion.desplazador && (CanController.isOpen || Ax021911.configured)) {
            val activo = estado && contadorDesplazador < configuracion.pulsosDesplazador
            Ax021911.setDigitalOutput(Ax021911.OUTPUT_DESPLAZADOR_DER, activo)
            publicarEstado()
        }
    }

    // ── Listado de dispositivos USB disponibles ───────────────────────────────

    fun listarDispositivosUsb(): List<UsbDevice> =
        usbManager.deviceList.values.toList()

    // ── Publicación de estado ─────────────────────────────────────────────────

    private fun publicarEstado() {
        _estadoHw.value = EstadoHardware(
            sensor1 = entrada1(),
            sensor2 = entrada2(),
            valvulaActiva = Ax021911.getDigitalOutput(Ax021911.OUTPUT_SALIDA_1),
            desplazadorIzq = Ax021911.getDigitalOutput(Ax021911.OUTPUT_DESPLAZADOR_IZQ),
            desplazadorDer = Ax021911.getDigitalOutput(Ax021911.OUTPUT_DESPLAZADOR_DER),
            puertoControlAbierto = CanController.isOpen || Ax021911.configured,
            puertoGpsAbierto = puertoGps?.isOpen ?: false,
            controladorCanDetectado = Ax021911.controllDetected,
            controladorCanConfigurado = Ax021911.configured
        )
    }

    fun cerrar() {
        scope.cancel()
        Ax021911.onDigitalInputsChangedCallback = null
        Ax021911.onDetectedCallback = null
        Ax021911.onConfiguredCallback = null
        Ax021911.destroy()
        CanController.onFrameReceived = null
        CanController.stop()
        listOf(puertoGps, puertoInclinometro)
            .forEach { try { it?.close() } catch (_: Exception) {} }
    }
}

// ── DTO de estado del hardware ────────────────────────────────────────────────

data class EstadoHardware(
    val sensor1: Boolean = false,
    val sensor2: Boolean = false,
    val valvulaActiva: Boolean = false,
    val desplazadorIzq: Boolean = false,
    val desplazadorDer: Boolean = false,
    val puertoControlAbierto: Boolean = false,
    val puertoGpsAbierto: Boolean = false,
    val controladorCanDetectado: Boolean = false,
    val controladorCanConfigurado: Boolean = false
)
