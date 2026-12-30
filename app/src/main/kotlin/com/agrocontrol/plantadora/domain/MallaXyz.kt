package com.agrocontrol.plantadora.domain

import com.agrocontrol.plantadora.domain.model.Punto
import kotlin.math.floor

/**
 * Utilidades para parseo, serialización e indexación espacial de mallas XYZ importadas.
 */
object MallaXyz {

    private val WHITESPACE_REGEX = Regex("[ \\t]+")

    /**
     * Parsea líneas XYZ (UTM, sin cabecera).
     * - Interpreta tabuladores como espacios.
     * - Acepta punto o coma como separador decimal.
     * - Conserva la cota Z en [Punto.z].
     * - Ignora líneas vacías o malformadas.
     */
    fun parsearLineas(lines: Sequence<String>, husoDefecto: Int = 0): List<Punto> {
        val resultado = ArrayList<Punto>()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val parts = line.split(WHITESPACE_REGEX)
            if (parts.size < 3) continue
            val x = parts[0].replace(',', '.').toDoubleOrNull() ?: continue
            val y = parts[1].replace(',', '.').toDoubleOrNull() ?: continue
            val z = parts[2].replace(',', '.').toDoubleOrNull() ?: continue
            if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
            resultado.add(Punto(x = x, y = y, huso = husoDefecto, z = z))
        }
        return resultado
    }

    /** Serializa una lista de puntos XYZ con precisión Double y separador decimal punto. */
    fun formatear(puntos: List<Punto>): String = buildString(puntos.size * 32) {
        for (p in puntos) {
            append(p.x)
            append(' ')
            append(p.y)
            append(' ')
            append(p.z)
            append('\n')
        }
    }
}

/**
 * Índice espacial en cuadrícula 2D para filtrar en O(1) los puntos visibles alrededor del tractor.
 */
class IndiceEspacialXyz(
    val puntos: List<Punto>,
    private val cellSize: Double = 10.0
) {
    private val celdas = HashMap<Long, MutableList<Punto>>()

    init {
        for (p in puntos) {
            val key = cellKey(cellCoord(p.x), cellCoord(p.y))
            celdas.getOrPut(key) { ArrayList() }.add(p)
        }
    }

    /**
     * Devuelve los puntos dentro del cuadrado [cx - radio, cx + radio] × [cy - radio, cy + radio].
     * Si la ventana queda vacía (tractor fuera de la nube), devuelve el punto más cercano para
     * mantener el guiado y la distancia al objetivo.
     */
    fun consultarVentana(cx: Double, cy: Double, radio: Double): List<Punto> {
        if (puntos.isEmpty()) return emptyList()
        val minX = cx - radio
        val maxX = cx + radio
        val minY = cy - radio
        val maxY = cy + radio

        val cellMinX = cellCoord(minX)
        val cellMaxX = cellCoord(maxX)
        val cellMinY = cellCoord(minY)
        val cellMaxY = cellCoord(maxY)

        val result = ArrayList<Punto>()
        for (ix in cellMinX..cellMaxX) {
            for (iy in cellMinY..cellMaxY) {
                val bucket = celdas[cellKey(ix, iy)] ?: continue
                for (p in bucket) {
                    if (p.x in minX..maxX && p.y in minY..maxY) {
                        result.add(p)
                    }
                }
            }
        }
        if (result.isNotEmpty()) return result
        return buscarMasCercano(cx, cy)?.let { listOf(it) } ?: emptyList()
    }

    fun buscarMasCercano(qx: Double, qy: Double): Punto? {
        if (puntos.isEmpty()) return null
        return puntos.minByOrNull { p ->
            val dx = p.x - qx
            val dy = p.y - qy
            dx * dx + dy * dy
        }
    }

    private fun cellCoord(v: Double): Int = floor(v / cellSize).toInt()

    private fun cellKey(ix: Int, iy: Int): Long =
        (ix.toLong() shl 32) xor (iy.toLong() and 0xFFFFFFFFL)
}
