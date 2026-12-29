package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable

/**
 * Constantes de direcciones CAN para el bus CAN de Agrocontrol.
 */
object CanConstants {
    // Giróscopo / Inclinómetro WIT por CANbus
    const val GIROSCOPE_WIT = 0x50
    const val GIROSCOPE_WIT_TIME = 0x50
    const val GIROSCOPE_WIT_ACCEL = 0x51
    const val GIROSCOPE_WIT_ANG_VEL = 0x52
    const val GIROSCOPE_WIT_ANGLE = 0x53
    const val GIROSCOPE_WIT_MAG_FIELD = 0x54
    const val GIROSCOPE_WIT_READ = 0x5F
}

/**
 * Lectura cruda de IMU de 6 ejes (giroscopio en rad/s + acelerómetro en g).
 */
data class IMUData(
    var gx: Float = 0.0f,
    var gy: Float = 0.0f,
    var gz: Float = 0.0f,
    var ax: Float = 0.0f,
    var ay: Float = 0.0f,
    var az: Float = 0.0f
)

enum class IMUCalibStatus {
    UNCALIB,
    PHASE1,
    PHASE2,
    PHASE3,
    CALIBRATED
}

@Serializable
data class IMUCalibrationProfile(
    val axOffset: Float = 0f,
    val ayOffset: Float = 0f,
    val azOffset: Float = 0f,
    val gxBias: Float = 0f,
    val gyBias: Float = 0f,
    val gzBias: Float = 0f
)

enum class IMUResponsivenessPreset(val percent: Int) {
    SMOOTH(20),
    BALANCED(50),
    FAST(80),
    ULTRA_FAST(100)
}

data class ImuState(
    val raw: IMUData = IMUData(),
    val calibrated: Boolean = false,
    val rollDeg: Double = 0.0,
    val pitchDeg: Double = 0.0,
    val yawDeg: Double = 0.0
)

/**
 * Punto 3D en coordenadas UTM/mundo (metros).
 */
data class PointD(
    var x: Double = 0.0,
    var y: Double = 0.0,
    var z: Double = 0.0
) {
    operator fun plus(v: Vector3D): PointD = PointD(x + v.x, y + v.y, z + v.z)

    fun distanceXY(other: PointD): Double = kotlin.math.hypot(x - other.x, y - other.y)
}

/**
 * Vector 3D en coordenadas del vehículo (X=derecha, Y=delante, Z=arriba) o mundo (metros).
 */
data class Vector3D(
    val x: Double = 0.0,
    val y: Double = 0.0,
    val z: Double = 0.0
)
