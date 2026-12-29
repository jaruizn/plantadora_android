package com.agrocontrol.plantadora.data.hardware

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

@OptIn(ExperimentalUnsignedTypes::class)
object CanOpenMaster {

    const val NMT = 0x000
    const val EMCY = 0x080

    const val SDO_TX = 0x600
    const val SDO_RX = 0x580

    const val RPDO1 = 0x200
    const val RPDO2 = 0x300
    const val RPDO3 = 0x400
    const val RPDO4 = 0x500

    const val TPDO1 = 0x180
    const val TPDO2 = 0x280
    const val TPDO3 = 0x380
    const val TPDO4 = 0x480

    const val HEARTBEAT = 0x700

    // Comandos NMT
    const val NMT_START: UByte = 0x01u
    const val NMT_STOP: UByte = 0x02u
    const val NMT_PRE_OP: UByte = 0x80u
    const val NMT_RESET_NODE: UByte = 0x81u
    const val NMT_RESET_COMM: UByte = 0x82u

    // Estados NMT reportados en Boot-up / Heartbeat
    const val STATE_BOOTUP = 0x00
    const val STATE_STOPPED = 0x04
    const val STATE_OPERATIONAL = 0x05
    const val STATE_PRE_OPERATIONAL = 0x7F

    // Especificadores de comando SDO (CiA 301)
    const val SDO_READ_REQ: UByte = 0x40u
    const val SDO_WRITE_CMD: UByte = 0x22u
    const val SDO_WRITE_1BYTE: UByte = 0x2Fu
    const val SDO_WRITE_2BYTE: UByte = 0x2Bu
    const val SDO_WRITE_4BYTE: UByte = 0x23u
    const val SDO_WRITE_RESP = 0x60
    const val SDO_READ_RESP_MASK = 0xE0
    const val SDO_READ_RESP_PREFIX = 0x40
    const val SDO_ABORT = 0x80

    const val DEFAULT_SDO_TIMEOUT_MS = 300L
    const val DEFAULT_SDO_RETRIES = 2

    sealed class SdoResult {
        data class WriteSuccess(val index: Int, val subIndex: Int) : SdoResult()
        data class ReadSuccess(val index: Int, val subIndex: Int, val value: Int) : SdoResult()
        data class Abort(val index: Int, val subIndex: Int, val abortCode: Int, val description: String) : SdoResult()
        data class Timeout(val index: Int, val subIndex: Int) : SdoResult()
    }

    private class PendingSdo(
        val nodeId: Int,
        val index: Int,
        val subIndex: Int,
        val expectRead: Boolean
    ) {
        val latch = CountDownLatch(1)
        @Volatile var result: SdoResult? = null
    }

    @Volatile
    private var nodeId: UByte = 0u

    private val sdoLock = ReentrantLock()
    private val pendingLock = Any()
    @Volatile
    private var pendingSdo: PendingSdo? = null

    @Volatile
    internal var frameSender: (address: Int, data: UByteArray) -> Unit = { address, data ->
        CanController.send(address, data)
    }

    internal fun resetTransport() {
        frameSender = { address, data ->
            CanController.send(address, data)
        }
    }

    fun setNodeId(id: UByte) {
        nodeId = id
    }

    fun getNodeId(): UByte = nodeId

    //--------------------------------------------------
    // COB-IDs
    //--------------------------------------------------

    fun sdoTxId(targetNodeId: UByte = nodeId): Int = SDO_TX + targetNodeId.toInt()
    fun sdoRxId(targetNodeId: UByte = nodeId): Int = SDO_RX + targetNodeId.toInt()
    fun emcyId(targetNodeId: UByte = nodeId): Int = EMCY + targetNodeId.toInt()
    fun heartbeatId(targetNodeId: UByte = nodeId): Int = HEARTBEAT + targetNodeId.toInt()

    fun rpdoId(pdoNumber: Int, targetNodeId: UByte = nodeId): Int = when (pdoNumber) {
        1 -> RPDO1 + targetNodeId.toInt()
        2 -> RPDO2 + targetNodeId.toInt()
        3 -> RPDO3 + targetNodeId.toInt()
        4 -> RPDO4 + targetNodeId.toInt()
        else -> throw IllegalArgumentException("RPDO inválido: $pdoNumber")
    }

    fun tpdoId(pdoNumber: Int, targetNodeId: UByte = nodeId): Int = when (pdoNumber) {
        1 -> TPDO1 + targetNodeId.toInt()
        2 -> TPDO2 + targetNodeId.toInt()
        3 -> TPDO3 + targetNodeId.toInt()
        4 -> TPDO4 + targetNodeId.toInt()
        else -> throw IllegalArgumentException("TPDO inválido: $pdoNumber")
    }

    //--------------------------------------------------
    // NMT & Heartbeat
    //--------------------------------------------------

    fun startNode(targetNodeId: UByte = nodeId) = nmt(NMT_START, targetNodeId)

    fun stopNode(targetNodeId: UByte = nodeId) = nmt(NMT_STOP, targetNodeId)

    fun preOperational(targetNodeId: UByte = nodeId) = nmt(NMT_PRE_OP, targetNodeId)

