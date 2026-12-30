package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.math.PI
import kotlin.math.atan2

/**
 * Patrón de trabajo activo: línea base A-B, falsa escuadra (Punto C) y contador de plantas.
 *
 * Unifica Trabajo.cs (clase Patron) y PatronPlantado.cs (clase redundante) en una sola clase.
 * Portado 1:1 manteniendo la lógica trigonométrica exacta del original.
 *
 * Flujo de uso:
 *  1. El usuario captura [puntoA] → estado pasa a [EstadoPatron.CON_PUNTO_A].
 *  2. El usuario captura [puntoB] → estado pasa a [EstadoPatron.CON_PUNTO_B] y se
 *     ejecuta [calcularPatron] automáticamente.
 *  3. Opcionalmente el usuario captura Punto C → se llama a [calcularRotacionC].
 *  4. [transformarPunto] proyecta cualquier punto UTM al espacio local del patrón.
 */
@Serializable
data class Patron(
    var nombre: String = "",
    var puntoA: Punto? = null,
    var puntoB: Punto? = null,
    var falsaEscuadra: Double = 90.0,
    var rotacion: Double = 0.0,
    var estado: EstadoPatron = EstadoPatron.INICIAL,
    var plantas: Int = 0,
    var ficheroMallaXyz: String? = null
) {
    enum class EstadoPatron { INICIAL, CON_PUNTO_A, CON_PUNTO_B }

    /** Matriz de transformación afín: traslación −A + rotación. No serializable. */
    @Transient
    private var matrix: Matrix2D = Matrix2D()

    // ── Acceso controlado a puntoA ────────────────────────────────────────────

    fun fijarPuntoA(p: Punto) {
        puntoA = Punto(p)
        estado = EstadoPatron.CON_PUNTO_A
    }

    fun fijarPuntoB(p: Punto) {
        puntoB = Punto(p)
        estado = EstadoPatron.CON_PUNTO_B
        calcularPatron()
    }

    // ── Cálculos trigonométricos ──────────────────────────────────────────────

    fun calcularRotacion() {
        val a = puntoA ?: return
        val b = puntoB ?: return
        val radians = atan2(b.x - a.x, b.y - a.y)
        rotacion = radians * 180.0 / PI
        if (rotacion < 0) rotacion += 360.0
    }

    /**
     * Calcula la falsa escuadra a partir del Punto C.
     * La falsa escuadra es el ángulo de la siembra transversal respecto a la línea AB.
     * Rango válido: 45°-135° ó 225°-315°.
     */
    fun calcularRotacionC(puntoC: Punto) {
        val a = puntoA ?: return
        val radians = atan2(puntoC.x - a.x, puntoC.y - a.y)
        falsaEscuadra = (radians * 180.0 / PI) - 45.0
        if (falsaEscuadra < 0) falsaEscuadra += 360.0
        // Forzar a rango válido
        if (!esFalsaEscuadraValida(falsaEscuadra)) falsaEscuadra = 90.0
    }

    fun calcularPatron() {
        calcularRotacion()
        matrix = Matrix2D()
        puntoA?.let { a ->
            matrix.translate(-a.x, -a.y)
            matrix.rotate(rotacion)
        }
    }

    /** Proyecta un punto UTM absoluto al espacio local del patrón (in-place). */
    fun transformarPunto(p: Punto) {
        if (estado == EstadoPatron.CON_PUNTO_B) {
            matrix.transform(p)
        }
    }

    /** Reconstruye la matriz de transformación tras deserializar */
    fun restaurarMatriz() {
        if (estado == EstadoPatron.CON_PUNTO_B) {
            calcularPatron()
        }
    }

    companion object {
        /** Valida que el ángulo de falsa escuadra esté en un cuadrante operativo */
        fun esFalsaEscuadraValida(angulo: Double): Boolean =
            angulo in 45.0..135.0 || angulo in 225.0..315.0
    }
}
