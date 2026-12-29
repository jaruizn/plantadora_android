package com.agrocontrol.plantadora.domain.engine

import com.agrocontrol.plantadora.secureapi.AngleBufferApi
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Buffer circular para media angular ponderada de rumbo [0, 360).
 */
class AngleBuffer(private var maxSize: Int = 20) : AngleBufferApi {
    private val buf = ArrayDeque<Double>()

    @Synchronized
    fun setMaxSize(newSize: Int) {
        maxSize = newSize.coerceIn(1, 100)
        while (buf.size > maxSize) {
            buf.removeFirst()
        }
    }

    @Synchronized
    override fun add(angleDeg: Double) {
        if (buf.size == maxSize) {
            buf.removeFirst()
        }
        buf.addLast(normalize360(angleDeg))
    }

    @Synchronized
    override fun clear() {
        buf.clear()
    }

    @Synchronized
    fun toList(): List<Double> = buf.toList()

    val size: Int
        @Synchronized get() = buf.size

    private fun normalize360(a: Double): Double {
        var x = a % 360.0
        if (x < 0) x += 360.0
        return x
    }

    @Synchronized
    override fun weightedMeanAngle(): Double {
        if (buf.isEmpty()) return 0.0

        var sumX = 0.0
        var sumY = 0.0

        for ((i, angle) in buf.withIndex()) {
            val weight = (i + 1).toDouble()
            val rad = Math.toRadians(angle)
            sumX += cos(rad) * weight
            sumY += sin(rad) * weight
        }

        val r = hypot(sumX, sumY)
        if (r < 1e-12) return 0.0

        var deg = Math.toDegrees(atan2(sumY, sumX))
        if (deg < 0) deg += 360.0
        return deg
    }
}