    fun resetNode(targetNodeId: UByte = nodeId) = nmt(NMT_RESET_NODE, targetNodeId)

    fun resetCommunication(targetNodeId: UByte = nodeId) = nmt(NMT_RESET_COMM, targetNodeId)

    private fun nmt(cmd: UByte, targetNodeId: UByte = nodeId) =
        frameSender(NMT, ubyteArrayOf(cmd, targetNodeId))

    fun sendHeartbeat(producerNodeId: Int, nmtState: UByte = STATE_OPERATIONAL.toUByte()) {
        frameSender(HEARTBEAT + producerNodeId, ubyteArrayOf(nmtState))
    }

    //--------------------------------------------------
    // SDO Asíncrono (sin espera)
    //--------------------------------------------------

    fun read(index: UInt, sub: UByte, targetNodeId: UByte = nodeId) {
        read(index.toInt(), sub.toInt(), targetNodeId)
    }

    fun read(index: Int, subIndex: Int, targetNodeId: UByte = nodeId) {
        frameSender(sdoTxId(targetNodeId), buildSdoReadFrame(index, subIndex))
    }

    fun writeU8(index: UInt, sub: UByte, value: UByte, targetNodeId: UByte = nodeId) {
        write(index.toInt(), sub.toInt(), value.toInt(), 1, targetNodeId)
    }

    fun writeU16(index: UInt, sub: UByte, value: UInt, targetNodeId: UByte = nodeId) {
        write(index.toInt(), sub.toInt(), value.toInt(), 2, targetNodeId)
    }

    fun writeU32(index: UInt, sub: UByte, value: UInt, targetNodeId: UByte = nodeId) {
        write(index.toInt(), sub.toInt(), value.toInt(), 4, targetNodeId)
    }

    fun write(index: Int, subIndex: Int, value: Int, size: Int, targetNodeId: UByte = nodeId) {
        frameSender(sdoTxId(targetNodeId), buildSdoWriteFrame(index, subIndex, value, size))
    }

    //--------------------------------------------------
    // SDO Síncrono con confirmación (Handshake CiA 301)
    //--------------------------------------------------

    fun writeAndWait(
        index: Int,
        subIndex: Int,
        value: Int,
        size: Int,
        timeoutMs: Long = DEFAULT_SDO_TIMEOUT_MS,
        retries: Int = DEFAULT_SDO_RETRIES,
        targetNodeId: UByte = nodeId
    ): SdoResult {
        val frame = buildSdoWriteFrame(index, subIndex, value, size)
        return executeSdoTransaction(
            targetNodeId = targetNodeId,
            index = index,
            subIndex = subIndex,
            expectRead = false,
            frame = frame,
            timeoutMs = timeoutMs,
            retries = retries
        )
    }

    fun readAndWait(
        index: Int,
        subIndex: Int,
        timeoutMs: Long = DEFAULT_SDO_TIMEOUT_MS,
        retries: Int = DEFAULT_SDO_RETRIES,
        targetNodeId: UByte = nodeId
    ): SdoResult {
        val frame = buildSdoReadFrame(index, subIndex)
        return executeSdoTransaction(
            targetNodeId = targetNodeId,
            index = index,
            subIndex = subIndex,
            expectRead = true,
            frame = frame,
            timeoutMs = timeoutMs,
            retries = retries
        )
    }

    private fun executeSdoTransaction(
        targetNodeId: UByte,
        index: Int,
        subIndex: Int,
        expectRead: Boolean,
        frame: UByteArray,
        timeoutMs: Long,
        retries: Int
    ): SdoResult {
        var finalResult: SdoResult = SdoResult.Timeout(index, subIndex)
        sdoLock.withLock {
            var remaining = (1 + retries).coerceAtLeast(1)
            while (remaining-- > 0) {
                val pending = PendingSdo(
                    nodeId = targetNodeId.toInt(),
                    index = index,
                    subIndex = subIndex,
                    expectRead = expectRead
                )
                synchronized(pendingLock) {
                    pendingSdo = pending
                }

                try {
                    frameSender(sdoTxId(targetNodeId), frame)
                    val completed = pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                    if (completed) {
                        val res = pending.result
                        if (res != null) {
                            finalResult = res
                            break
                        }
                    }
                } finally {
                    synchronized(pendingLock) {
                        if (pendingSdo === pending) {
                            pendingSdo = null
                        }
                    }
                }
            }
        }
        return finalResult
    }

    fun cancelPendingSdo() {
        synchronized(pendingLock) {
            pendingSdo?.let { pending ->
                pending.result = SdoResult.Timeout(pending.index, pending.subIndex)
                pending.latch.countDown()
                pendingSdo = null
            }
        }
    }

