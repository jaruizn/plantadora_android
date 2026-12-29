package com.agrocontrol.plantadora.data.hardware

import com.agrocontrol.plantadora.domain.model.IMUResponsivenessPreset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Filtro de Kalman de 2 ejes (Pitch y Roll) con rechazo dinámico de aceleración (G-Rejection)
 * y rechazo centrífugo para maquinaria agrícola.
 */
class TiltKalmanFilter(
    var qAngle: Double = 0.001,
    var qBias: Double = 0.0005,
    var rMeasure: Double = 0.03,
    var gTolerance: Double = 0.12,
    var gMaxTolerance: Double = 0.50
) {
    var responsivenessPercent: Int = 50
        private set

    fun setResponsiveness(percent: Int) {
        val p = percent.coerceIn(1, 100)
        responsivenessPercent = p
        val factor = 10.0.pow((p - 50.0) / 50.0)
        qAngle = 0.001 * factor
        rMeasure = 0.03 / factor
    }

    fun setPreset(preset: IMUResponsivenessPreset) {
        setResponsiveness(preset.percent)
    }

    private class Kalman1D(private val parent: TiltKalmanFilter) {
        var angleDeg: Double = 0.0
            private set
        var biasDegPerSec: Double = 0.0
            private set
        var rateDegPerSec: Double = 0.0
            private set

        private var p00 = 1.0
        private var p01 = 0.0
        private var p10 = 0.0
        private var p11 = 1.0

        private fun normalizeAngle(deg: Double): Double {
            var a = deg % 360.0
            if (a > 180.0) a -= 360.0
            if (a < -180.0) a += 360.0
            return a
        }

        fun reset(initialAngleDeg: Double = 0.0) {
            angleDeg = normalizeAngle(initialAngleDeg)
            biasDegPerSec = 0.0
            rateDegPerSec = 0.0
            p00 = 1.0
            p01 = 0.0
            p10 = 0.0
            p11 = 1.0
        }

        fun predict(gyroRateDegPerSec: Double, dt: Double) {
            rateDegPerSec = gyroRateDegPerSec - biasDegPerSec
            angleDeg = normalizeAngle(angleDeg + rateDegPerSec * dt)

            p00 += dt * (dt * p11 - p01 - p10 + parent.qAngle)
            p01 -= dt * p11
            p10 -= dt * p11
            p11 += parent.qBias * dt
        }

        fun update(measuredAngleDeg: Double, rScale: Double, isQuasiStatic: Boolean = true) {
            val r = parent.rMeasure * rScale
            val s = p00 + r
            val k0 = p00 / s
            val k1 = p10 / s

            val y = normalizeAngle(measuredAngleDeg - angleDeg)
            angleDeg = normalizeAngle(angleDeg + k0 * y)

            val absY = abs(y)
            if (isQuasiStatic && absY < 2.0) {
                val biasWeight = 1.0 / (1.0 + (absY / 1.0) * (absY / 1.0))
                biasDegPerSec = (biasDegPerSec + k1 * y * biasWeight).coerceIn(-2.0, 2.0)
            }

            val p00Temp = p00
            val p01Temp = p01

            p00 -= k0 * p00Temp
            p01 -= k0 * p01Temp
            p10 -= k1 * p00Temp
            p11 -= k1 * p01Temp
        }
    }

    private val pitchKalman = Kalman1D(this)
    private val rollKalman = Kalman1D(this)

    private var initialized = false
    private var lastTimeMs: Long = 0

    fun reset() {
        initialized = false
        lastTimeMs = 0
        pitchKalman.reset(0.0)
        rollKalman.reset(0.0)
    }

    fun update(
        gx: Float, gy: Float, gz: Float,
        ax: Float, ay: Float, az: Float,
        dt: Double = 0.0
    ) {
        val now = System.currentTimeMillis()
        val deltaSec = if (dt > 0.0) {
            dt
        } else {
            if (lastTimeMs == 0L) 0.02 else (now - lastTimeMs) / 1000.0
        }
        lastTimeMs = now

        val validDt = deltaSec.coerceIn(0.001, 0.5)

        val gxDegPerSec = Math.toDegrees(gx.toDouble())
        val gyDegPerSec = Math.toDegrees(gy.toDouble())
        val gzDegPerSec = Math.toDegrees(gz.toDouble())

        val pitchAccRad = atan2(-ay.toDouble(), sqrt((ax * ax + az * az).toDouble()))
        val pitchAccDeg = Math.toDegrees(pitchAccRad)

        val rollAccRad = atan2(-ax.toDouble(), sqrt((ay * ay + az * az).toDouble()))
        val rollAccDeg = Math.toDegrees(rollAccRad)

        if (!initialized) {
            pitchKalman.reset(pitchAccDeg)
            rollKalman.reset(rollAccDeg)
            initialized = true
            return
        }

        pitchKalman.predict(gxDegPerSec, validDt)
        rollKalman.predict(gyDegPerSec, validDt)

        val aNorm = sqrt((ax * ax + ay * ay + az * az).toDouble())
        val gDelta = abs(aNorm - 1.0)

        if (gDelta < gMaxTolerance) {
            val rScaleBase = if (gDelta <= gTolerance) {
                1.0
            } else {
                val excess = (gDelta - gTolerance) / gTolerance
                1.0 + excess * excess * 40.0
            }

            val absGz = abs(gzDegPerSec)
            val rScaleTurn = if (absGz > 10.0) {
                val turnExcess = (absGz - 10.0) / 10.0
                rScaleBase * (1.0 + turnExcess * turnExcess * 10.0)
            } else {
                rScaleBase
            }

            val isQuasiStatic = abs(gxDegPerSec) < 5.0 && abs(gyDegPerSec) < 5.0 && absGz < 5.0

            pitchKalman.update(pitchAccDeg, rScaleTurn, isQuasiStatic)
            rollKalman.update(rollAccDeg, rScaleTurn, isQuasiStatic)
        }
    }

    fun getPitch(): Double = Math.toRadians(pitchKalman.angleDeg)
    fun getRoll(): Double = Math.toRadians(rollKalman.angleDeg)
    fun getPitchDeg(): Double = pitchKalman.angleDeg
    fun getRollDeg(): Double = rollKalman.angleDeg
    fun getPitchBiasDegPerSec(): Double = pitchKalman.biasDegPerSec
    fun getRollBiasDegPerSec(): Double = rollKalman.biasDegPerSec
}
