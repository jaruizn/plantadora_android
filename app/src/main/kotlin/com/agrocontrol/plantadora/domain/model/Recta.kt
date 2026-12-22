package com.agrocontrol.plantadora.domain.model

import kotlin.math.*

/**
 * Recta en el plano 2D representada por un punto de paso [p] y un vector director (dx, dy).
 * Portado 1:1 desde Recta.cs. Lógica 100% pura, sin dependencias Android.
 *
 * Nota sobre Angulo(): usa atan2(dx, dy) — azimut de navegación (desde el Norte hacia el Este),
 * no el ángulo cartesiano estándar atan2(dy, dx).
 */
class Recta {
    private var p: Punto
    private var dx: Double
    private var dy: Double
    private var normalizedSlope = false
    private var normalizedP = false

    constructor(p1: Punto, p2: Punto) {
        dx = p2.x - p1.x
        dy = p2.y - p1.y
        p = Punto(p1)
    }

    constructor(dx: Double, dy: Double, p: Punto) {
        this.dx = dx
        this.dy = dy
        this.p = Punto(p)
    }

    private fun normalizeSlope() {
        if (normalizedSlope) return
        val mag = sqrt(dx * dx + dy * dy)
        dx /= mag
        dy /= mag
        normalizedSlope = true
    }

    private fun normalizeP() {
        if (normalizedP) return
        normalizeSlope()
        val dotprod = -dy * p.x + dx * p.y
        p = Punto(-dy * dotprod, dx * dotprod)
        normalizedP = true
    }

    fun distanciaPunto(pin: Punto): Double {
        val pClosest = puntoDeRectaMasCercano(pin)
        return pClosest.distancia(pin)
    }

    fun perpendicularPunto(pin: Punto): Recta =
        Recta(-dy, dx, pin)

    fun interseccionRectaPerpendicular(l: Recta): Punto? {
        val m00 = this.dx
        val m01 = -l.dx
        val m10 = this.dy
        val m11 = -l.dy

        val det = m00 * m11 - m01 * m10

        if (abs(det) < 1e-10) return null

        val i00 = m11 / det
        val i01 = -m01 / det

        val b00 = l.p.x - p.x
        val b10 = l.p.y - p.y

        val x00 = i00 * b00 + i01 * b10

        return Punto(dx * x00 + p.x, dy * x00 + p.y)
    }

    fun paralelaPorPunto(pin: Punto): Recta =
        Recta(dx, dy, pin)

    fun puntoDeRectaMasCercano(pin: Punto): Punto {
        normalizeSlope()
        normalizeP()
        val dotprod = pin.x * dx + pin.y * dy
        return Punto(p.x + dx * dotprod, p.y + dy * dotprod)
    }

    fun paralelaADistancia(d: Double): Recta {
        val d2 = d / sqrt(dx.pow(2) + dy.pow(2))
        return Recta(dx, dy, Punto(p.x + dy * d2, p.y - dx * d2))
    }

    fun pendiente(): Double = dy / dx

    /** Azimut de navegación (desde el Norte) en grados */
    fun angulo(): Double = atan2(dx, dy) * 180.0 / PI

    /** Ángulo relativo entre esta recta y r2, en grados */
    fun angulo(r2: Recta): Double {
        val a1 = atan2(dx, dy) * 180.0 / PI
        val a2 = atan2(r2.dx, r2.dy) * 180.0 / PI
        return a2 - a1
    }
}
