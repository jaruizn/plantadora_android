package com.agrocontrol.plantadora.domain.model

// ── DTOs de entrada NMEA ──────────────────────────────────────────────────────

data class GgaData(
    val latitud: Double,
    val longitud: Double,
    val altitud: Double,
    val fixQuality: FixQuality,
    val timeMs: Int = 0,
    val sats: Int = 0,
    val hdop: Double = 0.0,
    val age: Double = 0.0,
    val undulation: Double = 0.0,
    val timestampMs: Long = System.currentTimeMillis()
)

enum class FixQuality { INVALIDO, GPS, DGPS, RTK, OMNI, FLOTANTE }

sealed class NmeaTrama
data class TramaGGA(val data: GgaData) : NmeaTrama()
data class TramaVTG(val rumboVerdadero: Double, val velocidadKm: Double) : NmeaTrama()
data class TramaHDT(val heading: Double) : NmeaTrama()
data class TramaRMC(
    val latitud: Double,
    val longitud: Double,
    val velocidadKm: Double,
    val rumbo: Double,
    val timeMs: Int = 0,
    val utcMillis: Long? = null
) : NmeaTrama()

// ── DTO de estado cinemático (publicado por StateFlow) ────────────────────────

data class EstadoCinematico(
    /** Coordenada Este UTM del punto de plantado (tras aplicar desplazamiento XYZ + inclinómetro) */
    val utmX: Double = 0.0,
    /** Coordenada Norte UTM del punto de plantado (tras aplicar desplazamiento XYZ + inclinómetro) */
    val utmY: Double = 0.0,
    val huso: Int = 0,
    val latitud: Double = 0.0,
    val longitud: Double = 0.0,
    /** Altitud del punto de plantado (m) */
    val altitud: Double = 0.0,
    /** Coordenadas UTM crudas de la antena GPS */
    val xGps: Double = 0.0,
    val yGps: Double = 0.0,
    val zGps: Double = 0.0,
    val velocidad: Double = 0.0,
    val rumbo: Double = 0.0,
    val fixQuality: FixQuality = FixQuality.INVALIDO,
    val sats: Int = 0,
    val age: Double = 0.0,
    val roll: Double = 0.0,
    val pitch: Double = 0.0,
    val imuCalibrated: Boolean = false,
    val inclinacion: Double = 1.0,
    val inclGrados: Double = 0.0,
    val inclinacionLongitudinal: Double = 0.0,
    val inclinacionTransversal: Double = 0.0
)

// ── DTO de estado de plantado ─────────────────────────────────────────────────

data class EstadoPlantado(
    val distanciaAlObjetivo: Double = 0.0,
    val desviacionLateral: Double = 0.0,
    val signoPosicion: Double = 0.0,
    val distanciaPulso: Double = 0.0,
    val puntoCercano: Punto? = null,
    val enHisteresis: Boolean = false,
    val xLocal: Double = 0.0,
    val yLocal: Double = 0.0,
    val xComp: Double = 0.0,
    val yComp: Double = 0.0,
    val retardoAplicado: Double = 0.0
)

// ── DTO de estado del hardware ────────────────────────────────────────────────

data class EstadoHardware(
    val sensor1: Boolean = false,
    val sensor2: Boolean = false,
    val valvulaActiva: Boolean = false,
    val valvula2Activa: Boolean = false,
    val desplazadorIzq: Boolean = false,
    val desplazadorDer: Boolean = false,
    val puertoControlAbierto: Boolean = false,
    val puertoGpsAbierto: Boolean = false,
    val controladorCanDetectado: Boolean = false,
    val controladorCanConfigurado: Boolean = false,
    val imuDetectado: Boolean = false,
    val imuCalibrado: Boolean = false
)

enum class AxPullMode(val code: Int) {
    DISABLED(0),
    PULLUP(1),
    PULLDOWN(2)
}
