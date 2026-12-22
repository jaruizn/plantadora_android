package com.agrocontrol.plantadora.domain.model

import kotlin.math.*

/**
 * Matriz afín 3×3 en coordenadas homogéneas 2D.
 * Portado 1:1 desde Matrix2D.cs manteniendo precisión Double (64 bits).
 *
 * ADVERTENCIA CRÍTICA PARA ANDROID:
 * android.graphics.Matrix opera en float (32 bits). Las coordenadas UTM tienen
 * magnitudes de ~400.000 m (Este) y ~4.400.000 m (Norte). Si se usara float,
 * se perdería precisión de varios centímetros en campo.
 * Esta clase DEBE usarse para todos los cálculos de posicionamiento.
 * Solo convertir a Float en el último paso antes de dibujar en Canvas.
 *
 * Representación interna:
 * [xx  xy  xo]
 * [yx  yy  yo]
 * [ 0   0   1]
 */
class Matrix2D() {

    private var xx = 1.0; private var xy = 0.0; private var xo = 0.0
    private var yx = 0.0; private var yy = 1.0; private var yo = 0.0

    constructor(fxx: Double, fxy: Double, fxo: Double,
                fyx: Double, fyy: Double, fyo: Double) : this() {
        xx = fxx; xy = fxy; xo = fxo
        yx = fyx; yy = fyy; yo = fyo
    }

    constructor(m: Matrix2D) : this() {
        xx = m.xx; xy = m.xy; xo = m.xo
        yx = m.yx; yy = m.yy; yo = m.yo
    }

    fun reset() {
        xx = 1.0; xy = 0.0; xo = 0.0
        yx = 0.0; yy = 1.0; yo = 0.0
    }

    fun scale(f: Double) {
        xx *= f; xy *= f; xo *= f
        yx *= f; yy *= f; yo *= f
    }

    fun scale(xf: Double, yf: Double) {
        xx *= xf; xy *= xf; xo *= xf
        yx *= yf; yy *= yf; yo *= yf
    }

    fun translate(xt: Double, yt: Double) {
        xo += xt
        yo += yt
    }

    fun translate(point: Punto) {
        xo += point.x
        yo += point.y
    }

    fun rotate(theta: Double) {
        val thetaRad = theta * (PI / 180.0)
        val ct = cos(thetaRad)
        val st = sin(thetaRad)

        val nxx = xx * ct - yx * st
        val nxy = xy * ct - yy * st
        val nxo = xo * ct - yo * st
        val nyx = xx * st + yx * ct
        val nyy = xy * st + yy * ct
        val nyo = xo * st + yo * ct

        xx = nxx; xy = nxy; xo = nxo
        yx = nyx; yy = nyy; yo = nyo
    }

    fun mult(l: Matrix2D) {
        val nxx = xx * l.xx + yx * l.xy
        val nxy = xy * l.xx + yy * l.xy
        val nxo = xo * l.xx + yo * l.xy + l.xo
        val nyx = xx * l.yx + yx * l.yy
        val nyy = xy * l.yx + yy * l.yy
        val nyo = xo * l.yx + yo * l.yy + l.yo

        xx = nxx; xy = nxy; xo = nxo
        yx = nyx; yy = nyy; yo = nyo
    }

    /** Transforma un array plano de doubles [x0, y0, x1, y1, ...] in-place */
    fun transform(v: DoubleArray, tv: DoubleArray, nvert: Int) {
        val lxx = xx; val lxy = xy; val lxo = xo
        val lyx = yx; val lyy = yy; val lyo = yo
        var i = 0
        while (i < nvert * 2) {
            val x = v[i]
            val y = v[i + 1]
            tv[i]     = x * lxx + y * lxy + lxo
            tv[i + 1] = x * lyx + y * lyy + lyo
            i += 2
        }
    }

    /** Transforma un punto in-place */
    fun transform(point: Punto) {
        val xt = point.x * xx + point.y * xy + xo
        val yt = point.x * yx + point.y * yy + yo
        point.x = xt
        point.y = yt
    }

    /** Transforma una lista de puntos in-place */
    fun transform(points: List<Punto>) {
        points.forEach { transform(it) }
    }

    fun rotateFromVector(x: Double, y: Double) {
        rotate(atan2(y, x) * (180.0 / PI))
    }

    fun flipX() = scale(-1.0, 1.0)
    fun flipY() = scale(1.0, -1.0)

    fun xScale(): Double = sqrt(xx * xx + xy * xy)
    fun yScale(): Double = sqrt(yx * yx + yy * yy)

    fun det(): Double = xx * yy - xy * yx

    private fun isIdentityOrTranslation(): Boolean =
        xx == 1.0 && xy == 0.0 && yx == 0.0 && yy == 1.0

    fun inverse(): Matrix2D {
        val determinant = det()
        if (determinant == 0.0) return Matrix2D()

        val result = Matrix2D()
        if (isIdentityOrTranslation()) {
            result.xo = -xo
            result.yo = -yo
            return result
        }

        result.xx =  yy / determinant
        result.xy = -xy / determinant
        result.yx = -yx / determinant
        result.yy =  xx / determinant
        result.xo = (yx * yo - yy * xo) / determinant
        result.yo = (xy * xo - xx * yo) / determinant

        return result
    }

    override fun toString(): String =
        "[$xx,$xy,$xo;$yx,$yy,$yo]"
}
