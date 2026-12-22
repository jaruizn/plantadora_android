package com.agrocontrol.plantadora.ui.components

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Vista de la Barra de Luces LED de Guiado (30 LEDs + indicador digital central).
 * Portado desde BARRA_ESTADO_LINEA de FormularioPrincipal.Designer.cs.
 *
 * Utilizable directamente en archivos de layout XML de Android Studio:
 * `<com.agrocontrol.plantadora.ui.components.BarraLucesLedView ... />`
 */
class BarraLucesLedView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var desviacionCm: Double = 0.0
        set(value) {
            if (field != value) {
                field = value
                postInvalidate()
            }
        }

    private val paintFondo = Paint().apply {
        color = Color.parseColor("#102027")
        style = Paint.Style.FILL
    }

    private val paintLedApagado = Paint().apply {
        color = Color.parseColor("#37474F")
        style = Paint.Style.FILL
    }

    private val paintVerde = Paint().apply {
        color = Color.parseColor("#00E676")
        style = Paint.Style.FILL
    }

    private val paintAmarillo = Paint().apply {
        color = Color.parseColor("#FFD600")
        style = Paint.Style.FILL
    }

    private val paintRojo = Paint().apply {
        color = Color.parseColor("#D50000")
        style = Paint.Style.FILL
    }

    private val paintCajaTexto = Paint().apply {
        color = Color.parseColor("#1E272C")
        style = Paint.Style.FILL
    }

    private val paintTexto = Paint().apply {
        color = Color.parseColor("#FFD54F")
        textSize = 34f
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
        isAntiAlias = true
    }

    private val rectLed = RectF()
    private val rectCentro = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Fondo oscuro
        canvas.drawRect(0f, 0f, w, h, paintFondo)

        val centroW = 80f
        val centroX = w / 2f
        val numLedsLado = 15
        val espacioDisponibleLado = (w - centroW) / 2f
        val ledAncho = (espacioDisponibleLado / numLedsLado) - 2f
        val ledTop = 4f
        val ledBottom = h - 4f

        val desvioEntero = desviacionCm.roundToInt()
        val ledsActivos = (abs(desvioEntero) / 2).coerceIn(0, numLedsLado)
        val tractorALaDerecha = desvioEntero > 0

        // 1. Dibujar LEDs Izquierda (15 a 1 de fuera hacia el centro)
        for (i in numLedsLado downTo 1) {
            val idxDesdeCentro = i
            val xLeft = (numLedsLado - i) * (ledAncho + 2f) + 2f
            val xRight = xLeft + ledAncho
            rectLed.set(xLeft, ledTop, xRight, ledBottom)

            val encendido = (!tractorALaDerecha && idxDesdeCentro <= ledsActivos)
            val colorPaint = when {
                !encendido -> paintLedApagado
                idxDesdeCentro <= 2 -> paintVerde
                idxDesdeCentro <= 8 -> paintAmarillo
                else -> paintRojo
            }
            canvas.drawRoundRect(rectLed, 3f, 3f, colorPaint)
        }

        // 2. Indicador Digital Central (Desvío numérico en cm)
        rectCentro.set(centroX - (centroW / 2f), 2f, centroX + (centroW / 2f), h - 2f)
        canvas.drawRoundRect(rectCentro, 4f, 4f, paintCajaTexto)

        val textoCm = when {
            desvioEntero > 0 -> "+$desvioEntero"
            desvioEntero < 0 -> "$desvioEntero"
            else -> "00"
        }
        val yTexto = (h / 2f) - ((paintTexto.descent() + paintTexto.ascent()) / 2f)
        canvas.drawText(textoCm, centroX, yTexto, paintTexto)

        // 3. Dibujar LEDs Derecha (1 a 15 del centro hacia fuera)
        val offsetDerecha = centroX + (centroW / 2f)
        for (i in 1..numLedsLado) {
            val idxDesdeCentro = i
            val xLeft = offsetDerecha + (i - 1) * (ledAncho + 2f) + 2f
            val xRight = xLeft + ledAncho
            rectLed.set(xLeft, ledTop, xRight, ledBottom)

            val encendido = (tractorALaDerecha && idxDesdeCentro <= ledsActivos)
            val colorPaint = when {
                !encendido -> paintLedApagado
                idxDesdeCentro <= 2 -> paintVerde
                idxDesdeCentro <= 8 -> paintAmarillo
                else -> paintRojo
            }
            canvas.drawRoundRect(rectLed, 3f, 3f, colorPaint)
        }
    }
}
