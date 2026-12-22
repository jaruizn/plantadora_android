package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable

/**
 * Parámetros mecánicos y cinemáticos de la máquina plantadora acoplada al tractor.
 * Portado desde Plantadora.cs. Clase de datos pura (sin dependencias Android/WinForms).
 *
 * Modos de actuación del mecanismo de plantado:
 *  - [noria]: Disco rotativo con sensor de sincronismo (CTS). Modo por defecto en campo.
 *  - [tiempo]: Electroválvula disparada por duración de pulso fija.
 *  - [piston]: Cilindro neumático/hidráulico con dos sensores de carrera (CTS + DSR).
 *
 * Persistencia: JSON via kotlinx.serialization (en lugar del XML original con XmlSerializer).
 */
@Serializable
data class Plantadora(
    var nombre: String = "",

    /** Distancia en metros desde el eje de guiado del tractor hasta la caída de la planta */
    var distancia: Double = 0.0,

    /** Altura de la antena GPS en metros (para corrección de balanceo del mástil) */
    var altura: Double = 0.0,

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
