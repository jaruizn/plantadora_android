package com.agrocontrol.plantadora.domain.engine

import com.agrocontrol.plantadora.domain.model.Calculos
import com.agrocontrol.plantadora.domain.model.Campo
import com.agrocontrol.plantadora.domain.model.EstadoPlantado
import com.agrocontrol.plantadora.domain.model.Matrix2D
import com.agrocontrol.plantadora.domain.model.Plantadora
import com.agrocontrol.plantadora.domain.model.Punto
import com.agrocontrol.plantadora.domain.model.Recta
import com.agrocontrol.plantadora.secureapi.PlantingEngineApi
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
    @Volatile private var configuracion: com.agrocontrol.plantadora.domain.model.Configuracion
) : PlantingEngineApi {
    // ── Estado publicado ──────────────────────────────────────────────────────

    private val _estadoPlantado = MutableStateFlow(EstadoPlantado())
    override val estadoPlantado: StateFlow<EstadoPlantado> = _estadoPlantado

    /** Emite true cada vez que debe ejecutarse un pulso de plantado */
    private val _eventoPlantar = MutableStateFlow(false)
    override val eventoPlantar: StateFlow<Boolean> = _eventoPlantar

    // ── Estado interno ────────────────────────────────────────────────────────

    private val engineLock = Any()
    private var puntoCercano: Punto? = null
    private var ultimoObjetivo: Punto? = null
    private var ultimoPuntoDisparado: Punto? = null
    private var distanciaMin = Double.MAX_VALUE
    private var flag = false   // true = ya se ha disparado para este punto objetivo
    private var seEstabaAcercando = false
    private var prevPasoX = 0.0
    private var prevPasoY = 0.0
    private var accumPasoY = 0.25
    private var sentidoY = 1.0

    // Para la máquina de estados del actuador (portado de EntradaSalida.cs)
    private var flipflop = false
    private var estadoSalida = false
    private var estadoSalida2 = false
    private var estadoEntrada1 = false
    private var estadoEntrada2 = false
    private var tiempoleido = true
    private var horaActivacionMs = 0L
    private val buffer = ArrayDeque<Double>()

    @Volatile override var retardo2sensor = 0.0   // media móvil de retardo medido (segundos)
    @Volatile override var onDisparoInmediato: (() -> Unit)? = null

    // Objetos reutilizables para evitar asignaciones en el bucle crítico
    private val scratchPuntoComp = Punto(0.0, 0.0)
    private val scratchDesplaz = Punto(0.0, 0.0)
    private val scratchMat = Matrix2D()
    private val scratchPuntoAnterior = Punto(0.0, 0.0)
    private var hasPuntoAnterior = false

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
    override fun actualizarPosicion(
        puntoActual: Punto,
        velocidad: Double,
        inclinacion: Double,
        malla: List<Punto>,
        plantadora: Plantadora,
        campo: Campo,
        retardo2: Double,
        correccionGps: Boolean,
        usarEjePatron: Boolean,
        rumboGrados: Double?
    ) {
        synchronized(engineLock) {
            val anterior = if (hasPuntoAnterior) scratchPuntoAnterior else null
            if (anterior != null && anterior == puntoActual) return   // sin movimiento

            val pasoX = if (anterior != null) puntoActual.x - anterior.x else 0.0
            val pasoY = if (anterior != null) puntoActual.y - anterior.y else 0.0
            val pasoMag = kotlin.math.hypot(pasoX, pasoY)
            // Esperar a acumular al menos 1 cm de desplazamiento real desde el paso anterior
            if (anterior != null && pasoMag < 0.01) return

            // ── Cálculo del retardo compensado ────────────────────────────────────
            val retardo = when {
                plantadora.noria  -> if (plantadora.segundoSensor) retardo2 else plantadora.pulsoSensor
                plantadora.piston -> plantadora.pulsoPiston
                else              -> plantadora.pulsoTiempo
            }

            // Distancia que recorre el tractor durante el retardo del actuador.
            val distanciaPulso = (velocidad * 1000.0 * retardo) / 3600.0  // metros

            // Punto compensado: adelantamos el punto de referencia en la dirección exacta de avance
            scratchPuntoComp.set(puntoActual)
            val puntoComp = scratchPuntoComp
            if (anterior != null && pasoMag > 1e-6 && distanciaPulso > 0.0) {
                puntoComp.x += (pasoX / pasoMag) * distanciaPulso
                puntoComp.y += (pasoY / pasoMag) * distanciaPulso
            }

            // ── Búsqueda del punto de plantado más cercano ────────────────────────
            val cercano = Calculos.buscarCercano(puntoComp.x, puntoComp.y, malla)
                ?: run {
                    scratchPuntoAnterior.set(puntoActual)
                    hasPuntoAnterior = true
                    return
                }
            puntoCercano = cercano

            // ── Desviación lateral (cross-track error) ────────────────────────────
            val distanciaRect: Double
            val posicion: Double
            if (rumboGrados != null) {
                // Desplazamiento lateral necesario para pasar por el punto más cercano
                // perpendicular a la línea del rumbo actual (0°=Norte, 90°=Este; + = derecha).
                val rad = rumboGrados * (kotlin.math.PI / 180.0)
                val dx = cercano.x - puntoActual.x
                val dy = cercano.y - puntoActual.y
                val desplDerecha = dx * kotlin.math.cos(rad) - dy * kotlin.math.sin(rad)
                distanciaRect = abs(desplDerecha)
                posicion = desplDerecha
            } else if (usarEjePatron) {
                // En coordenadas locales del patrón, cada pasada es paralela al eje Y (X = cercano.x).
                // Medir respecto al eje del surco evita picos y cambios de signo por ruido angular de pasos cortos.
                if (anterior != null && abs(pasoY) > 1e-6) {
                    accumPasoY = (accumPasoY + pasoY).coerceIn(-0.25, 0.25)
                    if (accumPasoY >= 0.10) sentidoY = 1.0
                    else if (accumPasoY <= -0.10) sentidoY = -1.0
                }
                val dxPatron = cercano.x - puntoActual.x
                distanciaRect = abs(dxPatron)
                posicion = dxPatron * sentidoY
            } else {
                val r = if (anterior != null) Recta(anterior, puntoActual) else null
                distanciaRect = r?.distanciaPunto(cercano) ?: 0.0

                // Signo del desvío: ¿el tractor va a la izquierda o derecha del surco?
                posicion = if (r != null && anterior != null) {
                    (puntoActual.y - anterior.y) * cercano.x +
                    (anterior.x - puntoActual.x) * cercano.y +
                    (puntoActual.x * anterior.y - puntoActual.y * anterior.x)
                } else 0.0
            }

            // ── Distancia actual y distancia estimada en el siguiente paso ────────
            val distanciaActual = puntoComp.distancia(cercano)
            distanciaMin = distanciaActual

            // Comprobar que el paso es avance real (no un retroceso puntual por corrección GPS)
            val esAvanceReal = anterior != null &&
                (prevPasoX * pasoX + prevPasoY * pasoY >= 0.0 || (prevPasoX == 0.0 && prevPasoY == 0.0))

            val siguienteX = puntoComp.x + pasoX
            val siguienteY = puntoComp.y + pasoY
            val distanciaSiguienteEstimada = kotlin.math.hypot(cercano.x - siguienteX, cercano.y - siguienteY)

            // ── Máquina de estados de disparo ─────────────────────────────────────
            if (ultimoObjetivo != cercano) {
                ultimoObjetivo = Punto(cercano)
                flag = (ultimoPuntoDisparado == cercano)
                seEstabaAcercando = false
                _eventoPlantar.value = false
            }

            val dentroDeHisteresis = distanciaRect < campo.histeresis

            if (dentroDeHisteresis && esAvanceReal) {
                if (distanciaSiguienteEstimada < distanciaActual) {
                    // En el siguiente paso sigue acercándose al objetivo -> esperar
                    seEstabaAcercando = true
                } else if (seEstabaAcercando &&
                    distanciaSiguienteEstimada > distanciaActual &&
                    !flag &&
                    distanciaActual < campo.histeresis
                ) {
                    // Ya se estaba acercando y en el siguiente paso empieza a alejarse -> plantar
                    if (correccionGps || !configuracion.plantarConDgps) {
                        flag = true
                        seEstabaAcercando = false
                        ultimoPuntoDisparado = Punto(cercano)
                        // Publicar estado ANTES de invocar onDisparoInmediato para que xComp/yComp estén al día
                        _estadoPlantado.value = EstadoPlantado(
                            distanciaAlObjetivo = distanciaActual,
                            desviacionLateral = distanciaRect,
                            signoPosicion = posicion,
                            distanciaPulso = distanciaPulso,
                            puntoCercano = Punto(cercano),
                            enHisteresis = dentroDeHisteresis,
                            xLocal = puntoActual.x,
                            yLocal = puntoActual.y,
                            xComp = puntoComp.x,
                            yComp = puntoComp.y,
                            retardoAplicado = retardo
                        )
                        onDisparoInmediato?.invoke()
                        _eventoPlantar.value = true
                    }
                }
            } else if (!dentroDeHisteresis) {
                seEstabaAcercando = false
                if (flag && distanciaActual > campo.histeresis * 2) {
                    flag = false
                    _eventoPlantar.value = false
                }
            }

            if (esAvanceReal) {
                prevPasoX = pasoX
                prevPasoY = pasoY
            }
            scratchPuntoAnterior.set(puntoActual)
            hasPuntoAnterior = true

            // ── Publicar estado ───────────────────────────────────────────────────
            _estadoPlantado.value = EstadoPlantado(
                distanciaAlObjetivo = distanciaActual,
                desviacionLateral = distanciaRect,
                signoPosicion = posicion,
                distanciaPulso = distanciaPulso,
                puntoCercano = puntoCercano?.let { Punto(it) },
                enHisteresis = dentroDeHisteresis,
                xLocal = puntoActual.x,
                yLocal = puntoActual.y,
                xComp = puntoComp.x,
                yComp = puntoComp.y,
                retardoAplicado = retardo
            )
        }
    }

    /** Dispara manualmente un pulso de plantado para test o verificación */
    override fun dispararManual() {
        _eventoPlantar.value = true
    }

    /** Llamar después de confirmar que la electroválvula se ha activado */
    override fun confirmarPlantado() {
        _eventoPlantar.value = false
    }

    /** Reinicia el seguimiento de posición/objetivos para comenzar un trabajo nuevo sin perder retardo2sensor */
    override fun resetSeguimiento() {
        synchronized(engineLock) {
            puntoCercano = null
            ultimoObjetivo = null
            ultimoPuntoDisparado = null
            distanciaMin = Double.MAX_VALUE
            flag = false
            seEstabaAcercando = false
            prevPasoX = 0.0
            prevPasoY = 0.0
            accumPasoY = 0.25
            sentidoY = 1.0
            scratchPuntoAnterior.x = 0.0
            scratchPuntoAnterior.y = 0.0
            hasPuntoAnterior = false
            _eventoPlantar.value = false
            _estadoPlantado.value = EstadoPlantado()
        }
    }

    override fun actualizarConfiguracion(configuracion: com.agrocontrol.plantadora.domain.model.Configuracion) {
        synchronized(engineLock) {
            this.configuracion = configuracion
        }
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
    override fun actualizarEstadoActuador(
        entrada1: Boolean,
        entrada2: Boolean,
        ahoraMs: Long,
        plantadora: Plantadora,
        medidasSensor: Int
    ): Pair<Boolean, Boolean> {
        estadoEntrada1 = entrada1
        estadoEntrada2 = entrada2

        var salida1 = estadoSalida
        var salida2 = if (plantadora.piston) {
            estadoSalida2
        } else {
            estadoSalida2 = false
            false
        }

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

            plantadora.piston -> {
                if (flipflop) {
                    if (estadoSalida && entrada2) {
                        // Fase 1: planta detectada → retraer pistón
                        salida1 = false
                        estadoSalida = false
                        salida2 = true
                        estadoSalida2 = true
                        actualizarSegundoSensorPiston(ahoraMs, medidasSensor)
                        horaActivacionMs = ahoraMs
                    } else if (estadoSalida2 && entrada1) {
                        // Fase 2: pistón en reposo → ciclo completado
                        salida2 = false
                        estadoSalida2 = false
                        flipflop = false
                    }
                    // Timeout de seguridad
                    if ((ahoraMs - horaActivacionMs) > configuracion.valvulaMaximo) {
                        salida1 = false
                        salida2 = false
                        estadoSalida = false
                        estadoSalida2 = false
                        flipflop = false
                        // TODO: emitir evento de error al ViewModel
                    }
                }
            }

            else -> {
                if (estadoSalida) {
                    val tiempoApertura = (plantadora.tiempoApertura.coerceAtLeast(0.05) * 1000).toLong()
                    if ((ahoraMs - horaActivacionMs) > tiempoApertura) {
                        salida1 = false
                        estadoSalida = false
                    }
                }
            }
        }

        return Pair(salida1, salida2)
    }

    override fun activarSalida1(ahoraMs: Long, plantadora: Plantadora) {
        if (plantadora.piston && flipflop) return  // ya en ciclo
        horaActivacionMs = ahoraMs
        flipflop = true
        tiempoleido = false
        estadoSalida = true
        estadoSalida2 = false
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