    /**
     * Decodifica una respuesta SDO recibida en `0x580 + nodeId` y completa
     * cualquier transacción SDO síncrona pendiente que coincida.
     */
    fun processSdoResponse(data: ByteArray, sourceNodeId: Int = nodeId.toInt()): SdoResult? {
        if (data.size < 8) return null

        val cmd = data[0].toInt() and 0xFF
        val index = ((data[2].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
        val subIndex = data[3].toInt() and 0xFF

        val parsed: SdoResult? = when {
            cmd == SDO_WRITE_RESP -> SdoResult.WriteSuccess(index, subIndex)
            (cmd and SDO_READ_RESP_MASK) == SDO_READ_RESP_PREFIX -> {
                val value = when (cmd) {
                    0x4F -> data[4].toInt() and 0xFF
                    0x4B -> (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
                    0x43, 0x42 -> ByteBuffer.wrap(data, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    else -> ByteBuffer.wrap(data, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                }
                SdoResult.ReadSuccess(index, subIndex, value)
            }
            cmd == SDO_ABORT -> {
                val abortCode = ByteBuffer.wrap(data, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                SdoResult.Abort(index, subIndex, abortCode, decodeSdoAbortCode(abortCode))
            }
            else -> null
        }

        if (parsed != null) {
            synchronized(pendingLock) {
                val pending = pendingSdo
                if (pending != null &&
                    pending.nodeId == sourceNodeId &&
                    pending.index == index &&
                    pending.subIndex == subIndex
                ) {
                    val matchesType = when (parsed) {
                        is SdoResult.WriteSuccess -> !pending.expectRead
                        is SdoResult.ReadSuccess -> pending.expectRead
                        is SdoResult.Abort -> true
                        else -> false
                    }
                    if (matchesType) {
                        pending.result = parsed
                        pending.latch.countDown()
                        pendingSdo = null
                    }
                }
            }
        }

        return parsed
    }

    /**
     * Decodifica un código de aborto SDO estándar CANopen (CiA 301).
     */
    fun decodeSdoAbortCode(abortCode: Int): String {
        return when (abortCode) {
            0x05030000 -> "Toggle bit not alternated"
            0x05040000 -> "SDO protocol timed out"
            0x05040001 -> "Client/server command specifier not valid or unknown"
            0x06010000 -> "Acceso no soportado al objeto"
            0x06010001 -> "Intento de leer un objeto de solo escritura (Write-only)"
            0x06010002 -> "Intento de escribir un objeto de solo lectura (Read-only)"
            0x06020000 -> "El objeto no existe en el Diccionario de Objetos"
            0x06040041 -> "El objeto no puede ser mapeado a PDO"
            0x06040042 -> "Número y longitud de objetos a mapear excede la longitud PDO"
            0x06040043 -> "Incompatibilidad de parámetros generales"
            0x06070010 -> "Incompatibilidad de longitud de datos / Tamaño de parámetro incorrecto"
            0x06090011 -> "El sub-índice especificado no existe"
            0x06090030 -> "Valor de parámetro fuera de rango (Value range of parameter exceeded)"
            0x06090031 -> "Valor de parámetro escrito demasiado alto"
            0x06090032 -> "Valor de parámetro escrito demasiado bajo"
            0x08000000 -> "Error general de acceso"
            0x08000020 -> "Los datos no pueden ser transferidos o guardados"
            0x08000022 -> "Datos no transferibles debido al estado del dispositivo (ej. no está en Pre-Operacional)"
            else -> String.format("Código de aborto no catalogado (0x%08X)", abortCode)
        }
    }

    private fun buildSdoReadFrame(index: Int, subIndex: Int): UByteArray {
        return ubyteArrayOf(
            SDO_READ_REQ,
            (index and 0xFF).toUByte(),
            ((index shr 8) and 0xFF).toUByte(),
            (subIndex and 0xFF).toUByte(),
            0u, 0u, 0u, 0u
        )
    }

    private fun buildSdoWriteFrame(index: Int, subIndex: Int, value: Int, size: Int): UByteArray {
        val payload = UByteArray(8) { 0u }
        payload[0] = when (size) {
            1 -> SDO_WRITE_1BYTE
            2 -> SDO_WRITE_2BYTE
            4 -> SDO_WRITE_4BYTE
            else -> SDO_WRITE_CMD
        }
        payload[1] = (index and 0xFF).toUByte()
        payload[2] = ((index shr 8) and 0xFF).toUByte()
        payload[3] = (subIndex and 0xFF).toUByte()

        val valueArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
        val copyBytes = size.coerceIn(0, 4)
        for (i in 0 until copyBytes) {
            payload[4 + i] = valueArray[i].toUByte()
        }
        return payload
    }

    //--------------------------------------------------
    // PDO
    //--------------------------------------------------

    fun sendRPDO1(data: UByteArray, targetNodeId: UByte = nodeId) =
        frameSender(RPDO1 + targetNodeId.toInt(), data)

    fun sendRPDO2(data: UByteArray, targetNodeId: UByte = nodeId) =
        frameSender(RPDO2 + targetNodeId.toInt(), data)

    fun sendRPDO3(data: UByteArray, targetNodeId: UByte = nodeId) =
        frameSender(RPDO3 + targetNodeId.toInt(), data)

    fun sendRPDO4(data: UByteArray, targetNodeId: UByte = nodeId) =
        frameSender(RPDO4 + targetNodeId.toInt(), data)
}
