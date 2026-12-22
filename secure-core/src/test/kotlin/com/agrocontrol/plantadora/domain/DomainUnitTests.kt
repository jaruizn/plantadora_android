package com.agrocontrol.plantadora.domain

import com.agrocontrol.plantadora.domain.model.*
import com.agrocontrol.plantadora.domain.model.Calculos
import com.agrocontrol.plantadora.data.nmea.NmeaParser
import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.*

/**
 * Tests unitarios del motor matemático.
 * Ejecutables en JVM local sin emulador Android (puro Kotlin).
 */
class DomainUnitTests {

    // ── Punto ─────────────────────────────────────────────────────────────────

    @Test
    fun `Punto distancia entre dos puntos`() {
        val a = Punto(0.0, 0.0)
        val b = Punto(3.0, 4.0)
        assertEquals(5.0, a.distancia(b), 1e-10)
    }

    @Test
    fun `Punto equals`() {
        val a = Punto(1.0, 2.0, 30)
        val b = Punto(1.0, 2.0, 30)
        assertEquals(a, b)
    }

    @Test
    fun `Punto set copia campos`() {
        val a = Punto(1.0, 2.0, 30)
        val b = Punto()
        b.set(a)
        assertEquals(a, b)
    }

    // ── Recta ─────────────────────────────────────────────────────────────────

    @Test
    fun `Recta distancia punto a recta horizontal`() {
        val p1 = Punto(0.0, 0.0)
        val p2 = Punto(10.0, 0.0)
        val r = Recta(p1, p2)
        val p = Punto(5.0, 3.0)
        assertEquals(3.0, r.distanciaPunto(p), 1e-9)
    }

    @Test
    fun `Recta interseccion perpendicular`() {
        val r1 = Recta(Punto(0.0, 0.0), Punto(10.0, 0.0))
        val r2 = Recta(Punto(5.0, -5.0), Punto(5.0, 5.0))
        val interseccion = r1.interseccionRectaPerpendicular(r2)
        assertNotNull(interseccion)
        assertEquals(5.0, interseccion!!.x, 1e-9)
        assertEquals(0.0, interseccion.y, 1e-9)
    }

    @Test
    fun `Recta paralelas no se intersectan`() {
        val r1 = Recta(Punto(0.0, 0.0), Punto(10.0, 0.0))
        val r2 = Recta(Punto(0.0, 5.0), Punto(10.0, 5.0))
        val interseccion = r1.interseccionRectaPerpendicular(r2)
        assertNull(interseccion)
    }

    // ── Matrix2D ──────────────────────────────────────────────────────────────

    @Test
    fun `Matrix2D identidad no transforma puntos`() {
        val m = Matrix2D()
        val p = Punto(3.0, 4.0)
        m.transform(p)
        assertEquals(3.0, p.x, 1e-10)
        assertEquals(4.0, p.y, 1e-10)
    }

    @Test
    fun `Matrix2D traslacion correcta`() {
        val m = Matrix2D()
        m.translate(10.0, 20.0)
        val p = Punto(1.0, 2.0)
        m.transform(p)
        assertEquals(11.0, p.x, 1e-10)
        assertEquals(22.0, p.y, 1e-10)
    }

    @Test
    fun `Matrix2D rotacion 90 grados`() {
        val m = Matrix2D()
        m.rotate(90.0)
        val p = Punto(1.0, 0.0)
        m.transform(p)
        // (1,0) rotado 90° → (0,1)
        assertEquals(0.0, p.x, 1e-9)
        assertEquals(1.0, p.y, 1e-9)
    }

    @Test
    fun `Matrix2D inversa de traslacion`() {
        val m = Matrix2D()
        m.translate(5.0, 10.0)
        val inv = m.inverse()
        val p = Punto(5.0, 10.0)
        inv.transform(p)
        assertEquals(0.0, p.x, 1e-10)
        assertEquals(0.0, p.y, 1e-10)
    }

    @Test
    fun `Matrix2D escala uniforme`() {
        val m = Matrix2D()
        m.scale(2.0)
        val p = Punto(3.0, 4.0)
        m.transform(p)
        assertEquals(6.0, p.x, 1e-10)
        assertEquals(8.0, p.y, 1e-10)
    }

