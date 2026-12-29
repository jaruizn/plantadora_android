package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable

/**
 * Parámetros mecánicos y cinemáticos de la máquina plantadora acoplada al tractor.
 *
 * El punto de plantado se define mediante su desplazamiento 3D (X, Y, Z) en metros
 * respecto a la antena GPS en coordenadas del vehículo:
 *  - [desplazamientoX]: lateral (+ derecha, - izquierda)
 *  - [desplazamientoY]: longitudinal (+ delante, - detrás)
 *  - [desplazamientoZ]: vertical (+ arriba, - abajo)
 *
 * Modos de actuación del mecanismo de plantado:
 *  - [noria]: Disco rotativo con sensor de sincronismo (CTS). Modo por defecto en campo.
 *  - [tiempo]: Electroválvula disparada por duración de pulso fija.
 *  - [piston]: Cilindro neumático/hidráulico con dos sensores de carrera (CTS + DSR).
 */
@Serializable
data class Plantadora(
    var nombre: String = "",

    /** Desplazamiento lateral X en metros del punto de plantado respecto a la antena GPS (+ derecha) */
    var desplazamientoX: Double = 0.0,

    /** Desplazamiento longitudinal Y en metros del punto de plantado respecto a la antena GPS (+ delante, - detrás) */
    var desplazamientoY: Double = 0.0,

    /** Desplazamiento vertical Z en metros del punto de plantado respecto a la antena GPS (+ arriba, - abajo) */
    var desplazamientoZ: Double = 0.0,

    // ── Modo Noria ────────────────────────────────────────────────────────────
    var noria: Boolean = false,
    /** Activa un segundo sensor óptico/inductivo para medir el retardo real de caída */
    var segundoSensor: Boolean = false,
    /** Retardo en segundos desde el disparo hasta que la planta sale (medido por sensor) */
    var pulsoSensor: Double = 0.0,

    // ── Modo Tiempo ───────────────────────────────────────────────────────────
    var tiempo: Boolean = false,
    /** Duración del pulso de apertura de la electroválvula (segundos) */
    var tiempoApertura: Double = 0.1,
    /** Retardo en segundos desde el disparo hasta la caída de la planta (configurado manualmente) */
    var pulsoTiempo: Double = 0.0,

    // ── Modo Pistón ───────────────────────────────────────────────────────────
    var piston: Boolean = false,
    /** Retardo en segundos para el mecanismo de pistón */
    var pulsoPiston: Double = 0.0
)
