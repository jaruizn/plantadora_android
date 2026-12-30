package com.agrocontrol.plantadora.ui.components

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.agrocontrol.plantadora.R
import com.agrocontrol.plantadora.domain.model.*
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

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
        private const val TRACTOR_ZOOM_REF = 32f
        // Centro exacto del cuadro trasero en tractor.png (84×159 px)
        private const val TRACTOR_ANCHOR_X = 42.5f / 84f
        private const val TRACTOR_ANCHOR_Y = 154f / 159f
        private const val EQUATOR_METERS_PER_PX = 156543.03392804097
        private const val WGS84_A = 6378137.0
        private const val WGS84_F = 1.0 / 298.257223563
        private const val WGS84_E2 = WGS84_F * (2.0 - WGS84_F)
        private const val WGS84_EP2 = WGS84_E2 / (1.0 - WGS84_E2)
        private const val UTM_K0 = 0.9996
        private val UTM_E1 = (1.0 - sqrt(1.0 - WGS84_E2)) / (1.0 + sqrt(1.0 - WGS84_E2))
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
        private val PAINT_CRUCETA_MAPA = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(170, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 1.5f
        }
        private val PAINT_BITMAP_MAPA = Paint(Paint.FILTER_BITMAP_FLAG)
        private val PAINT_VELO_MAPA = Paint().apply { color = Color.argb(25, 255, 255, 255) }
        private val PAINT_ATRIB_BG = Paint().apply { color = Color.argb(140, 0, 0, 0) }
        private val PAINT_ATRIB_TEXT = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11f
        }
    }

    private var renderThread: Thread? = null
    private var corriendo = false
    private val tractorBitmap: Bitmap? by lazy {
        val opts = BitmapFactory.Options().apply { inScaled = false }
        BitmapFactory.decodeResource(resources, R.drawable.tractor, opts)
    }
    private val tileProvider by lazy {
        IgnTileProvider(context) { pendienteRedibujo = true }
    }
    private val atribucionCache = HashMap<IgnMapType, String>()

    private data class RenderState(
        val puntos: List<Punto> = emptyList(),
        val matrix: Matrix2D = Matrix2D(),
        val utmX: Double = 0.0,
        val utmY: Double = 0.0,
        val huso: Int = 0,
        val latitud: Double = 0.0,
        val longitud: Double = 0.0,
        val rumbo: Double = 0.0
    )

    // Estado atómico actualizable desde el hilo de UI
    @Volatile private var renderState = RenderState()
    @Volatile private var pendienteRedibujo = false

    // Buffers reutilizables para evitar asignaciones en cada frame
    private val brazoH = DoubleArray(4)
    private val brazoV = DoubleArray(4)
    private val brazoHt = DoubleArray(4)
    private val brazoVt = DoubleArray(4)
    private val tileDestRect = RectF()
    private val tractorDestRect = RectF()
    private val atribBgRect = RectF()

    // Configuración visual
    var zoom: Int = 32
        set(value) { field = value; pendienteRedibujo = true }

    @Volatile var tipoMapaIgn: IgnMapType = IgnMapType.NONE
        set(value) {
            if (field != value) {
                field = value
                pendienteRedibujo = true
            }
        }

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
        val state = renderState
        val puntos = state.puntos
        val matrix = state.matrix

        // Fondo blanco
        canvas.drawRect(0f, 0f, w, h, PAINT_FONDO)

        // Capa opcional de mapa base IGN/IDEE
        val tipoMapa = tipoMapaIgn
        val mapaDibujado = if (tipoMapa.isEnabled) dibujarMapaIgn(canvas, w, h, state, tipoMapa) else false

        // Cruceta de referencia (cenital)
        val paintCruceta = if (mapaDibujado && tipoMapa.darkBackground) PAINT_CRUCETA_MAPA else PAINT_CRUCETA
        canvas.drawLine(w / 2f, 0f, w / 2f, h, paintCruceta)
        canvas.drawLine(0f, h / 2f, w, h / 2f, paintCruceta)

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

        // Dibujar tractor escalado con el zoom, con la cruceta trasera fija en el centro
        tractorBitmap?.let { bmp ->
            val scale = zoom.toFloat() / TRACTOR_ZOOM_REF
            val drawW = bmp.width * scale
            val drawH = bmp.height * scale
            val left = (w / 2f) - (drawW * TRACTOR_ANCHOR_X)
            val top = (h / 2f) - (drawH * TRACTOR_ANCHOR_Y)
            tractorDestRect.set(left, top, left + drawW, top + drawH)
            canvas.drawBitmap(bmp, null, tractorDestRect, PAINT_BITMAP_MAPA)
        }

        if (mapaDibujado) {
            dibujarAtribucionIgn(canvas, h, tipoMapa)
        }
    }

    private fun dibujarMapaIgn(canvas: Canvas, w: Float, h: Float, state: RenderState, tipoMapa: IgnMapType): Boolean {
        val (lat, lon) = if (state.huso in 1..60 && (state.utmX != 0.0 || state.utmY != 0.0)) {
            utmToWgs84(state.utmX, state.utmY, state.huso, state.latitud >= 0.0)
        } else {
            state.latitud to state.longitud
        }
        if (!lat.isFinite() || !lon.isFinite() ||
            lat !in -85.0..85.0 || lon !in -180.0..180.0 || (lat == 0.0 && lon == 0.0)
        ) {
            return false
        }

        val zoomPxPorMetro = zoom.toDouble()
        if (zoomPxPorMetro <= 0.0) return false

        val latRad = Math.toRadians(lat)
        val cosLat = cos(latRad)
        val zoomTile = round(log2(EQUATOR_METERS_PER_PX * cosLat * zoomPxPorMetro))
            .toInt()
            .coerceIn(tipoMapa.minZoom, tipoMapa.maxZoom)

        val n = (1 shl zoomTile).toDouble()
        val xTileFloat = (lon + 180.0) / 360.0 * n
        val yTileFloat = (1.0 - ln(tan(latRad) + 1.0 / cosLat) / PI) / 2.0 * n
        val metersPerTile = (EQUATOR_METERS_PER_PX * cosLat / n) * IgnTileProvider.TILE_SIZE_PX
        val screenPxPerTile = metersPerTile * zoomPxPorMetro

        val halfDiagPx = hypot(w.toDouble(), h.toDouble()) / 2.0
        val halfDiagM = halfDiagPx / zoomPxPorMetro
        val radiusTiles = ceil(halfDiagM / metersPerTile).toInt().coerceIn(0, 3)
        val centerTx = floor(xTileFloat).toInt()
        val centerTy = floor(yTileFloat).toInt()
        val tileHalfDiagPx = screenPxPerTile * 0.71
        val maxDistFromCenter = halfDiagPx + tileHalfDiagPx

        // El rumbo del motor está referido al Norte de cuadrícula UTM; las teselas
        // Web Mercator tienen el Norte geográfico arriba.
        val convergenciaDeg = if (state.huso in 1..60) {
            val lonOrigin = (state.huso - 1) * 6.0 - 180.0 + 3.0
            Math.toDegrees(atan(tan(Math.toRadians(lon - lonOrigin)) * sin(latRad)))
        } else {
            0.0
        }

        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.rotate(-(state.rumbo + convergenciaDeg).toFloat())

        var algunTile = false
        for (ty in (centerTy - radiusTiles)..(centerTy + radiusTiles)) {
            for (tx in (centerTx - radiusTiles)..(centerTx + radiusTiles)) {
                val left = (tx - xTileFloat) * screenPxPerTile
                val top = (ty - yTileFloat) * screenPxPerTile
                val cx = left + screenPxPerTile / 2.0
                val cy = top + screenPxPerTile / 2.0
                if (hypot(cx, cy) > maxDistFromCenter) continue

                val bmp = tileProvider.getTile(tipoMapa, zoomTile, tx, ty) ?: continue
                tileDestRect.set(
                    left.toFloat(),
                    top.toFloat(),
                    (left + screenPxPerTile).toFloat(),
                    (top + screenPxPerTile).toFloat()
                )
                canvas.drawBitmap(bmp, null, tileDestRect, PAINT_BITMAP_MAPA)
                algunTile = true
            }
        }
        canvas.restore()

        if (algunTile && tipoMapa.applyVeil) {
            // Velo blanco sutil para mantener el contraste de la malla sobre la ortofoto
            canvas.drawRect(0f, 0f, w, h, PAINT_VELO_MAPA)
        }
        return algunTile
    }

    private fun dibujarAtribucionIgn(canvas: Canvas, h: Float, tipoMapa: IgnMapType) {
        if (tipoMapa.attributionResId == 0) return
        val atribucionTexto = atribucionCache.getOrPut(tipoMapa) {
            context.getString(tipoMapa.attributionResId)
        }
        val textWidth = PAINT_ATRIB_TEXT.measureText(atribucionTexto)
        val padH = 6f
        val padV = 3f
        val margin = 6f
        val bgBottom = h - margin
        val bgTop = bgBottom - 14f - padV * 2f
        val bgLeft = margin
        val bgRight = bgLeft + textWidth + padH * 2f
        atribBgRect.set(bgLeft, bgTop, bgRight, bgBottom)
        canvas.drawRoundRect(atribBgRect, 4f, 4f, PAINT_ATRIB_BG)
        canvas.drawText(atribucionTexto, bgLeft + padH, bgBottom - padV - 2f, PAINT_ATRIB_TEXT)
    }

    // ── Coordenadas locales del patrón → píxeles de pantalla ─────────────────
    // X local: centro del panel es (0,0); positivo = derecha
    // Y local: positivo = arriba (eje matemático), invertido para pantalla

    private fun localToScreenX(x: Float, panelW: Float): Float =
        x * zoom + panelW / 2f

    private fun localToScreenY(y: Float, panelH: Float): Float =
        panelH - (y * zoom + panelH / 2f)

    /**
     * Convierte UTM (WGS84) a latitud/longitud WGS84 para que la ortofoto quede
     * anclada al mismo punto exacto (extrapolado, compensado y con offset XYZ)
     * que las cruces de plantación.
     */
    private fun utmToWgs84(
        easting: Double,
        northing: Double,
        zone: Int,
        northernHemisphere: Boolean
    ): Pair<Double, Double> {
        val e2 = WGS84_E2
        val e4 = e2 * e2
        val e6 = e4 * e2
        val e1 = UTM_E1
        val e1_2 = e1 * e1
        val e1_3 = e1_2 * e1
        val e1_4 = e1_2 * e1_2

        val x = easting - 500_000.0
        val y = if (northernHemisphere) northing else northing - 10_000_000.0
        val m = y / UTM_K0
        val mu = m / (WGS84_A * (1.0 - e2 / 4.0 - 3.0 * e4 / 64.0 - 5.0 * e6 / 256.0))

        val phi1 = mu +
            (3.0 * e1 / 2.0 - 27.0 * e1_3 / 32.0) * sin(2.0 * mu) +
            (21.0 * e1_2 / 16.0 - 55.0 * e1_4 / 32.0) * sin(4.0 * mu) +
            (151.0 * e1_3 / 96.0) * sin(6.0 * mu) +
            (1097.0 * e1_4 / 512.0) * sin(8.0 * mu)

        val sin1 = sin(phi1)
        val cos1 = cos(phi1)
        val tan1 = tan(phi1)
        val sin1Sq = sin1 * sin1
        val n1 = WGS84_A / sqrt(1.0 - e2 * sin1Sq)
        val t1 = tan1 * tan1
        val t1Sq = t1 * t1
        val c1 = WGS84_EP2 * cos1 * cos1
        val c1Sq = c1 * c1
        val r1 = WGS84_A * (1.0 - e2) / (1.0 - e2 * sin1Sq).pow(1.5)
        val d = x / (n1 * UTM_K0)
        val d2 = d * d
        val d3 = d2 * d
        val d4 = d2 * d2
        val d5 = d4 * d
        val d6 = d4 * d2

        val lat = phi1 - (n1 * tan1 / r1) * (
            d2 / 2.0 -
                (5.0 + 3.0 * t1 + 10.0 * c1 - 4.0 * c1Sq - 9.0 * WGS84_EP2) * d4 / 24.0 +
                (61.0 + 90.0 * t1 + 298.0 * c1 + 45.0 * t1Sq - 252.0 * WGS84_EP2 - 3.0 * c1Sq) * d6 / 720.0
            )
        val lonOrigin = Math.toRadians((zone - 1) * 6.0 - 180.0 + 3.0)
        val lon = lonOrigin + (
            d -
                (1.0 + 2.0 * t1 + c1) * d3 / 6.0 +
                (5.0 - 2.0 * c1 + 28.0 * t1 - 3.0 * c1Sq + 8.0 * WGS84_EP2 + 24.0 * t1Sq) * d5 / 120.0
            ) / cos1

        return Math.toDegrees(lat) to Math.toDegrees(lon)
    }

    // ── API pública (llamada desde el hilo de UI/Compose) ────────────────────

    fun actualizarDatos(
        puntos: List<Punto>,
        matrix: Matrix2D,
        utmX: Double = 0.0,
        utmY: Double = 0.0,
        huso: Int = 0,
        latitud: Double = 0.0,
        longitud: Double = 0.0,
        rumbo: Double = 0.0
    ) {
        renderState = RenderState(
            puntos = puntos,
            matrix = Matrix2D(matrix),
            utmX = utmX,
            utmY = utmY,
            huso = huso,
            latitud = latitud,
            longitud = longitud,
            rumbo = rumbo
        )
        pendienteRedibujo = true
    }
}
