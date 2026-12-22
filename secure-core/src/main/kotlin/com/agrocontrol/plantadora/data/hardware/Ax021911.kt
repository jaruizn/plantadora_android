package com.agrocontrol.plantadora.data.hardware

import android.annotation.SuppressLint
import android.util.Log
import com.agrocontrol.plantadora.domain.model.AxPullMode
import com.agrocontrol.plantadora.secureapi.Ax021911Api
import java.util.Timer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.timer

/**
 * Controlador CANopen para el módulo Axiomatic AX021911 (8 entradas / 5 salidas)
 * adaptado para la plantadora como sustituto de las líneas RTS/DTR/CTS/DSR serie.
 *
 * Mapeo de canales:
 *  - Entradas digitales (Objeto 6000h:01 vía TPDO4 a 100 Hz):
 *      · UI1 (bit 0) -> Entrada 1 (sensor principal / posición reposo)
 *      · UI2 (bit 1) -> Entrada 2 (segundo sensor / posición extendida)
 *  - Salidas digitales ON/OFF (Objeto 6200h:01 vía RPDO2, byte 2):
 *      · PO1 (bit 0) -> Salida 1 (electroválvula plantado / avanzar)
 *      · PO2 (bit 1) -> Salida 2 (electroválvula retorno pistón)
 *      · PO3 (bit 2) -> Salida 3 (desplazador lateral izquierda)
 *      · PO4 (bit 3) -> Salida 4 (desplazador lateral derecha)
 */
@OptIn(ExperimentalUnsignedTypes::class)
object Ax021911 : Ax021911Api {
    private const val TAG = "AX021911"

    const val DEFAULT_NODE_ID: UByte = 0x7Fu
    const val INPUT_SENSOR_1 = 1
    const val INPUT_SENSOR_2 = 2
    const val OUTPUT_SALIDA_1 = 1
    const val OUTPUT_SALIDA_2 = 2
    const val OUTPUT_DESPLAZADOR_IZQ = 3
    const val OUTPUT_DESPLAZADOR_DER = 4

    enum class PullMode(val code: Int) {
        DISABLED(0),  // Alta impedancia
        PULLUP(1),    // 22kΩ a 12V (para sensores NPN / contacto a masa)
        PULLDOWN(2)   // 22kΩ a GND (por defecto, activo alto >4V / PNP)
    }

    @Volatile override var debugEnabled: Boolean = false
    @Volatile override var controllDetected: Boolean = false
    @Volatile override var configured: Boolean = false

    @Volatile var nodeId: UByte = DEFAULT_NODE_ID
        private set

    @Volatile var inputPullMode: PullMode = PullMode.PULLDOWN
    @Volatile var inputDebounceMs: Int = 5
    @Volatile var tpdoEventTimerMs: Int = 10

    private var timerHB: Timer? = null
    private val timerLock = Any()
    private val configGeneration = AtomicInteger(0)
    private val pendingConfigRuns = AtomicInteger(0)
    private val isConfiguring: Boolean
        get() = pendingConfigRuns.get() > 0

