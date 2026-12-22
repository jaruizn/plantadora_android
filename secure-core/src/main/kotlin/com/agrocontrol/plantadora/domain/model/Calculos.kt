package com.agrocontrol.plantadora.domain.model

import com.agrocontrol.plantadora.secureapi.CalculosApi
import kotlin.math.*

/**
 * Generación de la malla de puntos de plantación y búsqueda espacial.
 * Portado desde Calculos.cs.
 *
 * Reemplaza NetTopologySuite.KdTree con una implementación propia de KdTree 2D
 * en Kotlin puro (sin dependencias externas), apta para el dominio de esta app:
 * mallas de típicamente 50-500 puntos en el área visible del panel.
 *
 * Para búsquedas de vecino más cercano en mallas grandes (>10.000 puntos),
 * considerar migrar a JTS (Java Topology Suite) disponible en Maven Central.
 */
object Calculos : CalculosApi {

    /**
     * Genera la lista de puntos de plantación visibles en el área definida.
     *
     * @param p        Posición actual del tractor (en coordenadas locales del patrón)
     * @param xmin     Límite mínimo X del área visible (coordenadas locales del patrón)
     * @param ymin     Límite mínimo Y del área visible
     * @param angulo   Ángulo de falsa escuadra en grados (FalsaEscuadra del patrón)
     * @param campo    Configuración del campo (ancho de pasadas, distancia entre plantas, tresbolillo)
     * @return         Lista de Punto en coordenadas locales del patrón
     */
    override fun calcularMalla(
        p: Punto,
        xmin: Double,
        ymin: Double,
        angulo: Double,
        campo: Campo
    ): List<Punto> {
        val lista = mutableListOf<Punto>()
        val angulorad = (270.0 - angulo) * (PI / 180.0)

        // Alinear xmin/ymin con la cuadrícula de plantación
        var xminAdj = xmin - xmin.rem(campo.anchoPasadas)
        var yminAdj = ymin - ymin.rem(campo.distanciaPlantas)

        if (xminAdj.rem(campo.anchoPasadas) < 0.30)
            xminAdj -= campo.anchoPasadas

        // Para tresbolillo, asegurar que empezamos en una pasada par
        val xr0 = abs((xminAdj / campo.anchoPasadas).rem(2.0))
        if (campo.tresbolillo && xr0 > 0.001 && xr0 < 1.990)
            xminAdj -= campo.anchoPasadas

        val xmax = xminAdj + (p.x - xminAdj) * 2 + campo.anchoPasadas * 2
        val ymax = yminAdj + (p.y - yminAdj) * 2 + campo.distanciaPlantas * 2

        var x = xminAdj
        while (x < xmax) {
            val gapC = (x * tan(angulorad)).rem(campo.distanciaPlantas)
            val xr = abs((x / campo.anchoPasadas).rem(2.0))
            val gapTresbolillo = if (campo.tresbolillo && xr > 0.001 && xr < 1.990)
                campo.distanciaPlantas / 2.0
            else 0.0

            var y = yminAdj
            while (y < ymax) {
                lista.add(Punto(x, y + gapTresbolillo + gapC))
                y += campo.distanciaPlantas
            }
            x += campo.anchoPasadas
        }

        return lista
    }

    /**
     * Encuentra el punto más cercano a (qx, qy) en la lista dada.
     * Búsqueda lineal O(n): suficiente para las listas cortas que genera calcularMalla.
     * Para listas muy grandes (>5000 puntos), valorar KdTree2D de abajo.
     */
    override fun buscarCercano(qx: Double, qy: Double, puntos: List<Punto>): Punto? {
        if (puntos.isEmpty()) return null
        return puntos.minByOrNull { p ->
            val dx = p.x - qx
            val dy = p.y - qy
            dx * dx + dy * dy
        }
    }
}

// ── KdTree 2D (implementación propia, sin dependencias externas) ──────────────

/**
 * Árbol Kd 2D para búsqueda eficiente de vecino más cercano.
 * Sustituto de NetTopologySuite.KdTree<string> del original.
 * Complejidad de búsqueda: O(log n) promedio.
 */
class KdTree2D {

    private data class Node(
        val punto: Punto,
        var left: Node? = null,
        var right: Node? = null
    )

    private var root: Node? = null

    fun clear() { root = null }

    fun insert(p: Punto) {
        root = insert(root, p, 0)
    }

    private fun insert(node: Node?, p: Punto, depth: Int): Node {
        if (node == null) return Node(Punto(p))
        val axis = depth % 2
        return if (axis == 0) {
            if (p.x < node.punto.x) node.copy(left = insert(node.left, p, depth + 1))
            else node.copy(right = insert(node.right, p, depth + 1))
        } else {
            if (p.y < node.punto.y) node.copy(left = insert(node.left, p, depth + 1))
            else node.copy(right = insert(node.right, p, depth + 1))
        }
    }

    fun insertAll(puntos: List<Punto>) = puntos.forEach { insert(it) }

    fun nearestNeighbor(qx: Double, qy: Double): Punto? {
        val result = nearestNeighbor(root, qx, qy, 0, null, Double.MAX_VALUE)
        return result?.punto
    }

    private fun nearestNeighbor(
        node: Node?,
        qx: Double,
        qy: Double,
        depth: Int,
        best: Node?,
        bestDist: Double
    ): Node? {
        if (node == null) return best

        var currentBest = best
        var currentDist = bestDist

        val dx = node.punto.x - qx
        val dy = node.punto.y - qy
        val dist = dx * dx + dy * dy

        if (dist < currentDist) {
            currentDist = dist
            currentBest = node
        }

        val axis = depth % 2
        val diff = if (axis == 0) qx - node.punto.x else qy - node.punto.y

        val (first, second) = if (diff < 0) Pair(node.left, node.right)
        else Pair(node.right, node.left)

        currentBest = nearestNeighbor(first, qx, qy, depth + 1, currentBest, currentDist)
        currentDist = currentBest?.let {
            val d1 = it.punto.x - qx; val d2 = it.punto.y - qy; d1*d1 + d2*d2
        } ?: currentDist

        if (diff * diff < currentDist) {
            currentBest = nearestNeighbor(second, qx, qy, depth + 1, currentBest, currentDist)
        }

        return currentBest
    }
}
