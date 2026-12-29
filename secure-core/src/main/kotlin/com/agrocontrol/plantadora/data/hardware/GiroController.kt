package com.agrocontrol.plantadora.data.hardware

import android.util.Log
import com.agrocontrol.plantadora.domain.model.CanConstants
import com.agrocontrol.plantadora.domain.model.Configuracion
import com.agrocontrol.plantadora.domain.model.IMUCalibStatus
import com.agrocontrol.plantadora.domain.model.IMUCalibrationProfile
import com.agrocontrol.plantadora.domain.model.IMUData
import com.agrocontrol.plantadora.domain.model.IMUResponsivenessPreset
import com.agrocontrol.plantadora.domain.model.ImuState
import com.agrocontrol.plantadora.secureapi.GiroControllerApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Calendar
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Controlador del inclinómetro / IMU WIT conectado por bus CAN (ID 0x50).
 * Migrado desde `niveladora_develop` sustituyendo EventBus por StateFlow/callbacks.
 */
@OptIn(ExperimentalUnsignedTypes::class)
object GiroController : GiroControllerApi {

    private const val TAG = "GiroController"

    private val _imuState = MutableStateFlow(ImuState())
    override val imuState: StateFlow<ImuState> = _imuState

    @Volatile
    override var onImuDataCallback: ((ImuState) -> Unit)? = null

    var angle = arrayOf(0.0, 0.0, 0.0)
        private set
    private var accel = arrayOf(0.toShort(), 0.toShort(), 0.toShort())
    private var angular = arrayOf(0.toShort(), 0.toShort(), 0.toShort())

    @Volatile
    override var isConfigured = false
        private set

    private var imuData = IMUData()
    private val lock = Any()

    @Volatile
    private var imuPosition: Int = 0

    @Volatile
    private var witPositionHorizontal: Boolean = true

    @Volatile
    private var calibStatus: IMUCalibStatus = IMUCalibStatus.UNCALIB

    val imuCalibrator = IMUCalibrator()
    val tiltKalmanFilter = TiltKalmanFilter()

    override fun configure(configuracion: Configuracion) {
        imuPosition = configuracion.imuPosition
        witPositionHorizontal = configuracion.witPositionHorizontal
        calibStatus = configuracion.imuCalibStatus
        imuCalibrator.importCalibration(configuracion.imuCalibrationProfile)
        tiltKalmanFilter.setResponsiveness(configuracion.imuResponsiveness)
    }

    override fun setResponsiveness(percent: Int) {
        tiltKalmanFilter.setResponsiveness(percent)
    }

    override fun setResponsivenessPreset(preset: IMUResponsivenessPreset) {
        tiltKalmanFilter.setPreset(preset)
    }

    override fun importCalibration(profile: IMUCalibrationProfile) {
        imuCalibrator.importCalibration(profile)
        calibStatus = IMUCalibStatus.CALIBRATED
    }

    override fun exportCalibration(): IMUCalibrationProfile {
        return imuCalibrator.exportCalibration()
    }

    override fun calibrateStatic(samples: List<IMUData>) {
        imuCalibrator.calibrateStatic(samples)
        calibStatus = IMUCalibStatus.CALIBRATED
    }

    override fun correct(raw: IMUData): IMUData {
        return imuCalibrator.correct(raw)
    }

    private fun complete() {
        val rawCopy = imuData.copy()
        val state = if (calibStatus == IMUCalibStatus.CALIBRATED) {
            val imuDataRot = rotateZ(rawCopy, imuPosition)
            val correctedData = imuCalibrator.correct(imuDataRot)
            tiltKalmanFilter.update(
                correctedData.gx, correctedData.gy, correctedData.gz,
                correctedData.ax, correctedData.ay, correctedData.az
            )
            ImuState(
                raw = rawCopy,
                calibrated = true,
                rollDeg = tiltKalmanFilter.getRollDeg(),
                pitchDeg = tiltKalmanFilter.getPitchDeg(),
                yawDeg = 0.0
            )
        } else {
            ImuState(raw = rawCopy, calibrated = false)
        }
        _imuState.value = state
        onImuDataCallback?.invoke(state)
    }

    private fun setAngle(dataA: Short, dataB: Short, dataC: Short) {
        angle[0] = ((dataA / 32768.0 * 180.0 + 180) % 360 + 360) % 360 - 180
        angle[1] = ((dataB / 32768.0 * 180.0 + 180) % 360 + 360) % 360 - 180
        angle[2] = ((dataC / 32768.0 * 180.0 + 180) % 360 + 360) % 360 - 180
    }

    private fun setAcceleration(dataA: Short, dataB: Short, dataC: Short) {
        accel[0] = dataA
        accel[1] = dataB
        accel[2] = dataC
        imuData.ax = dataA.toFloat() / 2048.0f
        imuData.ay = dataB.toFloat() / 2048.0f
        imuData.az = dataC.toFloat() / 2048.0f
    }

    private fun setAngularRate(dataA: Short, dataB: Short, dataC: Short) {
        angular[0] = dataA
        angular[1] = dataB
        angular[2] = dataC
        val gyroScale = 2000.0f / 32768.0f * (Math.PI.toFloat() / 180.0f)
        imuData.gx = dataA.toFloat() * gyroScale
        imuData.gy = dataB.toFloat() * gyroScale
        imuData.gz = dataC.toFloat() * gyroScale
    }

