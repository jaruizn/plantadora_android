package com.agrocontrol.plantadora.domain.engine

import com.agrocontrol.plantadora.domain.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/**
 * Motor de control de plantado: máquina de estados y lógica de disparo.
 * Portado desde PanelDerecho.cs (método Posicion + máquina de estados) y
 * EntradaSalida.cs (ActualizarEstado).
 *
 * Responsabilidades:
 *  - Calcular distancia al punto de plantado más cercano.
 *  - Calcular desviación lateral (cross-track error) respecto a la línea de pasada.
 *  - Determinar el momento exacto de disparo de la electroválvula con compensación de:
 *      · Retardo del actuador (noria/tiempo/pistón).
 *      · Velocidad de avance.
 *      · Inclinación del terreno.
 *      · Distancia antena-plantadora.
 *  - Emitir eventos de disparo como StateFlow consumible por HardwareIoService.
 *  - Gestionar la máquina de estados del actuador (noria/tiempo/pistón).
 *
 * Threading: [actualizarPosicion] debe llamarse desde Dispatchers.Default a ~50 Hz.
 *            [actualizarEstadoActuador] debe llamarse desde Dispatchers.IO a ~100 Hz.
 */
class PlantingEngine(
    private val configuracion: com.agrocontrol.plantadora.domain.model.Configuracion
) {
    // ── Estado publicado ──────────────────────────────────────────────────────

    private val _estadoPlantado = MutableStateFlow(EstadoPlantado())
    val estadoPlantado: StateFlow<EstadoPlantado> = _estadoPlantado

    /** Emite true cada vez que debe ejecutarse un pulso de plantado */
    private val _eventoPlantar = MutableStateFlow(false)
    val eventoPlantar: StateFlow<Boolean> = _eventoPlantar

    // ── Estado interno ────────────────────────────────────────────────────────

    private var puntoAnterior: Punto? = null
    private var puntoCercano: Punto? = null
    private var distanciaAnterior = Double.MAX_VALUE
    private var distanciaMin = Double.MAX_VALUE
    private var delta = 0.0
    private var flag = false   // true = ya se ha disparado para este punto objetivo

    // Para la máquina de estados del actuador (portado de EntradaSalida.cs)
    private var flipflop = false
    private var estadoSalida = false
    private var estadoEntrada1 = false
    private var estadoEntrada2 = false
    private var tiempoleido = true
    private var horaActivacionMs = 0L
    private val buffer = ArrayDeque<Double>()

    @Volatile var retardo2sensor = 0.0   // media móvil de retardo medido (segundos)

    // ── Actualización cinemática (~50 Hz) ─────────────────────────────────────

    /**
     * Calcula guiado y lógica de disparo para la posición actual del tractor.
     *
     * @param puntoActual    Posición actual en coordenadas locales del patrón
     * @param velocidad      Velocidad en km/h
     * @param inclinacion    Factor de inclinación del terreno (1.0 = plano)
     * @param malla          Lista de puntos de plantado visible (coordenadas locales del patrón)
     * @param plantadora     Configuración del apero
     * @param campo          Configuración del campo
     * @param retardo2       Retardo medido por segundo sensor (segundos)
     * @param correccionGps  true si hay fix DGPS/RTK activo
     */
    fun actualizarPosicion(
        puntoActual: Punto,
        velocidad: Double,
        inclinacion: Double,
        malla: List<Punto>,
        plantadora: Plantadora,
        campo: Campo,
        retardo2: Double,
        correccionGps: Boolean
    ) {
        val anterior = puntoAnterior
        if (anterior != null && anterior == puntoActual) return   // sin movimiento

        // ── Cálculo del retardo compensado ────────────────────────────────────
        val controlPendiente = if (configuracion.controlPendiente == 0) 1.0 else inclinacion
        val retardo = when {
            plantadora.noria  -> if (plantadora.segundoSensor) retardo2 else plantadora.pulsoSensor
            plantadora.piston -> plantadora.pulsoPiston
            else              -> plantadora.pulsoTiempo
        }

        // Distancia que recorre el tractor durante el retardo del actuador
        val distanciaPulso = (velocidad * 1000.0 * retardo) / 3600.0  // metros
        // Compensación geométrica por separación antena–punto de caída e inclinación
        val distanciaCompensada = plantadora.distancia / controlPendiente

        // Punto compensado: adelantamos el punto de referencia en la dirección de avance
        val puntoComp = Punto(puntoActual)
        if (anterior != null) {
            val r = Recta(anterior, puntoActual)
            val desplaz = Punto(0.0, distanciaPulso + distanciaCompensada)
            val mat = Matrix2D()
            mat.translate(0.0, distanciaPulso + distanciaCompensada)
            mat.rotate(r.angulo())
            mat.transform(desplaz)
            puntoComp.x += desplaz.x
            puntoComp.y += desplaz.y
        }

        // ── Búsqueda del punto de plantado más cercano ────────────────────────
        val cercano = Calculos.buscarCercano(puntoComp.x, puntoComp.y, malla)
            ?: run {
                puntoAnterior = Punto(puntoActual)
                return
            }
        puntoCercano = cercano

        // ── Desviación lateral (cross-track error) ────────────────────────────
        val r = if (anterior != null) Recta(anterior, puntoActual) else null
        val distanciaRect = r?.distanciaPunto(cercano) ?: 0.0

        // Signo del desvío: ¿el tractor va a la izquierda o derecha del surco?
        val posicion = if (r != null && anterior != null) {
            (puntoActual.y - anterior.y) * cercano.x +
            (anterior.x - puntoActual.x) * cercano.y +
            (puntoActual.x * anterior.y - puntoActual.y * anterior.x)
        } else 0.0

        // ── Distancia longitudinal al punto objetivo ──────────────────────────
        val proyectado = r?.puntoDeRectaMasCercano(cercano)
        distanciaMin = proyectado?.distancia(cercano) ?: puntoComp.distancia(cercano)

        // ── Filtro pasabajo de avance ─────────────────────────────────────────
        delta = delta * 0.90 + (distanciaAnterior - distanciaMin) * 0.10

        // ── Máquina de estados de disparo ─────────────────────────────────────
        val dentroDeHisteresis = distanciaRect < campo.histeresis

        if (dentroDeHisteresis) {
            // Aproximándose al punto objetivo
            if (distanciaMin < distanciaAnterior) {
                // Disparo 1: en el punto de máxima cercanía
                if (distanciaMin < abs(delta / 2.0) && !flag) {
                    if (correccionGps || !configuracion.plantarConDgps) {
                        flag = true
                        _eventoPlantar.value = true
                    }
                }
            } else {
                // Disparo 2: sobrepaso sin haber disparado → forzar
                if (!flag && distanciaMin < campo.histeresis) {
                    if (correccionGps || !configuracion.plantarConDgps) {
                        flag = true
                        _eventoPlantar.value = true
                    }
                }
            }
        } else {
            // Fuera de histéresis: resetear flag para el próximo punto
            if (flag && distanciaMin > campo.histeresis * 2) {
                flag = false
                _eventoPlantar.value = false
            }
        }

        distanciaAnterior = distanciaMin
        puntoAnterior = Punto(puntoActual)

        // ── Publicar estado ───────────────────────────────────────────────────
        _estadoPlantado.value = EstadoPlantado(
            distanciaAlObjetivo = distanciaMin,
            desviacionLateral = distanciaRect,
            signoPosicion = posicion,
            distanciaPulso = distanciaPulso,
            puntoCercano = puntoCercano?.let { Punto(it) },
            enHisteresis = dentroDeHisteresis,
            xLocal = puntoActual.x,
            yLocal = puntoActual.y,
            retardoAplicado = retardo
        )
    }

    /** Dispara manualmente un pulso de plantado para test o verificación */
    fun dispararManual() {
        _eventoPlantar.value = true
    }

    /** Llamar después de confirmar que la electroválvula se ha activado */
    fun confirmarPlantado() {
        _eventoPlantar.value = false
    }

    // ── Máquina de estados del actuador (~100 Hz) ─────────────────────────────

    /**
     * Actualiza la máquina de estados de la electroválvula.
     * Debe llamarse a ~100 Hz desde HardwareIoService.
     *
     * @param entrada1  Estado del sensor CTS (vuelta completa / posición reposo)
     * @param entrada2  Estado del sensor DSR (caída de planta / posición extendida)
     * @param ahoraMs   Timestamp actual en ms
     * @param plantadora Configuración del apero
     * @return          Par (salida1: Boolean, salida2: Boolean) para aplicar al hardware
     */
    fun actualizarEstadoActuador(
        entrada1: Boolean,
        entrada2: Boolean,
        ahoraMs: Long,
        plantadora: Plantadora,
        medidasSensor: Int
    ): Pair<Boolean, Boolean> {
        estadoEntrada1 = entrada1
        estadoEntrada2 = entrada2

        var salida1 = estadoSalida
        var salida2 = false

        when {
            plantadora.noria -> {
                if (entrada1) {
                    if (!flipflop &&
                        (ahoraMs - horaActivacionMs) > configuracion.pulsoMinimo) {
                        salida1 = false
                        estadoSalida = false
                    }
                } else {
                    flipflop = false
                }
                if (plantadora.segundoSensor) {
                    actualizarSegundoSensorNoria(entrada2, ahoraMs, medidasSensor)
                }
            }

            plantadora.tiempo -> {
                if (estadoSalida) {
                    val tiempoApertura = (plantadora.tiempoApertura * 1000).toLong()
                    if ((ahoraMs - horaActivacionMs) > tiempoApertura) {
                        salida1 = false
                        estadoSalida = false
                    }
                }
            }

            plantadora.piston -> {
                if (flipflop) {
                    if (estadoSalida && entrada2) {
                        // Fase 1: planta detectada → retraer pistón
                        salida1 = false
                        estadoSalida = false
                        salida2 = true
                        actualizarSegundoSensorPiston(ahoraMs, medidasSensor)
                        horaActivacionMs = ahoraMs
                    }
                    if (!estadoSalida && entrada1) {
                        // Fase 2: pistón en reposo → ciclo completado
                        salida2 = false
                        flipflop = false
                    }
                    // Timeout de seguridad
                    if ((ahoraMs - horaActivacionMs) > configuracion.valvulaMaximo) {
                        salida1 = false
                        salida2 = false
                        estadoSalida = false
                        flipflop = false
                        // TODO: emitir evento de error al ViewModel
                    }
                }
            }
        }

        return Pair(salida1, salida2)
    }

    fun activarSalida1(ahoraMs: Long, plantadora: Plantadora) {
        if (plantadora.piston && flipflop) return  // ya en ciclo
        horaActivacionMs = ahoraMs
        flipflop = true
        tiempoleido = false
        estadoSalida = true
    }

    private fun actualizarSegundoSensorNoria(
        entrada2: Boolean,
        ahoraMs: Long,
        medidasSensor: Int
    ) {
        if (entrada2 && !tiempoleido) {
            tiempoleido = true
            val retardo = (ahoraMs - horaActivacionMs + configuracion.incrementoRetardo).toDouble() / 1000.0
            if (retardo < 4.0) {
                if (buffer.size >= medidasSensor) buffer.removeFirst()
                buffer.addLast(retardo)
                retardo2sensor = buffer.average()
            }
        }
    }

    private fun actualizarSegundoSensorPiston(ahoraMs: Long, medidasSensor: Int) {
        if (!tiempoleido) {
            tiempoleido = true
            val retardo = (ahoraMs - horaActivacionMs + configuracion.incrementoRetardo).toDouble() / 1000.0
            if (retardo < 4.0) {
                if (buffer.size >= medidasSensor) buffer.removeFirst()
                buffer.addLast(retardo)
                retardo2sensor = buffer.average()
            }
        }
    }
}

// ── DTO de estado de plantado ─────────────────────────────────────────────────

data class EstadoPlantado(
    val distanciaAlObjetivo: Double = 0.0,  // metros al próximo punto de plantado
    val desviacionLateral: Double = 0.0,    // metros de cross-track error
    val signoPosicion: Double = 0.0,        // >0: tractor a la derecha; <0: a la izquierda
    val distanciaPulso: Double = 0.0,       // metros que recorre durante el retardo del actuador
    val puntoCercano: Punto? = null,
    val enHisteresis: Boolean = false,
    val xLocal: Double = 0.0,
    val yLocal: Double = 0.0,
    val retardoAplicado: Double = 0.0
)
