package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable

/**
 * Configuración global del sistema: comunicaciones, filtros, calibración IMU y parámetros de ingeniería.
 */
@Serializable
data class Configuracion(

    // ── Comunicaciones ────────────────────────────────────────────────────────
    var gpsBaudRate: Int = 38400,
    var puertoControl: String = "",
    var puertoDesplazador: String = "",

    // ── Bus CAN / Controlador AX021911 ────────────────────────────────────────
    var canInterface: String = "can0",
    var canBaudRate: Int = 500_000,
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
    /** Número de puntos guardados en AngleBuffer para el cálculo del rumbo */
    var medidasRumbo: Int = 20,

    // ── Tiempos y seguridad de electroválvulas ────────────────────────────────
    /** Tiempo máximo en ms que puede estar activa la válvula antes de forzar apagado */
    var valvulaMaximo: Int = 5000,
    /** Pulso mínimo en ms para filtrar rebotes del sensor de posición */
    var pulsoMinimo: Int = 200,
    /** Incremento de retardo en ms para compensar variaciones mecánicas */
    var incrementoRetardo: Int = 0,

    // ── Inclinómetro IMU por CANbus (WIT) ─────────────────────────────────────
    var inclinometro: Boolean = false,
    var witPositionHorizontal: Boolean = true,
    /** Orientación de montaje del sensor (0=0°, 1=90°, 2=180°, 3=270°) */
    var imuPosition: Int = 0,
    /** Rapidez de reacción del filtro Kalman (1..100) */
    var imuResponsiveness: Int = 50,
    var imuCalibStatus: IMUCalibStatus = IMUCalibStatus.UNCALIB,
    var imuCalibrationProfile: IMUCalibrationProfile = IMUCalibrationProfile(),

    // ── Desplazador lateral hidráulico ────────────────────────────────────────
    var desplazador: Boolean = false,
    /** Banda muerta en cm: por debajo de este desvío no se activa el desplazador */
    var bandaMuerta: Double = 5.0,
    /** Valor heredado (1..10) equivalente a 10..100% para compatibilidad con JSON previos */
    var pulsosDesplazador: Int = 5,
    /** Ciclo de trabajo PWM hardware en el controlador AX021911 (1..100%; -1 = usar pulsosDesplazador*10) */
    var pwmDesplazador: Int = -1,

    // ── Sistema y guiado ──────────────────────────────────────────────────────
    /** Solo disparar plantado si el fix GPS es DGPS o RTK */
    var plantarConDgps: Boolean = true,
    /** Retardo de latencia del GPS en segundos para adelantar la posición */
    var retardoGps: Double = 0.0,
    var extrapolacionNmea: Boolean = false,
    /** Número de puntos intermedios a interpolar entre fixes GPS */
    var extrapolacionPuntos: Int = 3,
    var sonidoHabilitado: Boolean = true,
    var mostrarMapaIgn: Boolean = false,
    var tipoMapaIgn: String = "",
    var idioma: String = "es",
    var clave: String = "2468",

    // ── Nombres de perfiles activos ───────────────────────────────────────────
    var patronActivo: String = "",
    var campoActivo: String = "",
    var plantadoraActiva: String = ""
) {
    fun dutyPwmDesplazador(): Int =
        if (pwmDesplazador in 1..100) pwmDesplazador else (pulsosDesplazador.coerceIn(1, 10) * 10)

    fun tipoMapaIgnEfectivo(): String =
        if (tipoMapaIgn.isNotBlank()) tipoMapaIgn else if (mostrarMapaIgn) "PNOA" else "NONE"
}