    private val configExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Ax021911-Config").apply { isDaemon = true }
    }

    private val outputLock = Any()
    @Volatile private var digitalOutputsMask: Int = 0
    @Volatile private var digitalInputsMask: Int = 0

    private val rxSdoId: Int get() = CanOpenMaster.sdoRxId(nodeId)
    private val tpdo1Id: Int get() = CanOpenMaster.tpdoId(1, nodeId)
    private val tpdo4Id: Int get() = CanOpenMaster.tpdoId(4, nodeId)
    private val emcyId: Int get() = CanOpenMaster.emcyId(nodeId)
    private val heartbeatId: Int get() = CanOpenMaster.heartbeatId(nodeId)

    // Callbacks opcionales para eventos
    override var onDetectedCallback: (() -> Unit)? = null
    override var onConfiguredCallback: (() -> Unit)? = null
    override var onDigitalInputsChangedCallback: ((entrada1: Boolean, entrada2: Boolean, bitmap: Int) -> Unit)? = null
    var onSdoWriteSuccessCallback: ((index: Int, subIndex: Int) -> Unit)? = null
    var onSdoReadSuccessCallback: ((index: Int, subIndex: Int, value: Int) -> Unit)? = null
    var onEmergencyMessageCallback: ((emcyCode: Int, errorRegister: Int, mfrCode: Int, decodedMsg: String) -> Unit)? = null
    var onSdoAbortCallback: ((index: Int, subIndex: Int, abortCode: Int, description: String) -> Unit)? = null
    var onCommunicationLossCallback: ((producerNodeId: Int) -> Unit)? = null
    var onCommunicationRecoveredCallback: (() -> Unit)? = null

    private inline fun logD(tag: String, msg: () -> String) {
        if (debugEnabled) {
            try { Log.d(tag, msg()) } catch (_: Throwable) {}
        }
    }

    private inline fun logI(tag: String, msg: () -> String) {
        try { Log.i(tag, msg()) } catch (_: Throwable) {}
    }

    private inline fun logW(tag: String, msg: () -> String) {
        try { Log.w(tag, msg()) } catch (_: Throwable) {}
    }

    private inline fun logE(tag: String, msg: () -> String) {
        try { Log.e(tag, msg()) } catch (_: Throwable) {}
    }

    private fun markDetected() {
        val wasDetected = controllDetected
        controllDetected = true
        if (!wasDetected) {
            onDetectedCallback?.invoke()
        }
    }

    override fun handlesCobId(addr: Int): Boolean {
        return addr == rxSdoId ||
            addr == tpdo1Id ||
            addr == tpdo4Id ||
            addr == emcyId ||
            addr == heartbeatId
    }

    override fun destroy() {
        configGeneration.incrementAndGet()
        if (configured) {
            setAllDigitalOutputsOff()
        }
        CanOpenMaster.cancelPendingSdo()
        stopHeartbeatTimer()
        configured = false
        controllDetected = false
        synchronized(outputLock) {
            digitalOutputsMask = 0
        }
        digitalInputsMask = 0
        logD(TAG) { "destroy" }
    }

    private fun stopHeartbeatTimer() {
        synchronized(timerLock) {
            timerHB?.cancel()
            timerHB = null
        }
    }

    private fun startHeartbeatTimer() {
        synchronized(timerLock) {
            timerHB?.cancel()
            timerHB = timer("Ax021911-HB", true, 0, 1000) {
                logD(TAG) { "HeartBeat" }
                sendAppHeartbeat()
            }
        }
    }

    // =========================================================================
    // 1. INICIALIZACIÓN Y GESTIÓN DEL SISTEMA
    // =========================================================================

    fun enterPreOperational() {
        CanOpenMaster.setNodeId(nodeId)
        CanOpenMaster.preOperational(nodeId)
    }

    /**
     * Configura parámetros base e inicia el sondeo CANopen (`1001h:00` en `0x580 + nodeId`).
     */
    override fun initNode(targetNodeId: Int, pullMode: AxPullMode, debounceMs: Int) {
        val mapped = when (pullMode) {
            AxPullMode.DISABLED -> PullMode.DISABLED
            AxPullMode.PULLUP -> PullMode.PULLUP
            AxPullMode.PULLDOWN -> PullMode.PULLDOWN
        }
        init(
            targetNodeId = targetNodeId.coerceIn(1, 127).toUByte(),
            pullMode = mapped,
            debounceMs = debounceMs
        )
    }

    fun init(
        targetNodeId: UByte = DEFAULT_NODE_ID,
        pullMode: PullMode = PullMode.PULLDOWN,
        debounceMs: Int = 5
    ) {
        nodeId = targetNodeId
        inputPullMode = pullMode
        inputDebounceMs = debounceMs.coerceIn(0, 65535)
        CanOpenMaster.setNodeId(nodeId)
        enterPreOperational()
        probeConnection()
        logD(TAG) { "Init probe sent to node 0x${nodeId.toString(16)}" }
    }

    fun reconfigure() {
        configGeneration.incrementAndGet()
        CanOpenMaster.cancelPendingSdo()
        stopHeartbeatTimer()
        configured = false
        requestConfiguration(force = true)
    }

    private fun requestConfiguration(force: Boolean = false) {
        if (!force && (configured || isConfiguring)) return
        val generation = configGeneration.get()
        pendingConfigRuns.incrementAndGet()
        configExecutor.execute {
            try {
                if (generation == configGeneration.get()) {
                    initModuleInternal(generation)
                }
            } finally {
                pendingConfigRuns.decrementAndGet()
            }
        }
    }

    /**
     * Ejecuta la secuencia síncrona completa de configuración del AX021911.
     * No invocar desde el hilo de lectura CAN porque bloquea esperando respuestas SDO.
     */
    fun initModule(): Boolean {
        val generation = configGeneration.get()
        pendingConfigRuns.incrementAndGet()
        return try {
            initModuleInternal(generation)
        } finally {
            pendingConfigRuns.decrementAndGet()
        }
    }

    private fun initModuleInternal(generation: Int): Boolean {
        logD(TAG) { "InitModule (gen=$generation)" }
        CanOpenMaster.setNodeId(nodeId)

        stopHeartbeatTimer()
        enterPreOperational()

        if (!setupDigitalOutputs(generation)) {
            configured = false
            return false
        }

        if (!setupDigitalInputs(generation)) {
            configured = false
            return false
        }

        if (!setupConsumerHeartbeat(generation = generation)) {
            configured = false
            return false
        }

        if (generation != configGeneration.get()) {
            return false
        }

        startHeartbeatTimer()
        CanOpenMaster.startNode(nodeId)
        configured = true
        sendDigitalOutputsPdo()
        onConfiguredCallback?.invoke()
        logI(TAG) { "AX021911 configurado correctamente (DI 1..2 vía TPDO4, DO 1..4 vía RPDO2)" }
        return true
    }

    // =========================================================================
    // 2. RECEPCIÓN Y PROCESAMIENTO DE MENSAJES CAN
    // =========================================================================

    override fun onDataRead(addr: Int, can0len: Long, can0data: LongArray) {
        val len = minOf(can0len.toInt().coerceAtLeast(0), can0data.size)
        val bytes = ByteArray(len) { idx -> can0data[idx].toByte() }
        handleIncomingFrame(addr, len.toLong(), bytes)
    }

    fun onDataRead(addr: UByte, can0len: Long, can0data: LongArray) {
        onDataRead(addr.toInt(), can0len, can0data)
    }

    private fun handleIncomingFrame(addr: Int, can0len: Long, can0data: ByteArray) {
        markDetected()

        if (addr == heartbeatId && can0len >= 1 && can0data.isNotEmpty()) {
            val nmtState = can0data[0].toInt() and 0xFF
            if (nmtState == CanOpenMaster.STATE_BOOTUP) {
                logI(TAG) { "Boot-up detectado en AX021911: lanzando configuración en caliente" }
                if (configured || isConfiguring) {
                    configGeneration.incrementAndGet()
                    CanOpenMaster.cancelPendingSdo()
                    stopHeartbeatTimer()
                    configured = false
                }
                requestConfiguration(force = true)
                return
            } else if (configured && !isConfiguring &&
                (nmtState == CanOpenMaster.STATE_PRE_OPERATIONAL || nmtState == CanOpenMaster.STATE_STOPPED)
            ) {
                logW(TAG) { "AX021911 en estado inesperado (0x${nmtState.toString(16)}), reconfigurando" }
                configured = false
                requestConfiguration(force = true)
            }
        }

        processRead(addr, can0len, can0data)

        if (!configured && !isConfiguring) {
            requestConfiguration()
        }
    }

    private fun processRead(addr: Int, can0len: Long, can0data: ByteArray) {
        val len = minOf(can0len.toInt().coerceAtLeast(0), can0data.size)

        // TPDO4 (1A03h): Mapa de bits de entradas digitales 6000h:01 (byte 0: bit0=UI1, bit1=UI2)
        if (addr == tpdo4Id && len >= 1) {
            val bitmap = can0data[0].toInt() and 0xFF
            updateDigitalInputs(bitmap)
            return
        }

        // Trama de Emergencia CANopen (EMCY: 0x080 + NodeId)
        if (addr == emcyId && len >= 8) {
            handleEmergencyMessage(can0data)
            return
        }

        // Respuestas SDO del módulo (0x580 + NodeId)
        if (addr != rxSdoId || len < 8) return

        when (val result = CanOpenMaster.processSdoResponse(can0data, nodeId.toInt())) {
            is CanOpenMaster.SdoResult.WriteSuccess -> {
                logD(TAG) { "Write SDO OK ${result.index.toString(16)}-${result.subIndex}" }
                onSdoWriteSuccessCallback?.invoke(result.index, result.subIndex)
            }
            is CanOpenMaster.SdoResult.ReadSuccess -> {
                onSdoReadSuccess(result.index, result.subIndex, result.value)
                onSdoReadSuccessCallback?.invoke(result.index, result.subIndex, result.value)
            }
            is CanOpenMaster.SdoResult.Abort -> {
                logE(TAG) {
                    String.format(
                        "SDO Abort en Index: %04X, Sub: %d, Error: %08X - %s",
                        result.index, result.subIndex, result.abortCode, result.description
                    )
                }
                onSdoAbortCallback?.invoke(result.index, result.subIndex, result.abortCode, result.description)
            }
            is CanOpenMaster.SdoResult.Timeout, null -> Unit
        }
    }

    private fun onSdoReadSuccess(index: Int, subIndex: Int, value: Int) {
        logD(TAG) { "Read SDO index:${index.toString(16)}-$subIndex = $value" }

        // 6000h:01 -> DI Read State 8 Input Lines
        if (index == 0x6000 && subIndex == 1) {
            updateDigitalInputs(value and 0xFF)
        }

        if (index == 0x1001) {
            val hasError = (value and 0x01) != 0
            if (!hasError) {
                logD(TAG) { "Registro de Error 1001h: Módulo libre de errores (0x00)" }
            }
        }

        if (index == 0x1003) {
            if (subIndex == 0) {
                logD(TAG) { "Historial de Errores 1003h: $value error(es) registrados" }
            } else {
                val errCode32 = value.toLong() and 0xFFFFFFFFL
                logW(TAG) { String.format("1003h:%02d -> 0x%08X | %s", subIndex, errCode32, decodeErrorCode32(errCode32)) }
            }
        }
    }

    // =========================================================================
    // 3. CONFIGURACIÓN DE SALIDAS Y ENTRADAS DIGITALES
    // =========================================================================

    /**
     * Configura las salidas 1..4 como Digital On/Off (6310h = 1000) controladas por RPDO2 (6200h:01),
     * deshabilita la salida 5 y configura el modo de fallo seguro en OFF (6206h / 6207h).
     */
    private fun setupDigitalOutputs(generation: Int): Boolean {
        // Desactivar salida 5 (no usada)
        if (!sendSdoWriteConfirmed(0x6310, 5, 0, 2, generation)) return false

        for (channel in 1..4) {
            // 6310h: AO Output Type = 1000 (Digital On/Off) [2 bytes]
            if (!sendSdoWriteConfirmed(0x6310, channel, 1000, 2, generation)) return false
            // 2340h: AO Control Input Source = 1 (CANopen Message RPDO) [1 byte]
            if (!sendSdoWriteConfirmed(0x2340, channel, 1, 1, generation)) return false
            // 2341h: AO Control Input Number = channel (1..4 -> 6200h:01 bits 0..3) [1 byte]
            if (!sendSdoWriteConfirmed(0x2341, channel, channel, 1, generation)) return false
            // 2224h: DO Delay Time = 0 ms (respuesta inmediata) [2 bytes]
            if (!sendSdoWriteConfirmed(0x2224, channel, 0, 2, generation)) return false
        }

        // 6202h:01: DO Polarity = 0 (Normal On/Off) [1 byte]
        if (!sendSdoWriteConfirmed(0x6202, 1, 0, 1, generation)) return false

        // 6206h:01: DO Fault Mode = 0x0F (Apply Pre-Defined State para DO1..DO4) [1 byte]
        if (!sendSdoWriteConfirmed(0x6206, 1, 0x0F, 1, generation)) return false

        // 6207h:01: DO Fault State = 0x00 (TODAS OFF en caso de fallo; por defecto es 1=ON) [1 byte]
        if (!sendSdoWriteConfirmed(0x6207, 1, 0x00, 1, generation)) return false

        // Habilitar RPDO2 (0x300 + nodeId): mapeo fijo 1601h -> bytes 0-1=7300:05, byte 2=6200:01
        if (!enableRPDO2(false, generation)) return false
        if (!enableRPDO2(true, generation)) return false

        return true
    }

    /**
     * Configura UI1 y UI2 como entradas digitales (6112h = 10) con modo pull (2020h) y
     * antirebote (2040h), y remapea TPDO4 (1A03h) a 6000h:01 cada [tpdoEventTimerMs] ms.
     */
    private fun setupDigitalInputs(generation: Int): Boolean {
        for (channel in 1..2) {
            // 6112h: AI Operating Mode = 10 (Digital Input On/Off) [1 byte]
            if (!sendSdoWriteConfirmed(0x6112, channel, 10, 1, generation)) return false
            // 2020h: DI Pullup/Down Mode (0=Disabled, 1=Pullup, 2=Pulldown) [1 byte]
            if (!sendSdoWriteConfirmed(0x2020, channel, inputPullMode.code, 1, generation)) return false
            // 2040h: DI Debounce Time en ms [2 bytes]
            if (!sendSdoWriteConfirmed(0x2040, channel, inputDebounceMs, 2, generation)) return false
        }

        // 6002h:01: DI Polarity = 0 (Normal On/Off) [1 byte]
        if (!sendSdoWriteConfirmed(0x6002, 1, 0, 1, generation)) return false

        return setupDigitalInputsTpdo4(generation)
    }

    /**
     * Remapea TPDO4 (1803h / 1A03h) siguiendo DS-301 (Manual sección 2.2.14/2.2.15)
     * para transmitir 6000h:01 (8 bits) periódicamente cada [tpdoEventTimerMs] ms.
     */
    private fun setupDigitalInputsTpdo4(generation: Int): Boolean {
        val node = nodeId.toInt()
        val disabledCobId = 0xC0000480.toInt() + node
        val enabledCobId = 0x40000480 + node
        val eventMs = tpdoEventTimerMs.coerceIn(1, 65535)

        // a) Destruir TPDO4
        if (!sendSdoWriteConfirmed(0x1803, 1, disabledCobId, 4, generation)) return false
        // b) Deshabilitar mapeo
        if (!sendSdoWriteConfirmed(0x1A03, 0, 0, 1, generation)) return false
        // c) Mapear 6000h sub 01h longitud 8 bits -> 0x60000108
        if (!sendSdoWriteConfirmed(0x1A03, 1, 0x60000108, 4, generation)) return false
        // d) Habilitar mapeo con 1 entrada
        if (!sendSdoWriteConfirmed(0x1A03, 0, 1, 1, generation)) return false
        // e) Event-timer (ms) en 1803h:05
        if (!sendSdoWriteConfirmed(0x1803, 5, eventMs, 2, generation)) return false
        // f) Crear/habilitar TPDO4
        return sendSdoWriteConfirmed(0x1803, 1, enabledCobId, 4, generation)
    }

    private fun enableRPDO2(enable: Boolean, generation: Int = configGeneration.get()): Boolean {
        val node = nodeId.toInt()
        val cobId = if (enable) {
            0x40000300 + node
        } else {
            0xC0000300.toInt() + node
        }
        return sendSdoWriteConfirmed(0x1401, 1, cobId, 4, generation)
    }

    // =========================================================================
    // 4. LECTURA Y ESCRITURA EN TIEMPO REAL DE E/S DIGITALES
    // =========================================================================

    override fun setDigitalOutput(channel: Int, state: Boolean) {
        require(channel in 1..4) { "El canal de salida debe estar entre 1 y 4" }
        val bit = 1 shl (channel - 1)
        val changed = synchronized(outputLock) {
            val updated = if (state) (digitalOutputsMask or bit) else (digitalOutputsMask and bit.inv())
            val diff = updated != digitalOutputsMask
            digitalOutputsMask = updated
            diff
        }
        if (changed && configured) {
            sendDigitalOutputsPdo()
        }
    }

    fun setDigitalOutputs(out1: Boolean, out2: Boolean, out3: Boolean, out4: Boolean) {
        var mask = 0
        if (out1) mask = mask or 0x01
        if (out2) mask = mask or 0x02
        if (out3) mask = mask or 0x04
        if (out4) mask = mask or 0x08
        val changed = synchronized(outputLock) {
            val diff = mask != digitalOutputsMask
            digitalOutputsMask = mask
            diff
        }
        if (changed && configured) {
            sendDigitalOutputsPdo()
        }
    }

    fun setAllDigitalOutputsOff() {
        synchronized(outputLock) {
            digitalOutputsMask = 0
        }
        if (configured) {
            sendDigitalOutputsPdo()
        }
    }

    override fun getDigitalOutput(channel: Int): Boolean {
        require(channel in 1..4) { "El canal de salida debe estar entre 1 y 4" }
        val bit = 1 shl (channel - 1)
        return (digitalOutputsMask and bit) != 0
    }

    fun sendDigitalOutputsPdo() {
        val mask = synchronized(outputLock) { digitalOutputsMask and 0x0F }
        // RPDO2 (1601h): bytes 0-1 = 7300h:05 (0), byte 2 = 6200h:01 (bitmap DO1..DO5)
        val payload = ubyteArrayOf(0u, 0u, mask.toUByte(), 0u, 0u, 0u, 0u, 0u)
        CanOpenMaster.sendRPDO2(payload, nodeId)
    }

    override fun getDigitalInput(channel: Int): Boolean {
        require(channel in 1..7) { "El canal de entrada debe estar entre 1 y 7" }
        val bit = 1 shl (channel - 1)
        return (digitalInputsMask and bit) != 0
    }

    fun readDigitalInputs() {
        sendSdoRead(0x6000, 1)
    }

    private fun updateDigitalInputs(bitmap: Int) {
        val masked = bitmap and 0x7F
        val previous = digitalInputsMask
        digitalInputsMask = masked
        if (masked != previous) {
            val in1 = (masked and 0x01) != 0
            val in2 = (masked and 0x02) != 0
            onDigitalInputsChangedCallback?.invoke(in1, in2, masked)
        }
    }

    // =========================================================================
    // 5. HEARTBEAT, SONDEO Y DIAGNÓSTICO
    // =========================================================================

    fun setupConsumerHeartbeat(
        appNodeId: Int = 1,
        timeoutMs: Int = 2000,
        stopMode: Int = 0,
        generation: Int = configGeneration.get()
    ): Boolean {
        require(appNodeId in 1..127) { "El appNodeId debe estar entre 1 y 127" }
        require(timeoutMs > 0) { "El timeout debe ser mayor a 0 ms" }

        val configValue = ((appNodeId and 0xFF) shl 16) or (timeoutMs and 0xFFFF)
        if (!sendSdoWriteConfirmed(0x1016, 1, configValue, 4, generation)) return false
        return sendSdoWriteConfirmed(0x1029, 1, stopMode, 1, generation)
    }

    fun disableConsumerHeartbeat(): Boolean {
        return sendSdoWriteConfirmed(0x1016, 1, 0, 4)
    }

    fun sendAppHeartbeat(appNodeId: Int = 1, nmtState: UByte = CanOpenMaster.STATE_OPERATIONAL.toUByte()) {
        CanOpenMaster.sendHeartbeat(appNodeId, nmtState)
    }

    fun enableModuleHeartbeat(intervalMs: Int = 500): Boolean {
        require(intervalMs == 0 || intervalMs in 10..65535) {
            "El intervalo Producer Heartbeat (1017h) debe ser 0 o estar entre 10 y 65535 ms"
        }
        return sendSdoWriteConfirmed(0x1017, 0, intervalMs, 2)
    }

    fun probeConnection() {
        sendSdoRead(0x1001, 0)
    }

    fun recoverCommunication(appNodeId: Int = 1) {
        sendAppHeartbeat(appNodeId)
        reconfigure()
        logI(TAG) { "Procedimiento de restablecimiento de comunicación iniciado." }
        onCommunicationRecoveredCallback?.invoke()
    }

    fun sendSdoRead(index: Int, subIndex: Int) {
        CanOpenMaster.read(index, subIndex, nodeId)
    }

    @SuppressLint("DefaultLocale")
    private fun sendSdoWriteConfirmed(
        index: Int,
        subIndex: Int,
        value: Int,
        size: Int,
        generation: Int = configGeneration.get()
    ): Boolean {
        if (generation != configGeneration.get()) return false

        logD(TAG) {
            String.format(
                "SDO [Escribiendo...] Index: %04Xh | Sub: %d | Size: %d | Value: %x",
                index, subIndex, size, value
            )
        }

        return when (val result = CanOpenMaster.writeAndWait(index, subIndex, value, size, targetNodeId = nodeId)) {
            is CanOpenMaster.SdoResult.WriteSuccess -> true
            is CanOpenMaster.SdoResult.Abort -> {
                logW(TAG) {
                    String.format(
                        "Confirmación SDO Abort en Index: %04Xh | Sub: %d -> %s",
                        index, subIndex, result.description
                    )
                }
                false
            }
            is CanOpenMaster.SdoResult.Timeout -> {
                logW(TAG) {
                    String.format(
                        "Timeout esperando confirmación SDO en Index: %04Xh | Sub: %d",
                        index, subIndex
                    )
                }
                false
            }
            is CanOpenMaster.SdoResult.ReadSuccess -> false
        }
    }

    private fun handleEmergencyMessage(data: ByteArray) {
        val emcyCode = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        val errorRegister = data[2].toInt() and 0xFF
        val mfrCode = (data[3].toInt() and 0xFF) or ((data[4].toInt() and 0xFF) shl 8)

        val fullCode = ((mfrCode.toLong() and 0xFFFFL) shl 16) or (emcyCode.toLong() and 0xFFFFL)
        val decodedMsg = decodeErrorCode32(fullCode)

        logE(TAG) {
            String.format(
                "ALERTA EMCY -> EMCY: %04Xh, Reg1001: %02Xh, MfrCode: %04Xh | %s",
                emcyCode, errorRegister, mfrCode, decodedMsg
            )
        }

        onEmergencyMessageCallback?.invoke(emcyCode, errorRegister, mfrCode, decodedMsg)

        val errorDesc = (mfrCode shr 8) and 0xFF
        val channelId = mfrCode and 0xFF
        if (emcyCode == 0x8130 && errorDesc == 0x80) {
            logW(TAG) { "Fallo de comunicación Heartbeat detectado para el nodo productor ID $channelId" }
            onCommunicationLossCallback?.invoke(channelId)
            stopHeartbeatTimer()
            recoverCommunication()
        }
    }

    @SuppressLint("DefaultLocale")
    fun decodeErrorCode32(errorCode: Long): String {
        val emcy = (errorCode and 0xFFFFL).toInt()
        val channelId = ((errorCode shr 16) and 0xFFL).toInt()
        val errorDesc = ((errorCode shr 24) and 0xFFL).toInt()

        if (errorCode == 0L) return "EMCY Error Reset (Fallo resuelto / Módulo en estado correcto)"

        return when {
            emcy == 0xF001 && errorDesc == 0x40 -> "Sobrecarga positiva / Fuera de rango alto en Entrada $channelId"
            emcy == 0xF001 && errorDesc == 0x50 -> "Sobrecarga negativa / Fuera de rango bajo en Entrada $channelId"
            emcy == 0xF002 && errorDesc == 0x10 -> "Circuito abierto / Cable cortado en Salida $channelId"
            emcy == 0x2310 && errorDesc == 0x00 -> "Cortocircuito en Salida $channelId (Corriente excesiva / Corto a GND o Vcc)"
            emcy == 0x3100 && errorDesc == 0x40 -> "Sobretensión de alimentación (Overvoltage Vps)"
            emcy == 0x3100 && errorDesc == 0x50 -> "Subtensión de alimentación (Undervoltage Vps - Batería baja)"
            emcy == 0x4200 && errorDesc == 0x40 -> "Sobretemperatura interna del microcontrolador (Over Temp)"
            emcy == 0x8100 -> "Timeout en recepción de RPDO (CAN Timeout)"
            emcy == 0x8130 && errorDesc == 0x10 -> "Fallo de Lifeguard / Node Guarding"
            emcy == 0x8130 && errorDesc == 0x80 -> "Timeout de Heartbeat del nodo productor ID $channelId"
            emcy == 0x8140 || emcy == 0x8400 -> "Evento Bus OFF en el controlador CAN"
            else -> String.format(
                "Error desconocido (EMCY: 0x%04X, Desc: 0x%02X, Canal: %d)",
                emcy, errorDesc, channelId
            )
        }
    }

    fun decodeSdoAbortCode(abortCode: Int): String = CanOpenMaster.decodeSdoAbortCode(abortCode)
}
