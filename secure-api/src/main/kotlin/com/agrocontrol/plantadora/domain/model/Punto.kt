package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Punto 2D en coordenadas métricas (proyección UTM).
 * Portado 1:1 desde Punto.cs manteniendo precisión Double (64 bits).
 *
 * IMPORTANTE: No usar android.graphics.Matrix (float 32 bits) para transformar
 * estos valores. Las coordenadas UTM tienen magnitud ~400.000 m (Este) y
 * ~4.400.000 m (Norte); con float se perderían varios centímetros de precisión.
 */
@Serializable
data class Punto(
    var x: Double = 0.0,
    var y: Double = 0.0,
    var huso: Int = 0,
    var z: Double = 0.0
) {
    constructor(p: Punto) : this(p.x, p.y, p.huso, p.z)

    fun distancia(p: Punto): Double =
        sqrt((p.x - x).pow(2) + (p.y - y).pow(2))

    fun set(p: Punto) {
        x = p.x
        y = p.y
        huso = p.huso
        z = p.z
    }

    override fun toString(): String = "X=$x Y=$y Z=$z Huso=$huso"
}
