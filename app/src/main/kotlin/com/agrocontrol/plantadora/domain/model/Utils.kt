package com.agrocontrol.plantadora.domain.model

/**
 * Funciones de utilidad.
 * Portado desde Utils.cs.
 */
object Utils {
    /** Convierte un String a Double de forma segura, devolviendo 0.0 si falla */
    fun parseDouble(texto: String?): Double =
        texto?.toDoubleOrNull() ?: 0.0
}

/** Extension function equivalente a Utils.parseDouble */
fun String?.parseDouble(): Double = Utils.parseDouble(this)
