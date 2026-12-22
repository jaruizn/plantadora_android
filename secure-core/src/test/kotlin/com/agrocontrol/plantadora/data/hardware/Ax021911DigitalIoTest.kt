package com.agrocontrol.plantadora.data.hardware

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalUnsignedTypes::class)
class Ax021911DigitalIoTest {

    data class SentFrame(val address: Int, val data: UByteArray)

    private val sentFrames = CopyOnWriteArrayList<SentFrame>()

    @Before
    fun setUp() {
        Ax021911.destroy()
        Ax021911.onDetectedCallback = null
        Ax021911.onConfiguredCallback = null
        Ax021911.onDigitalInputsChangedCallback = null
        Ax021911.onSdoWriteSuccessCallback = null
        Ax021911.onSdoReadSuccessCallback = null
        Ax021911.onEmergencyMessageCallback = null
        Ax021911.onSdoAbortCallback = null
        Ax021911.onCommunicationLossCallback = null
        Ax021911.onCommunicationRecoveredCallback = null
        sentFrames.clear()
        CanOpenMaster.resetTransport()
    }

    @After
    fun tearDown() {
        Ax021911.destroy()
        CanOpenMaster.resetTransport()
    }

    @Test
    fun init_sendsPreOperationalAndProbe1001() {
        CanOpenMaster.frameSender = { address, data ->
            sentFrames.add(SentFrame(address, data.copyOf()))
        }

        Ax021911.init()

        assertEquals(2, sentFrames.size)
        assertEquals(CanOpenMaster.NMT, sentFrames[0].address)
        assertEquals(0x80.toUByte(), sentFrames[0].data[0])
        assertEquals(Ax021911.DEFAULT_NODE_ID, sentFrames[0].data[1])

        assertEquals(0x67F, sentFrames[1].address)
        assertEquals(0x40.toUByte(), sentFrames[1].data[0])
        assertEquals(0x01.toUByte(), sentFrames[1].data[1])
        assertEquals(0x10.toUByte(), sentFrames[1].data[2])
        assertEquals(0x00.toUByte(), sentFrames[1].data[3])
    }

    @Test
    fun configuration_configuresDigitalOutputsInputsAndTpdo4Sequentially() {
        val inFlightSdoCount = AtomicInteger(0)
        val overlapDetected = AtomicInteger(0)
        val configuredLatch = CountDownLatch(1)
        val writtenObjects = CopyOnWriteArrayList<Triple<Int, Int, Int>>()

        Ax021911.onConfiguredCallback = {
            configuredLatch.countDown()
        }

        CanOpenMaster.frameSender = { address, data ->
            sentFrames.add(SentFrame(address, data.copyOf()))
            if (address == 0x67F) {
                val cmd = data[0].toInt() and 0xFF
                val lo = data[1].toInt() and 0xFF
                val hi = data[2].toInt() and 0xFF
                val sub = data[3].toInt() and 0xFF
                if (cmd != 0x40) {
                    val index = (hi shl 8) or lo
                    val value = (data[4].toInt() and 0xFF) or
                        ((data[5].toInt() and 0xFF) shl 8) or
                        ((data[6].toInt() and 0xFF) shl 16) or
                        ((data[7].toInt() and 0xFF) shl 24)
                    writtenObjects.add(Triple(index, sub, value))

                    if (inFlightSdoCount.incrementAndGet() > 1) {
                        overlapDetected.incrementAndGet()
                    }
                    Thread {
                        Thread.sleep(1)
                        inFlightSdoCount.decrementAndGet()
                        Ax021911.onDataRead(
                            0x5FF,
                            8,
                            longArrayOf(0x60, lo.toLong(), hi.toLong(), sub.toLong(), 0, 0, 0, 0)
                        )
                    }.start()
                }
            }
        }

        Ax021911.init(
            targetNodeId = Ax021911.DEFAULT_NODE_ID,
            pullMode = Ax021911.PullMode.PULLDOWN,
            debounceMs = 5
        )
        Ax021911.onDataRead(0x5FF, 8, longArrayOf(0x4F, 0x01, 0x10, 0x00, 0x00, 0, 0, 0))

        assertTrue("La configuración debería completarse", configuredLatch.await(10, TimeUnit.SECONDS))
        assertEquals(0, overlapDetected.get())
        assertTrue(Ax021911.controllDetected)
        assertTrue(Ax021911.configured)

        // Salida 5 deshabilitada y salidas 1..4 en modo Digital On/Off (1000)
        assertTrue(writtenObjects.any { it == Triple(0x6310, 5, 0) })
        for (ch in 1..4) {
            assertTrue(writtenObjects.any { it == Triple(0x6310, ch, 1000) })
            assertTrue(writtenObjects.any { it == Triple(0x2340, ch, 1) })
            assertTrue(writtenObjects.any { it == Triple(0x2341, ch, ch) })
        }

        // Seguridad de fallo: modo aplicar estado predefinido (0x0F) con estado OFF (0x00)
        assertTrue(writtenObjects.any { it == Triple(0x6206, 1, 0x0F) })
        assertTrue(writtenObjects.any { it == Triple(0x6207, 1, 0x00) })

        // Entradas 1..2 en modo digital (10), pulldown (2) y debounce 5 ms
        for (ch in 1..2) {
            assertTrue(writtenObjects.any { it == Triple(0x6112, ch, 10) })
            assertTrue(writtenObjects.any { it == Triple(0x2020, ch, 2) })
            assertTrue(writtenObjects.any { it == Triple(0x2040, ch, 5) })
        }

        // Mapeo TPDO4 -> 6000h:01 (8 bits) con event timer 10 ms
        assertTrue(writtenObjects.any { it == Triple(0x1A03, 1, 0x60000108) })
        assertTrue(writtenObjects.any { it == Triple(0x1803, 5, 10) })
        assertTrue(writtenObjects.any { it == Triple(0x1803, 1, 0x400004FF) })

        // RPDO2 habilitado en 0x37F
        assertTrue(writtenObjects.any { it == Triple(0x1401, 1, 0x4000037F) })
    }

