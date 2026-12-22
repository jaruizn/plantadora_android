package com.agrocontrol.plantadora.ui.components

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.agrocontrol.plantadora.domain.engine.EstadoPlantado
import com.agrocontrol.plantadora.domain.model.*
import kotlin.math.roundToInt

/**
 * Panel Derecho: Vista táctica de precisión centrada en el cabezal de plantado.
 * Portado desde PanelDerecho.cs.
 *
 * Dibuja:
 *  - Cruceta de puntería central (líneas + círculo negro)
 *  - Cruces verdes en los puntos de plantación más cercanos
 *  - Círculos de tolerancia (histéresis) alrededor de cada punto objetivo
 *  - Distancia numérica al punto más cercano (esquina inferior derecha)
 *
 * Renderiza en hilo dedicado a ~50 Hz via SurfaceHolder.
 * Ocupa ~420×520 px en el layout 1024×600.
 */
class PanelDerechoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    companion object {
        private const val TAMANIO_CRUZ_M = 0.3     // metros por brazo
        private const val RADIO_CIRCULO_PX = 20f   // píxeles del círculo de tolerancia
        private const val ZOOM_FIJO = 128           // zoom fijo del panel derecho

        private val PAINT_FONDO = Paint().apply { color = Color.WHITE }
        private val PAINT_CRUCETA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY; style = Paint.Style.STROKE; strokeWidth = 2f
        }
        private val PAINT_CIRCULO_CRUCETA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY; style = Paint.Style.STROKE; strokeWidth = 5f
        }
        private val PAINT_CRUZ_OBJETIVO = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 3f
        }
        private val PAINT_CIRCULO_OBJETIVO = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.GREEN; style = Paint.Style.STROKE; strokeWidth = 5f
        }
        private val PAINT_DISTANCIA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = 36f; typeface = Typeface.DEFAULT_BOLD
        }
    }

    private var renderThread: Thread? = null
    private var corriendo = false

    @Volatile private var puntosCache: List<Punto> = emptyList()
    @Volatile private var estadoPlantadoCache = EstadoPlantado()
    @Volatile private var matrixCache: Matrix2D = Matrix2D()
    @Volatile private var pendienteRedibujo = false

    init {
        holder.addCallback(this)
    }

    // ── SurfaceHolder.Callback ────────────────────────────────────────────────

    override fun surfaceCreated(holder: SurfaceHolder) {
        corriendo = true
        renderThread = Thread({ bucleRender() }, "PanelDerRender").also { it.start() }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        corriendo = false
        renderThread?.join(500)
        renderThread = null
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        pendienteRedibujo = true
    }

    // ── Hilo de renderizado ───────────────────────────────────────────────────

    private fun bucleRender() {
        while (corriendo) {
            if (!pendienteRedibujo) { Thread.sleep(20); continue }
            val canvas = try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    holder.lockHardwareCanvas()
                } else {
                    holder.lockCanvas()
                }
            } catch (e: Exception) {
                holder.lockCanvas()
            } ?: continue
            try {
                dibujar(canvas)
                pendienteRedibujo = false
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    private fun dibujar(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f

        canvas.drawRect(0f, 0f, w, h, PAINT_FONDO)

        // ── Cruceta de puntería ───────────────────────────────────────────────
        canvas.drawLine(cx, 0f, cx, h, PAINT_CRUCETA)
        canvas.drawLine(0f, cy, w, cy, PAINT_CRUCETA)
        canvas.drawCircle(cx, cy, 30f, PAINT_CIRCULO_CRUCETA)

        // ── Puntos de plantación de la malla ──────────────────────────────────
        for (punto in puntosCache) {
            // Transformar a píxeles desde coordenadas locales del patrón
            val screenX = localToScreenX(punto.x.toFloat(), cx)
            val screenY = localToScreenY(punto.y.toFloat(), cy)

            if (screenX < -50 || screenX > w + 50 || screenY < -50 || screenY > h + 50) continue

            val tamanio = TAMANIO_CRUZ_M * ZOOM_FIJO

            // Cruz verde
            canvas.drawLine(
                screenX - tamanio.toFloat(), screenY,
                screenX + tamanio.toFloat(), screenY,
                PAINT_CRUZ_OBJETIVO
            )
            canvas.drawLine(
                screenX, screenY - tamanio.toFloat(),
                screenX, screenY + tamanio.toFloat(),
                PAINT_CRUZ_OBJETIVO
            )

            // Círculo de tolerancia
            canvas.drawCircle(screenX, screenY, RADIO_CIRCULO_PX, PAINT_CIRCULO_OBJETIVO)
        }

        // ── Distancia al objetivo (esquina inferior derecha) ──────────────────
        val estado = estadoPlantadoCache
        val distTexto = "%.2f m".format(estado.distanciaAlObjetivo)
        canvas.drawText(distTexto, w - 120f, cy - 20f, PAINT_DISTANCIA)
    }

    private fun localToScreenX(x: Float, cx: Float): Float = x * ZOOM_FIJO + cx
    private fun localToScreenY(y: Float, cy: Float): Float = cy - (y * ZOOM_FIJO)

    // ── API pública ───────────────────────────────────────────────────────────

    fun actualizarDatos(puntos: List<Punto>, estado: EstadoPlantado, matrix: Matrix2D) {
        puntosCache         = puntos
        estadoPlantadoCache = estado
        matrixCache         = Matrix2D(matrix)
        pendienteRedibujo   = true
    }
}
