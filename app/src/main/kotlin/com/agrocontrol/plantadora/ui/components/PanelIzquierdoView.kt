package com.agrocontrol.plantadora.ui.components

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.agrocontrol.plantadora.R
import com.agrocontrol.plantadora.domain.model.*
import kotlin.math.roundToInt

/**
 * Panel Izquierdo: Vista cartográfica cenital de la malla de plantación.
 * Portado desde PanelIzquierdo.cs.
 *
 * Renderiza en un hilo dedicado a ~50 Hz via SurfaceHolder.
 * NUNCA usa android.graphics.Matrix para cálculos de posición UTM (float 32-bit).
 * Usa Matrix2D (Double 64-bit) y solo convierte a Float en el último paso de dibujo.
 *
 * Diseño para 1024×600: este panel ocupa ~420×520 px.
 */
class PanelIzquierdoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr), SurfaceHolder.Callback {

    companion object {
        private const val TAMANIO_CRUZ = 0.3   // metros: semilongitud de cada brazo de la cruz
        private val PAINT_CRUZ_POS = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLUE; style = Paint.Style.STROKE; strokeWidth = 2f
        }
        private val PAINT_CRUZ_NEG = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED; style = Paint.Style.STROKE; strokeWidth = 2f
        }
        private val PAINT_FONDO = Paint().apply { color = Color.WHITE }
        private val PAINT_CRUCETA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.LTGRAY; style = Paint.Style.STROKE; strokeWidth = 1f
        }
    }

    private var renderThread: Thread? = null
    private var corriendo = false
    private val tractorBitmap: Bitmap? by lazy {
        BitmapFactory.decodeResource(resources, R.drawable.tractor)
    }

    // Estado actualizable desde el hilo de UI
    @Volatile private var puntosCache: List<Punto> = emptyList()
    @Volatile private var matrixCache: Matrix2D = Matrix2D()
    @Volatile private var pendienteRedibujo = false

    // Buffers reutilizables para evitar asignaciones en cada frame
    private val brazoH = DoubleArray(4)
    private val brazoV = DoubleArray(4)
    private val brazoHt = DoubleArray(4)
    private val brazoVt = DoubleArray(4)

    // Configuración visual
    var zoom: Int = 32
        set(value) { field = value; pendienteRedibujo = true }

    init {
        holder.addCallback(this)
        setZOrderOnTop(false)
    }

    // ── SurfaceHolder.Callback ────────────────────────────────────────────────

    override fun surfaceCreated(holder: SurfaceHolder) {
        corriendo = true
        pendienteRedibujo = true
        renderThread = Thread({ bucleRender() }, "PanelIzqRender").also { it.start() }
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
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        }
        while (corriendo) {
            if (!pendienteRedibujo || !holder.surface.isValid) {
                Thread.sleep(50)  // ~20 Hz máximo, solo redibuja si hay datos nuevos
                continue
            }
            val canvas = try {
                holder.lockCanvas()
            } catch (_: Exception) {
                null
            } ?: run {
                Thread.sleep(50)
                continue
            }
            try {
                pendienteRedibujo = false
                dibujar(canvas)
            } finally {
                runCatching { holder.unlockCanvasAndPost(canvas) }
            }
            Thread.sleep(50)
        }
    }

    private fun dibujar(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val puntos = puntosCache
        val matrix = matrixCache

        // Fondo blanco
        canvas.drawRect(0f, 0f, w, h, PAINT_FONDO)

        // Cruceta de referencia (cenital)
        canvas.drawLine(w / 2f, 0f, w / 2f, h, PAINT_CRUCETA)
        canvas.drawLine(0f, h / 2f, w, h / 2f, PAINT_CRUCETA)

        // Dibujar malla de puntos de plantación
        for (punto in puntos) {
            // Extremos de la cruz en coordenadas locales del patrón
            brazoH[0] = punto.x - TAMANIO_CRUZ; brazoH[1] = punto.y
            brazoH[2] = punto.x + TAMANIO_CRUZ; brazoH[3] = punto.y
            brazoV[0] = punto.x; brazoV[1] = punto.y - TAMANIO_CRUZ
            brazoV[2] = punto.x; brazoV[3] = punto.y + TAMANIO_CRUZ
            matrix.transform(brazoH, brazoHt, 2)
            matrix.transform(brazoV, brazoVt, 2)

            // Conversión a píxeles de pantalla (doble precisión → float solo aquí)
            val cx = localToScreenX(brazoHt[0].toFloat(), w)
            val cy = localToScreenY(brazoHt[1].toFloat(), h)
            if (cx < 0 || cx > w || cy < 0 || cy > h) continue  // fuera de pantalla

            val paint = if (punto.x >= 0 && punto.y >= 0) PAINT_CRUZ_POS else PAINT_CRUZ_NEG

            canvas.drawLine(
                localToScreenX(brazoHt[0].toFloat(), w), localToScreenY(brazoHt[1].toFloat(), h),
                localToScreenX(brazoHt[2].toFloat(), w), localToScreenY(brazoHt[3].toFloat(), h),
                paint
            )
            canvas.drawLine(
                localToScreenX(brazoVt[0].toFloat(), w), localToScreenY(brazoVt[1].toFloat(), h),
                localToScreenX(brazoVt[2].toFloat(), w), localToScreenY(brazoVt[3].toFloat(), h),
                paint
            )
        }

        // Dibujar tractor centrado (como en PanelIzquierdo.cs: Location 113,93 en 310x455)
        tractorBitmap?.let { bmp ->
            val left = (w - bmp.width) / 2f
            val top = (93f / 455f) * h
            canvas.drawBitmap(bmp, left, top, null)
        }
    }

    // ── Coordenadas locales del patrón → píxeles de pantalla ─────────────────
    // X local: centro del panel es (0,0); positivo = derecha
    // Y local: positivo = arriba (eje matemático), invertido para pantalla

    private fun localToScreenX(x: Float, panelW: Float): Float =
        x * zoom + panelW / 2f

    private fun localToScreenY(y: Float, panelH: Float): Float =
        panelH - (y * zoom + panelH / 2f)

    // ── API pública (llamada desde el hilo de UI/Compose) ────────────────────

    fun actualizarDatos(puntos: List<Punto>, matrix: Matrix2D) {
        puntosCache   = puntos
        matrixCache   = Matrix2D(matrix)
        pendienteRedibujo = true
    }
}
