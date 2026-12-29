package com.agrocontrol.plantadora.domain.engine

import com.agrocontrol.plantadora.domain.model.PointD
import com.agrocontrol.plantadora.domain.model.Vector3D
import com.agrocontrol.plantadora.secureapi.VehicleTransformApi
import kotlin.math.cos
import kotlin.math.sin

/**
 * Transforma un desplazamiento 3D en coordenadas del vehículo (X=derecha, Y=delante, Z=arriba)
 * a coordenadas UTM del mundo aplicando Yaw (heading), Pitch y Roll.
 */
class VehicleTransform(
    gps: PointD,
    headingRad: Double,
    rollRad: Double = 0.0,
    pitchRad: Double = 0.0
) : VehicleTransformApi {

    private val originGps = gps

    private val r00: Double
    private val r01: Double
    private val r02: Double

    private val r10: Double
    private val r11: Double
    private val r12: Double

    private val r20: Double
    private val r21: Double
    private val r22: Double

    init {
        val ch = cos(headingRad)
        val sh = sin(headingRad)

        val cr = cos(rollRad)
        val sr = sin(rollRad)

        val cp = cos(pitchRad)
        val sp = sin(pitchRad)

        r00 = ch * cr - sh * sp * sr
        r01 = sh * cp
        r02 = ch * sr + sh * sp * cr

        r10 = -sh * cr - ch * sp * sr
        r11 = ch * cp
        r12 = -sh * sr + ch * sp * cr

        r20 = -cp * sr
        r21 = -sp
        r22 = cp * cr
    }

    private fun rotate(v: Vector3D): Vector3D {
        val x = r00 * v.x + r01 * v.y + r02 * v.z
        val y = r10 * v.x + r11 * v.y + r12 * v.z
        val z = r20 * v.x + r21 * v.y + r22 * v.z
        return Vector3D(x, y, z)
    }

    override fun point(reference: PointD, offset: Vector3D): PointD {
        return reference + rotate(offset)
    }

    override fun gpsPoint(offset: Vector3D): PointD {
        return originGps + rotate(offset)
    }
}
