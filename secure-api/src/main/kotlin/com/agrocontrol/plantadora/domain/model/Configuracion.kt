package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable

/**
 * Configuración global del sistema: puertos, filtros, calibración y parámetros de ingeniería.
 * Portado desde Configuracion.cs. Clase de datos pura.
 *
 * En Android los puertos COM de Windows (COM1, COM2…) se identifican como
 * nombres de dispositivo USB (/dev/ttyUSB0, etc.) o como índices del driver
 * usb-serial-for-android. El campo [puertoGps] etc. almacenará el identificador
 * de dispositivo USB o el nombre de nodo TTY según el hardware objetivo.
 */
@Serializable
data class Configuracion(

    // ── Comunicaciones ────────────────────────────────────────────────────────
    var puertoGps: String = "",
    var velocidadGps: Int = 9600,
    var puertoControl: String = "",
    var puertoDesplazador: String = "",
    var puertoInclinometro: String = "",

    // ── Bus CAN / Controlador AX021911 ────────────────────────────────────────
    var canInterface: String = "can0",
    var canBaudRate: Int = 250_000,
    var canNodeId: Int = 0x7F,
    /** Modo eléctrico entradas digitales AX021911: 0=Sin pull, 1=Pull-up 22kΩ, 2=Pull-down 22kΩ */
    var entradasPullMode: Int = 2,
    /** Tiempo de antirebote (debounce) en ms para entradas digitales AX021911 */
    var entradasDebounceMs: Int = 5,

    // ── Filtros de señal ──────────────────────────────────────────────────────
    /** Número de muestras para la media móvil de velocidad */
    var medidasVelocidad: Int = 20,
    /** Número de muestras para la media móvil de tiempo de sensor */
    var medidasSensor: Int = 4,
    /** Número de muestras para la media móvil del inclinómetro */
    var medidasInclinacion: Int = 10,
    /** 1 = compensación de pendiente activa; 0 = inclinación fijada a 1 (plano) */
    var controlPendiente: Int = 1,

    // ── Tiempos y seguridad de electroválvulas ────────────────────────────────
    /** Tiempo máximo en ms que puede estar activa la válvula antes de forzar apagado */
    var valvulaMaximo: Int = 5000,
    /** Pulso mínimo en ms para filtrar rebotes del sensor de posición */
    var pulsoMinimo: Int = 200,
    /** Incremento de retardo en ms para compensar variaciones mecánicas */
    var incrementoRetardo: Int = 0,

    // ── Calibración del inclinómetro ──────────────────────────────────────────
    var inclinometro: Boolean = false,
    var longitudinalCero: Float = 0f,
    var transversalCero: Float = 0f,
    var longitudinalHabilitado: Boolean = false,
    var transversalHabilitado: Boolean = false,
    var invertirLongitudinal: Boolean = false,
    var invertirTransversal: Boolean = false,

    // ── Desplazador lateral hidráulico ────────────────────────────────────────
    var desplazador: Boolean = false,
    /** Banda muerta en cm: por debajo de este desvío no se activa el desplazador */
    var bandaMuerta: Double = 5.0,
    /** Número de pulsos de 10 ms activos por cada 10 ciclos (modulación PWM por software) */
    var pulsosDesplazador: Int = 5,

    // ── Sistema y guiado ──────────────────────────────────────────────────────
    /** Solo disparar plantado si el fix GPS es DGPS o RTK */
    var plantarConDgps: Boolean = true,
    /** Retardo de latencia del GPS en segundos para adelantar la posición */
    var retardoGps: Double = 0.0,
    var extrapolacionNmea: Boolean = false,
    /** Número de puntos intermedios a interpolar entre fixes GPS */
    var extrapolacionPuntos: Int = 3,
    var sonidoHabilitado: Boolean = true,
    var idioma: String = "es",
    var clave: String = "2468",

    // ── Nombres de perfiles activos ───────────────────────────────────────────
    var patronActivo: String = "",
    var campoActivo: String = "",
    var plantadoraActiva: String = ""
)
