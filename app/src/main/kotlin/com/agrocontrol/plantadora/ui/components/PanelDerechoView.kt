package com.agrocontrol.plantadora.ui.components

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.agrocontrol.plantadora.domain.model.EstadoPlantado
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
        private val PAINT_PUNTO_PLANTADO = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.RED; style = Paint.Style.FILL
        }
        private val PAINT_DISTANCIA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = 36f; typeface = Typeface.DEFAULT_BOLD
        }
    }

    private var renderThread: Thread? = null
    private var corriendo = false

    @Volatile private var puntosCache: List<Punto> = emptyList()
    @Volatile private var puntosPlantadosCache: List<Punto> = emptyList()
    @Volatile private var estadoPlantadoCache = EstadoPlantado()
    @Volatile private var matrixCache: Matrix2D = Matrix2D()
    @Volatile private var pendienteRedibujo = false
    private var lastDistUpdateMs = 0L
    private var distTextoCache = "0.00 m"
    private val srcPt = DoubleArray(2)
    private val dstPt = DoubleArray(2)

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
        runCatching {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        }
        while (corriendo) {
            if (!pendienteRedibujo || !holder.surface.isValid) {
                Thread.sleep(50)  // ~20 Hz máximo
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
        val cx = w / 2f
        val cy = h / 2f

        canvas.drawRect(0f, 0f, w, h, PAINT_FONDO)

        // ── Cruceta de puntería ───────────────────────────────────────────────
        canvas.drawLine(cx, 0f, cx, h, PAINT_CRUCETA)
        canvas.drawLine(0f, cy, w, cy, PAINT_CRUCETA)
        canvas.drawCircle(cx, cy, 30f, PAINT_CIRCULO_CRUCETA)

        // ── Puntos de plantación de la malla ──────────────────────────────────
        val matrix = matrixCache
        var distMinPunto = Double.MAX_VALUE
        for (punto in puntosCache) {
            srcPt[0] = punto.x
            srcPt[1] = punto.y
            matrix.transform(srcPt, dstPt, 1)

            val distPunto = kotlin.math.hypot(dstPt[0], dstPt[1])
            if (distPunto < distMinPunto) {
                distMinPunto = distPunto
            }

            // Transformar a píxeles desde coordenadas locales centradas en el tractor
            val screenX = localToScreenX(dstPt[0].toFloat(), cx)
            val screenY = localToScreenY(dstPt[1].toFloat(), cy)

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

        // ── Puntos ya plantados (círculos rojos sobre las coordenadas plantadas) ─
        for (plantado in puntosPlantadosCache) {
            srcPt[0] = plantado.x
            srcPt[1] = plantado.y
            matrix.transform(srcPt, dstPt, 1)
            val px = localToScreenX(dstPt[0].toFloat(), cx)
            val py = localToScreenY(dstPt[1].toFloat(), cy)
            if (px < -50 || px > w + 50 || py < -50 || py > h + 50) continue
            canvas.drawCircle(px, py, 7f, PAINT_PUNTO_PLANTADO)
        }

        // ── Distancia al punto más cercano (actualizada ~4 Hz para legibilidad) ──
        val now = System.currentTimeMillis()
        if (distMinPunto == Double.MAX_VALUE || now - lastDistUpdateMs >= 250L) {
            val distMostrar = if (distMinPunto < Double.MAX_VALUE) distMinPunto else 0.0
            distTextoCache = "%.2f m".format(distMostrar)
            lastDistUpdateMs = now
        }
        canvas.drawText(distTextoCache, w - 120f, cy - 20f, PAINT_DISTANCIA)
    }

    private fun localToScreenX(x: Float, cx: Float): Float = x * ZOOM_FIJO + cx
    private fun localToScreenY(y: Float, cy: Float): Float = cy - (y * ZOOM_FIJO)

    // ── API pública ───────────────────────────────────────────────────────────

    fun actualizarDatos(
        puntos: List<Punto>,
        estado: EstadoPlantado,
        matrix: Matrix2D,
        puntosPlantados: List<Punto> = emptyList()
    ) {
        puntosCache         = puntos
        puntosPlantadosCache = puntosPlantados
        estadoPlantadoCache = estado
        matrixCache         = Matrix2D(matrix)
        pendienteRedibujo   = true
    }
}
