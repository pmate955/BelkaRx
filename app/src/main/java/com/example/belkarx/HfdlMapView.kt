package hu.ha8mz.belkarx

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * Live map of the aircraft heard by the HFDL decoder: an offline world map (Natural Earth land,
 * lakes and borders from assets/world_map.bin) in Web Mercator, the HFDL ground stations, and
 * each aircraft's last position with its track. Pinch or double-tap to zoom, drag to pan, tap an
 * aircraft to select it ([onSelectionChanged]). The map repeats east-west.
 */
class HfdlMapView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var traffic: HfdlTraffic? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Called with the newly selected aircraft (null: nothing selected). */
    var onSelectionChanged: ((HfdlTraffic.Aircraft?) -> Unit)? = null

    var selectedKey: String? = null
        private set

    private class Shape(val pts: FloatArray, val minX: Float, val maxX: Float, val minY: Float, val maxY: Float)

    private var land: List<Shape> = emptyList()
    private var lakes: List<Shape> = emptyList()
    private var borders: List<Shape> = emptyList()
    private var mapLoaded = false

    // View: world coordinates 0..1 (x east, y south); the view center and pixels per world unit.
    private var centerX = 0.5f
    private var centerY = 0.36f
    private var scale = 0f
    private var fitPending = true

    private val density = resources.displayMetrics.density
    private val scratch = Path()
    private val planePath = Path()

    private val landPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF26323D.toInt(); style = Paint.Style.FILL }
    private val coastPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3D5161.toInt(); style = Paint.Style.STROKE; strokeWidth = density * 0.8f
    }
    private val lakePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OCEAN; style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF465B6B.toInt(); style = Paint.Style.STROKE; strokeWidth = density * 0.6f
    }
    private val gridPaint = Paint().apply { color = 0xFF16232F.toInt(); strokeWidth = density * 0.7f }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = density * 1.8f; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val planePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = 0xE0101418.toInt(); strokeWidth = density * 1.2f; strokeJoin = Paint.Join.ROUND
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = density * 1.5f
    }
    private val stationPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val haloPaint = Paint(labelPaint).apply {
        color = 0xE00E1A26.toInt(); style = Paint.Style.STROKE; strokeWidth = density * 3f; strokeJoin = Paint.Join.ROUND
    }
    private val stationLabelPaint = Paint(labelPaint).apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 10.5f, resources.displayMetrics) }
    private val stationHaloPaint = Paint(haloPaint).apply { textSize = stationLabelPaint.textSize }

    init {
        // Aircraft symbol pointing north, about 18 dp across.
        val s = density * 1.15f
        val p = floatArrayOf(
            0f, -8f, 1.5f, -3f, 8f, 1f, 8f, 2.6f, 1.5f, 0.6f, 1.1f, 5f, 3.4f, 7f, 3.4f, 8.2f, 0f, 7.2f,
            -3.4f, 8.2f, -3.4f, 7f, -1.1f, 5f, -1.5f, 0.6f, -8f, 2.6f, -8f, 1f, -1.5f, -3f,
        )
        planePath.moveTo(p[0] * s, p[1] * s)
        for (i in 2 until p.size step 2) planePath.lineTo(p[i] * s, p[i + 1] * s)
        planePath.close()
    }

    // ------------------------------------------------------------------------------------------
    // Projection

    private fun worldX(lon: Double) = ((lon + 180.0) / 360.0).toFloat()

    private fun worldY(lat: Double): Float {
        val phi = Math.toRadians(lat.coerceIn(-MAX_LAT, MAX_LAT))
        return ((1.0 - ln(tan(PI / 4 + phi / 2)) / PI) / 2.0).toFloat()
    }

    private fun screenX(wx: Float, copy: Int) = (wx + copy - centerX) * scale + width * 0.5f
    private fun screenY(wy: Float) = (wy - centerY) * scale + height * 0.5f

    private fun minScale() = min(width, height).toFloat().coerceAtLeast(1f)

    /** Range of the east-west copies of the world that are on screen. */
    private fun copies(): IntRange {
        val left = centerX - width * 0.5f / scale
        val right = centerX + width * 0.5f / scale
        return floor(left).toInt()..floor(right).toInt()
    }

    private fun clampView() {
        val minS = minScale()
        scale = scale.coerceIn(minS, minS * MAX_ZOOM)
        centerX -= floor(centerX)
        // Keep the world's top and bottom edges on screen when zoomed in far enough.
        val halfH = height * 0.5f / scale
        centerY = if (halfH * 2 >= 1f) 0.5f else centerY.coerceIn(halfH, 1f - halfH)
    }

    // ------------------------------------------------------------------------------------------
    // Map data

    private fun loadMap() {
        mapLoaded = true
        try {
            val bytes = context.assets.open("world_map.bin").use { it.readBytes() }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (buf.get().toInt() != 'B'.code || buf.get().toInt() != 'L'.code ||
                buf.get().toInt() != 'K'.code || buf.get().toInt() != 'M'.code || buf.int != 1) {
                return
            }
            land = readSection(buf)
            lakes = readSection(buf)
            borders = readSection(buf)
        } catch (e: Exception) {
            Log.e("BelkaRx", "World map not loaded: ${e.message}")
        }
    }

    private fun readSection(buf: ByteBuffer): List<Shape> {
        val count = buf.int
        val out = ArrayList<Shape>(count)
        repeat(count) {
            val n = buf.int
            val pts = FloatArray(2 * n)
            var minX = 1f; var maxX = 0f; var minY = 1f; var maxY = 0f
            for (i in 0 until n) {
                val lon = buf.short * 180.0 / 32767.0
                val lat = buf.short * 90.0 / 32767.0
                val x = worldX(lon)
                val y = worldY(lat)
                pts[2 * i] = x
                pts[2 * i + 1] = y
                minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
            }
            out.add(Shape(pts, minX, maxX, minY, maxY))
        }
        return out
    }

    /** Adds the visible shapes in screen coordinates, leaving out points closer than ~1 px. */
    private fun buildPath(path: Path, shapes: List<Shape>, closed: Boolean, copyRange: IntRange) {
        path.rewind()
        val w = width.toFloat()
        val h = height.toFloat()
        for (copy in copyRange) {
            for (shape in shapes) {
                if (screenX(shape.maxX, copy) < 0f || screenX(shape.minX, copy) > w ||
                    screenY(shape.maxY) < 0f || screenY(shape.minY) > h) continue
                val pts = shape.pts
                var lastX = screenX(pts[0], copy)
                var lastY = screenY(pts[1])
                path.moveTo(lastX, lastY)
                val n = pts.size / 2
                for (i in 1 until n) {
                    val x = screenX(pts[2 * i], copy)
                    val y = screenY(pts[2 * i + 1])
                    if (i < n - 1 && abs(x - lastX) < 1.2f && abs(y - lastY) < 1.2f) continue
                    path.lineTo(x, y)
                    lastX = x
                    lastY = y
                }
                if (closed) path.close()
            }
        }
    }

    // ------------------------------------------------------------------------------------------
    // Drawing

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (fitPending || scale <= 0f) {
            fitPending = false
            fitAll()
        } else {
            clampView()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        if (!mapLoaded) loadMap()
        if (scale <= 0f) fitAll()
        canvas.drawColor(OCEAN)
        val range = copies()

        drawGrid(canvas)
        buildPath(scratch, land, true, range)
        canvas.drawPath(scratch, landPaint)
        canvas.drawPath(scratch, coastPaint)
        buildPath(scratch, lakes, true, range)
        canvas.drawPath(scratch, lakePaint)
        buildPath(scratch, borders, false, range)
        canvas.drawPath(scratch, borderPaint)

        val t = traffic ?: return
        val now = System.currentTimeMillis()
        for (copy in range) drawStations(canvas, t, copy, now)
        for (copy in range) {
            for (ac in t.aircraft.values) drawTrack(canvas, ac, copy, now)
        }
        for (copy in range) {
            for (ac in t.aircraft.values) {
                if (ac.key != selectedKey) drawAircraft(canvas, ac, copy, now)
            }
            t.aircraft[selectedKey]?.let { drawAircraft(canvas, it, copy, now) }  // on top
        }
    }

    private fun drawGrid(canvas: Canvas) {
        val range = copies()
        for (copy in range) {
            var lon = -180.0
            while (lon <= 180.0) {
                val x = screenX(worldX(lon), copy)
                if (x in 0f..width.toFloat()) canvas.drawLine(x, screenY(0f), x, screenY(1f), gridPaint)
                lon += 30.0
            }
        }
        var lat = -60.0
        while (lat <= 60.0) {
            val y = screenY(worldY(lat))
            if (y in 0f..height.toFloat()) canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
            lat += 30.0
        }
    }

    private fun drawStations(canvas: Canvas, t: HfdlTraffic, copy: Int, now: Long) {
        val r = density * 5f
        for (gs in t.stations.values) {
            val x = screenX(worldX(gs.lon), copy)
            val y = screenY(worldY(gs.lat))
            if (x < -100 || x > width + 100 || y < -50 || y > height + 50) continue
            val heard = gs.heardMs > 0 && now - gs.heardMs < STATION_HEARD_MS
            stationPaint.color = if (heard) 0xFF66BB6A.toInt() else 0xFF5F7383.toInt()
            scratch.rewind()
            scratch.moveTo(x, y - r); scratch.lineTo(x + r, y); scratch.lineTo(x, y + r); scratch.lineTo(x - r, y); scratch.close()
            canvas.drawPath(scratch, stationPaint)
            canvas.drawPath(scratch, outlinePaint)
            stationLabelPaint.color = if (heard) 0xFFA5D6A7.toInt() else 0xFF8EA1B0.toInt()
            val tx = x + r + density * 3
            val ty = y + stationLabelPaint.textSize * 0.35f
            canvas.drawText(gs.shortName, tx, ty, stationHaloPaint)
            canvas.drawText(gs.shortName, tx, ty, stationLabelPaint)
        }
    }

    private fun aircraftColor(ac: HfdlTraffic.Aircraft, now: Long): Int = when {
        ac.key == selectedKey -> 0xFF4FC3F7.toInt()
        now - (ac.lastPosition?.timeMs ?: 0L) < FRESH_MS -> 0xFFFFD54F.toInt()
        else -> 0xFF9DAAB6.toInt()
    }

    private fun drawTrack(canvas: Canvas, ac: HfdlTraffic.Aircraft, copy: Int, now: Long) {
        if (ac.track.size < 2) return
        val color = aircraftColor(ac, now)
        trackPaint.color = (color and 0x00FFFFFF) or (if (ac.key == selectedKey) 0xD0000000.toInt() else 0x80000000.toInt())
        scratch.rewind()
        var prevLon = 0.0
        for ((i, p) in ac.track.withIndex()) {
            val x = screenX(worldX(p.lon), copy)
            val y = screenY(worldY(p.lat))
            // Do not draw across the map when a track crosses the 180th meridian.
            if (i == 0 || abs(p.lon - prevLon) > 180.0) scratch.moveTo(x, y) else scratch.lineTo(x, y)
            prevLon = p.lon
        }
        canvas.drawPath(scratch, trackPaint)
    }

    private fun drawAircraft(canvas: Canvas, ac: HfdlTraffic.Aircraft, copy: Int, now: Long) {
        val p = ac.lastPosition ?: return
        val x = screenX(worldX(p.lon), copy)
        val y = screenY(worldY(p.lat))
        if (x < -100 || x > width + 100 || y < -50 || y > height + 50) return
        planePaint.color = aircraftColor(ac, now)
        val heading = ac.heading()
        if (heading != null) {
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(heading)
            canvas.drawPath(planePath, outlinePaint)
            canvas.drawPath(planePath, planePaint)
            canvas.restore()
        } else {
            val r = density * 5f
            canvas.drawCircle(x, y, r, planePaint)
            canvas.drawCircle(x, y, r, outlinePaint)
        }
        if (ac.key == selectedKey) canvas.drawCircle(x, y, density * 14f, ringPaint)
        val tx = x + density * 12
        val ty = y - density * 6
        labelPaint.color = if (ac.key == selectedKey) 0xFFB3E5FC.toInt() else Color.WHITE
        canvas.drawText(ac.label, tx, ty, haloPaint)
        canvas.drawText(ac.label, tx, ty, labelPaint)
    }

    // ------------------------------------------------------------------------------------------
    // View control

    /** Zooms to the aircraft positions (and the ground stations heard), or the whole world. */
    fun fitAll() {
        if (width == 0 || height == 0) {
            fitPending = true
            return
        }
        val t = traffic
        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        var points = 0
        val now = System.currentTimeMillis()
        fun add(lat: Double, lon: Double) {
            val x = worldX(lon); val y = worldY(lat)
            minX = min(minX, x); maxX = max(maxX, x); minY = min(minY, y); maxY = max(maxY, y)
            points++
        }
        if (t != null) {
            for (ac in t.aircraft.values) ac.lastPosition?.let { add(it.lat, it.lon) }
            for (gs in t.stations.values) if (gs.heardMs > 0 && now - gs.heardMs < STATION_HEARD_MS) add(gs.lat, gs.lon)
        }
        if (points == 0) {
            scale = minScale()
            centerX = 0.5f
            centerY = 0.36f
        } else {
            val spanX = max(maxX - minX, 0.02f) * 1.4f
            val spanY = max(maxY - minY, 0.02f) * 1.4f
            scale = min(width / spanX, height / spanY)
            centerX = (minX + maxX) / 2
            centerY = (minY + maxY) / 2
        }
        clampView()
        invalidate()
    }

    fun select(key: String?) {
        if (key == selectedKey) return
        selectedKey = key
        onSelectionChanged?.invoke(key?.let { traffic?.aircraft?.get(it) })
        invalidate()
    }

    private fun zoomAt(factor: Float, fx: Float, fy: Float) {
        val wx = centerX + (fx - width * 0.5f) / scale
        val wy = centerY + (fy - height * 0.5f) / scale
        scale *= factor
        val minS = minScale()
        scale = scale.coerceIn(minS, minS * MAX_ZOOM)
        centerX = wx - (fx - width * 0.5f) / scale
        centerY = wy - (fy - height * 0.5f) / scale
        clampView()
        invalidate()
    }

    private fun nearestAircraft(sx: Float, sy: Float): String? {
        val t = traffic ?: return null
        var best: String? = null
        var bestD = (density * 32f).let { it * it }
        for (copy in copies()) {
            for (ac in t.aircraft.values) {
                val p = ac.lastPosition ?: continue
                val dx = screenX(worldX(p.lon), copy) - sx
                val dy = screenY(worldY(p.lat)) - sy
                val d = dx * dx + dy * dy
                if (d < bestD) {
                    bestD = d
                    best = ac.key
                }
            }
        }
        return best
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            centerX += dx / scale
            centerY += dy / scale
            clampView()
            invalidate()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomAt(2f, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            select(nearestAircraft(e.x, e.y))
            performClick()
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) gestureDetector.onTouchEvent(event)
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    companion object {
        private const val OCEAN = 0xFF0E1A26.toInt()
        private const val MAX_LAT = 85.0511
        private const val MAX_ZOOM = 400f
        /** Positions newer than this are drawn in the bright color. */
        const val FRESH_MS = 20 * 60 * 1000L
        /** A ground station heard (squitter or uplink) within this time is shown as active. */
        const val STATION_HEARD_MS = 15 * 60 * 1000L
    }
}
