package com.agrocontrol.plantadora.data.hardware

import com.agrocontrol.plantadora.domain.model.IMUCalibrationProfile
import com.agrocontrol.plantadora.domain.model.IMUData

/**
 * Calibración estática de IMU de 6 ejes (acelerómetro + giroscopio).
 */
class IMUCalibrator {
    var axOffset = 0f; private set
    var ayOffset = 0f; private set
    var azOffset = 0f; private set
    var gxBias = 0f; private set
    var gyBias = 0f; private set
    var gzBias = 0f; private set

    fun exportCalibration(): IMUCalibrationProfile {
        return IMUCalibrationProfile(
            axOffset = axOffset,
            ayOffset = ayOffset,
            azOffset = azOffset,
            gxBias = gxBias,
            gyBias = gyBias,
            gzBias = gzBias
        )
    }

    fun importCalibration(profile: IMUCalibrationProfile) {
        axOffset = profile.axOffset
        ayOffset = profile.ayOffset
        azOffset = profile.azOffset
        gxBias = profile.gxBias
        gyBias = profile.gyBias
        gzBias = profile.gzBias
    }

    fun calibrateStatic(samples: List<IMUData>) {
        if (samples.isEmpty()) return
        var sumAx = 0f
        var sumAy = 0f
        var sumAz = 0f
        var sumGx = 0f
        var sumGy = 0f
        var sumGz = 0f

        samples.forEach {
            sumAx += it.ax
            sumAy += it.ay
            sumAz += it.az
            sumGx += it.gx
            sumGy += it.gy
            sumGz += it.gz
        }

        axOffset = sumAx / samples.size
        ayOffset = sumAy / samples.size
        azOffset = sumAz / samples.size - 1f

        gxBias = sumGx / samples.size
        gyBias = sumGy / samples.size
        gzBias = sumGz / samples.size
    }

    fun correct(raw: IMUData): IMUData {
        return IMUData(
            gx = raw.gx - gxBias,
            gy = raw.gy - gyBias,
            gz = raw.gz - gzBias,
            ax = raw.ax - axOffset,
            ay = raw.ay - ayOffset,
            az = raw.az - azOffset
        )
    }
}
