package com.agrocontrol.plantadora.domain.model

import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.domain.model.Recta
import com.agrocontrol.plantadora.domain.model.Patron
import com.agrocontrol.plantadora.secureapi.PuntoCLogicApi

/**
 * Lógica de negocio del editor de Punto C (falsa escuadra) y coordenadas A-B.
 * Portado desde PUNTOC.cs (lógica extraída, sin UI WinForms).
 *
 * Esta lógica puede usarse desde un ViewModel sin acoplamiento a la UI.
 */
object PuntoCLogic : PuntoCLogicApi {

    /**
     * Calcula el ángulo de falsa escuadra desde la posición GPS actual del tractor.
     * @param patron Patrón con puntoA y puntoB ya definidos
     * @param utmX   Posición X actual del tractor (UTM)
     * @param utmY   Posición Y actual del tractor (UTM)
     * @return Ángulo en grados (0-360) o null si no se puede calcular
     */
    override fun calcularAnguloC(patron: Patron, utmX: Double, utmY: Double): Double? {
        val a = patron.puntoA ?: return null
        val b = patron.puntoB ?: return null

        val r1 = Recta(a, b)
        val posicionTractor = Punto(utmX, utmY)
        val r2 = Recta(a, posicionTractor)

        var angulo = r1.angulo(r2)
        if (angulo < 0) angulo += 360.0
        return angulo
    }

    /**
     * Desplaza el Punto A una distancia [metros] a lo largo de la línea AB.
     * @return Nuevo Punto A, o null si puntoA o puntoB no están definidos
     */
    override fun desplazarPuntoA(patron: Patron, metros: Double): Punto? {
        val a = patron.puntoA ?: return null
        val b = patron.puntoB ?: return null

        val r1 = Recta(a, b)
        val r2 = r1.perpendicularPunto(a)
        val r3 = r2.paralelaADistancia(-metros)
        return r1.interseccionRectaPerpendicular(r3)
    }

    /**
     * Valida que el ángulo de falsa escuadra sea operativo (evita pasadas casi paralelas).
     * Rango válido: 45°-135° ó 225°-315°.
     */
    override fun esAnguloValido(angulo: Double): Boolean =
        Patron.esFalsaEscuadraValida(angulo)
}
