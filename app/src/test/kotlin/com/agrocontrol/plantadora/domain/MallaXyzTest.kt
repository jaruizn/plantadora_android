package com.agrocontrol.plantadora.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MallaXyzTest {

    @Test
    fun `parsearLineas supports spaces tabs dot and comma decimals and preserves Z`() {
        val lineas = listOf(
            "",
            "   ",
            "415000.25 4612345.50 650.75",
            "415001,25\t4612346,50\t\t651,20",
            "  415002.0   \t 4612347.0   652.0  ",
            "linea_invalida",
            "415003.0 4612348.0"
        )

        val puntos = MallaXyz.parsearLineas(lineas.asSequence(), husoDefecto = 30)

        assertEquals(3, puntos.size)
        assertEquals(415000.25, puntos[0].x, 1e-6)
        assertEquals(4612345.50, puntos[0].y, 1e-6)
        assertEquals(650.75, puntos[0].z, 1e-6)
        assertEquals(30, puntos[0].huso)

        assertEquals(415001.25, puntos[1].x, 1e-6)
        assertEquals(4612346.50, puntos[1].y, 1e-6)
        assertEquals(651.20, puntos[1].z, 1e-6)

        assertEquals(415002.0, puntos[2].x, 1e-6)
        assertEquals(4612347.0, puntos[2].y, 1e-6)
        assertEquals(652.0, puntos[2].z, 1e-6)
    }

    @Test
    fun `formatear and parsearLineas round-trip preserves coordinates and Z`() {
        val originales = MallaXyz.parsearLineas(
            sequenceOf("415123.456789 4612987.654321 712.345"),
            husoDefecto = 30
        )
        val texto = MallaXyz.formatear(originales)
        val leidos = MallaXyz.parsearLineas(texto.lineSequence(), husoDefecto = 30)

        assertEquals(1, leidos.size)
        assertEquals(originales[0].x, leidos[0].x, 1e-9)
        assertEquals(originales[0].y, leidos[0].y, 1e-9)
        assertEquals(originales[0].z, leidos[0].z, 1e-9)
    }

    @Test
    fun `IndiceEspacialXyz filters window and falls back to nearest when outside`() {
        val puntos = MallaXyz.parsearLineas(
            sequenceOf(
                "400000.0 4400000.0 600.0",
                "400002.0 4400002.0 601.0",
                "400050.0 4400050.0 602.0"
            ),
            husoDefecto = 30
        )
        val indice = IndiceEspacialXyz(puntos, cellSize = 10.0)

        val cerca = indice.consultarVentana(400001.0, 4400001.0, radio = 5.0)
        assertEquals(2, cerca.size)
        assertTrue(cerca.none { it.x == 400050.0 })

        val lejos = indice.consultarVentana(400030.0, 4400030.0, radio = 5.0)
        assertEquals(1, lejos.size)
        assertEquals(400050.0, lejos[0].x, 1e-6)
    }
}
