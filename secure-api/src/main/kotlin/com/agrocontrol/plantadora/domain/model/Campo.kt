package com.agrocontrol.plantadora.domain.model

import kotlinx.serialization.Serializable

/**
 * Configuración agronómica de la parcela de cultivo.
 * Portado desde Campo.cs. Clase de datos pura.
 *
 * Define la geometría del marco de plantación:
 *  - Separación entre líneas ([anchoPasadas]).
 *  - Distancia longitudinal entre plantas ([distanciaPlantas]).
 *  - Patrón alternado ([tresbolillo]): en pasadas impares se desplaza medio paso.
 *  - Tolerancia de histéresis ([histeresis]) para evitar dobles disparos.
 */
@Serializable
data class Campo(
    var nombre: String = "",
    var anchoPasadas: Double = 1.0,
    var distanciaPlantas: Double = 1.0,
    /** Margen de tolerancia espacial (m) para la lógica de activación del disparo */
    var histeresis: Double = 2.0,
    /** true = patrón al tresbolillo (quincunce); false = marco real rectangular */
    var tresbolillo: Boolean = false
)