    override fun onDataRead(can0len: Long, can0data: LongArray) {
        if (can0len < 8 || can0data.size < 8) return
        val dataA = ((can0data[2].toInt() and 0xFF) or ((can0data[3].toInt() and 0xFF) shl 8)).toShort()
        val dataB = ((can0data[4].toInt() and 0xFF) or ((can0data[5].toInt() and 0xFF) shl 8)).toShort()
        val dataC = ((can0data[6].toInt() and 0xFF) or ((can0data[7].toInt() and 0xFF) shl 8)).toShort()

        when (can0data[1]) {
            CanConstants.GIROSCOPE_WIT_TIME.toLong() -> {}
            CanConstants.GIROSCOPE_WIT_ACCEL.toLong() -> setAcceleration(dataA, dataB, dataC)
            CanConstants.GIROSCOPE_WIT_ANG_VEL.toLong() -> {
                setAngularRate(dataA, dataB, dataC)
                complete()
            }
            CanConstants.GIROSCOPE_WIT_ANGLE.toLong() -> setAngle(dataA, dataB, dataC)
            CanConstants.GIROSCOPE_WIT_MAG_FIELD.toLong() -> {}
            CanConstants.GIROSCOPE_WIT_READ.toLong() -> {
                Log.d(TAG, "WIT READ: ${can0data.joinToString("-")}")
            }
        }

        synchronized(lock) {
            if (!isConfigured) {
                isConfigured = true
                Thread({
                    initSensor()
                    Log.d(TAG, "Giro configured")
                }, "GiroInitThread").apply { isDaemon = true }.start()
            }
        }
    }

    override fun rotateZ(data: IMUData, position: Int): IMUData {
        return when (position) {
            1 -> rotateZ(data, 90.0f)
            2 -> rotateZ(data, 180.0f)
            3 -> rotateZ(data, 270.0f)
            else -> rotateZ(data, 0.0f)
        }
    }

    private fun rotateZ(data: IMUData, degrees: Float): IMUData {
        val rad = Math.toRadians(degrees.toDouble())
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        val gxr = c * data.gx - s * data.gy
        val gyr = s * data.gx + c * data.gy
        val axr = c * data.ax - s * data.ay
        val ayr = s * data.ax + c * data.ay
        return IMUData(gxr, gyr, data.gz, axr, ayr, data.az)
    }

    override fun calcRollPitchYawDegrees(imuData: IMUData): Triple<Double, Double, Double> {
        val pitchCRad = atan2(-imuData.ay.toDouble(), sqrt((imuData.ax * imuData.ax + imuData.az * imuData.az).toDouble()))
        val pitchC = Math.toDegrees(pitchCRad)
        val rollCRad = atan2(-imuData.ax.toDouble(), sqrt((imuData.ay * imuData.ay + imuData.az * imuData.az).toDouble()))
        val rollC = Math.toDegrees(rollCRad)
        return Triple(rollC, pitchC, 0.0)
    }

    private fun unlock() {
        CanController.send(CanConstants.GIROSCOPE_WIT, ubyteArrayOf(0xFFu, 0xAAu, 0x69u, 0x88u, 0xB5u))
    }

    private fun save() {
        writeRegister(0x00, 0x0000)
    }

    private fun writeRegister(addr: Int, value: Int) {
        val bytes = ubyteArrayOf(
            0xFFu, 0xAAu,
            (addr and 0xFF).toUByte(),
            (value and 0xFF).toUByte(),
            (value shr 8).toUByte()
        )
        CanController.send(CanConstants.GIROSCOPE_WIT, bytes)
    }

    private fun writeRegister(addr: Int, value1: Int, value2: Int) {
        val bytes = ubyteArrayOf(
            0xFFu, 0xAAu,
            (addr and 0xFF).toUByte(),
            (value1 and 0xFF).toUByte(),
            (value1 shr 8).toUByte(),
            (value2 and 0xFF).toUByte(),
            (value2 shr 8).toUByte()
        )
        CanController.send(CanConstants.GIROSCOPE_WIT, bytes)
    }

    private fun initSensor() {
        unlock()
        writeRegister(0x03, 0x05) // Output rate 5Hz
        save()

        unlock()
        writeRegister(0x24, 0x01) // 6-Axis
        save()

        unlock()
        writeRegister(0x01, 0x00) // Exit calibration
        save()

        unlock()
        writeRegister(0x23, if (witPositionHorizontal) 0x00 else 0x01)
        save()

        val cal = Calendar.getInstance()
        unlock()
        writeRegister(0x30, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH))
        writeRegister(0x31, cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.HOUR_OF_DAY))
        writeRegister(0x32, cal.get(Calendar.MINUTE), cal.get(Calendar.SECOND))
        save()

        unlock()
        for (reg in 0x05..0x0D) {
            writeRegister(reg, 0)
        }
        writeRegister(0x25, 30) // Filtk
        save()
    }

    override fun destroy() {
        synchronized(lock) {
            isConfigured = false
        }
        onImuDataCallback = null
        tiltKalmanFilter.reset()
        _imuState.value = ImuState()
    }
}