    @Test
    fun digitalOutputs_sendRpdo2BitmapAndDeduplicateUnchangedWrites() {
        val configuredLatch = CountDownLatch(1)
        Ax021911.onConfiguredCallback = { configuredLatch.countDown() }

        CanOpenMaster.frameSender = { address, data ->
            sentFrames.add(SentFrame(address, data.copyOf()))
            if (address == 0x67F && (data[0].toInt() and 0xFF) != 0x40) {
                val lo = data[1].toLong() and 0xFF
                val hi = data[2].toLong() and 0xFF
                val sub = data[3].toLong() and 0xFF
                Thread {
                    Ax021911.onDataRead(0x5FF, 8, longArrayOf(0x60, lo, hi, sub, 0, 0, 0, 0))
                }.start()
            }
        }

        assertTrue(Ax021911.initModule())
        assertTrue(configuredLatch.await(2, TimeUnit.SECONDS))
        sentFrames.clear()

        Ax021911.setDigitalOutput(Ax021911.OUTPUT_SALIDA_1, true)
        Ax021911.setDigitalOutput(Ax021911.OUTPUT_SALIDA_1, true) // repetido: no debe reenviar
        Ax021911.setDigitalOutput(Ax021911.OUTPUT_DESPLAZADOR_IZQ, true)
        Ax021911.setDigitalOutput(Ax021911.OUTPUT_SALIDA_2, true)
        Ax021911.setDigitalOutput(Ax021911.OUTPUT_DESPLAZADOR_DER, true)
        Ax021911.setDigitalOutput(Ax021911.OUTPUT_SALIDA_1, false)
        Ax021911.setAllDigitalOutputsOff()

        val rpdo2Frames = sentFrames.filter { it.address == 0x37F }
        assertEquals(6, rpdo2Frames.size)
        assertEquals(0x01.toUByte(), rpdo2Frames[0].data[2]) // PO1
        assertEquals(0x05.toUByte(), rpdo2Frames[1].data[2]) // PO1 + PO3
        assertEquals(0x07.toUByte(), rpdo2Frames[2].data[2]) // PO1 + PO2 + PO3
        assertEquals(0x0F.toUByte(), rpdo2Frames[3].data[2]) // PO1..PO4
        assertEquals(0x0E.toUByte(), rpdo2Frames[4].data[2]) // PO2..PO4
        assertEquals(0x00.toUByte(), rpdo2Frames[5].data[2]) // Todas OFF
    }

    @Test
    fun digitalInputs_tpdo4AndSdoReadUpdateStateAndNotify() {
        CanOpenMaster.frameSender = { _, _ -> }

        val events = mutableListOf<Triple<Boolean, Boolean, Int>>()
        Ax021911.onDigitalInputsChangedCallback = { in1, in2, bitmap ->
            events.add(Triple(in1, in2, bitmap))
        }

        // TPDO4 (0x4FF): bit0 = UI1 (ON), bit1 = UI2 (OFF) -> 0x01
        Ax021911.onDataRead(0x4FF, 1, longArrayOf(0x01))
        assertTrue(Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_1))
        assertFalse(Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_2))

        // TPDO4 (0x4FF): bit0 = OFF, bit1 = ON -> 0x02
        Ax021911.onDataRead(0x4FF, 1, longArrayOf(0x02))
        assertFalse(Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_1))
        assertTrue(Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_2))

        // Lectura SDO explícita de 6000h:01 con valor 0x03 (ambas ON)
        Ax021911.onDataRead(0x5FF, 8, longArrayOf(0x4F, 0x00, 0x60, 0x01, 0x03, 0, 0, 0))
        assertTrue(Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_1))
        assertTrue(Ax021911.getDigitalInput(Ax021911.INPUT_SENSOR_2))

        assertEquals(
            listOf(
                Triple(true, false, 0x01),
                Triple(false, true, 0x02),
                Triple(true, true, 0x03)
            ),
            events
        )
    }

    @Test
    fun sdoAbort_abortsInitModuleAndReportsCallback() {
        val abortLatch = CountDownLatch(1)
        var capturedIndex = 0
        var capturedAbortCode = 0

        Ax021911.onSdoAbortCallback = { index, _, abortCode, _ ->
            capturedIndex = index
            capturedAbortCode = abortCode
            abortLatch.countDown()
        }

        CanOpenMaster.frameSender = { address, data ->
            sentFrames.add(SentFrame(address, data.copyOf()))
            if (address == 0x67F && (data[0].toInt() and 0xFF) != 0x40) {
                val lo = data[1].toLong() and 0xFF
                val hi = data[2].toLong() and 0xFF
                val sub = data[3].toLong() and 0xFF
                Thread {
                    Ax021911.onDataRead(0x5FF, 8, longArrayOf(0x80, lo, hi, sub, 0x22, 0x00, 0x00, 0x08))
                }.start()
            }
        }

        val ok = Ax021911.initModule()

        assertFalse(ok)
        assertFalse(Ax021911.configured)
        assertTrue(abortLatch.await(2, TimeUnit.SECONDS))
        assertEquals(0x6310, capturedIndex)
        assertEquals(0x08000022, capturedAbortCode)
    }
}