    @Test
    fun `Matrix2D flipX invierte X`() {
        val m = Matrix2D()
        m.flipX()
        val p = Punto(5.0, 3.0)
        m.transform(p)
        assertEquals(-5.0, p.x, 1e-10)
        assertEquals(3.0, p.y, 1e-10)
    }

    // ── Patron ────────────────────────────────────────────────────────────────

    @Test
    fun `Patron rotacion AB horizontal`() {
        val patron = Patron()
        patron.fijarPuntoA(Punto(0.0, 0.0))
        patron.fijarPuntoB(Punto(10.0, 0.0))  // línea hacia el Este
        // atan2(10, 0) = 90° → Rumbo 90° (Este)
        assertEquals(90.0, patron.rotacion, 1e-9)
    }

    @Test
    fun `Patron estado cambia al capturar puntos`() {
        val patron = Patron()
        assertEquals(Patron.EstadoPatron.INICIAL, patron.estado)
        patron.fijarPuntoA(Punto(0.0, 0.0))
        assertEquals(Patron.EstadoPatron.CON_PUNTO_A, patron.estado)
        patron.fijarPuntoB(Punto(0.0, 100.0))
        assertEquals(Patron.EstadoPatron.CON_PUNTO_B, patron.estado)
    }

    @Test
    fun `Patron falsa escuadra valida`() {
        assertTrue(Patron.esFalsaEscuadraValida(90.0))
        assertTrue(Patron.esFalsaEscuadraValida(45.0))
        assertTrue(Patron.esFalsaEscuadraValida(135.0))
        assertFalse(Patron.esFalsaEscuadraValida(10.0))
        assertFalse(Patron.esFalsaEscuadraValida(180.0))
    }

    // ── Calculos: Malla ───────────────────────────────────────────────────────

    @Test
    fun `Calculos malla rectangular sin tresbolillo`() {
        val campo = Campo(
            anchoPasadas = 1.0,
            distanciaPlantas = 1.0,
            tresbolillo = false
        )
        val p = Punto(0.0, 0.0)
        val malla = Calculos.calcularMalla(p, -2.0, -2.0, 90.0, campo)
        assertTrue(malla.isNotEmpty())
        // En marco real, todos los puntos Y deben ser múltiplos de distanciaPlantas
        malla.forEach { punto ->
            val resto = punto.y.rem(campo.distanciaPlantas)
            assertTrue("Punto Y=${punto.y} no es múltiplo de distanciaPlantas",
                abs(resto) < 1e-9 || abs(abs(resto) - campo.distanciaPlantas) < 1e-9)
        }
    }

    @Test
    fun `Calculos buscar cercano encuentra el mas proximo`() {
        val puntos = listOf(
            Punto(0.0, 0.0),
            Punto(1.0, 0.0),
            Punto(2.0, 0.0),
            Punto(5.0, 5.0)
        )
        val cercano = Calculos.buscarCercano(1.1, 0.0, puntos)
        assertNotNull(cercano)
        assertEquals(1.0, cercano!!.x, 1e-10)
    }

    // ── KdTree2D ──────────────────────────────────────────────────────────────

    @Test
    fun `KdTree2D vecino mas cercano`() {
        val kd = KdTree2D()
        kd.insert(Punto(0.0, 0.0))
        kd.insert(Punto(3.0, 4.0))
        kd.insert(Punto(10.0, 10.0))
        val vecino = kd.nearestNeighbor(3.1, 3.9)
        assertNotNull(vecino)
        assertEquals(3.0, vecino!!.x, 1e-10)
        assertEquals(4.0, vecino.y, 1e-10)
    }

    @Test
    fun `NmeaParser extrae fecha y hora UTC de trama RMC`() {
        val rmc = "\$GPRMC,123519,A,4139.3636,N,00443.7376,W,002.4,090.0,221226,000.0,W*7A"
        val trama = NmeaParser.parsear(rmc) as? TramaRMC
        assertNotNull(trama)
        assertNotNull(trama!!.utcMillis)
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = trama.utcMillis!!
        }
        assertEquals(2026, cal.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, cal.get(Calendar.MONTH))
        assertEquals(22, cal.get(Calendar.DAY_OF_MONTH))
        assertEquals(12, cal.get(Calendar.HOUR_OF_DAY))
        assertEquals(35, cal.get(Calendar.MINUTE))
        assertEquals(19, cal.get(Calendar.SECOND))
    }
}
