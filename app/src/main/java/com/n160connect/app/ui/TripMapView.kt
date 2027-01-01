package com.n160connect.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.n160connect.app.location.RideTrackPoint
import com.n160connect.app.wifi.OsmTileCache
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.tan

/** Web-Mercator position as a 0..1 fraction of the world map. */
internal fun mercatorX(lng: Double): Double = (lng + 180.0) / 360.0

internal fun mercatorY(lat: Double): Double {
    val r = Math.toRadians(lat.coerceIn(-85.05, 85.05))
    return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0
}

/**
 * OpenStreetMap view for trips: pan, pinch, double-tap zoom, one or more tracks.
 * It only downloads map tiles (through the app's existing tile cache); tracks are drawn on the phone.
 */
class TripMapView(context: Context) : View(context) {

    /** [color] null draws the track in speed colours. */
    class Track(val points: List<RideTrackPoint>, val color: Int? = null) {
        internal val xs = DoubleArray(points.size) { mercatorX(points[it].lng) }
        internal val ys = DoubleArray(points.size) { mercatorY(points[it].lat) }
    }

    companion object {
        private const val MIN_ZOOM = 2.0
        private const val MAX_ZOOM = 18.0
        private const val FOLLOW_ZOOM = 16.0
        private const val BACKGROUND = 0xFFE8E6E1.toInt()

        /** Upper speed limit (km/h) to line colour. */
        val SPEED_COLORS = listOf(
            20f to 0xFF2563EB.toInt(),
            40f to 0xFF15803D.toInt(),
            60f to 0xFFCA8A04.toInt(),
            80f to 0xFFEA580C.toInt(),
            Float.MAX_VALUE to 0xFFB91C1C.toInt()
        )

        fun speedColor(kmh: Float): Int = SPEED_COLORS.first { kmh < it.first }.second

        @Volatile
        private var tileCache: OsmTileCache? = null

        // Shared by every trip map; a tall phone shows up to ~60 tiles, so the default 48 would thrash
        private fun tiles(context: Context): OsmTileCache = tileCache ?: synchronized(this) {
            tileCache ?: OsmTileCache(context.applicationContext, ramTiles = 128).also { tileCache = it }
        }
    }

    /** Called with the track and point index nearest to a tap. */
    var onTrackTapped: ((track: Int, point: Int) -> Unit)? = null

    /** While true the map keeps the last point of the first track centred. Dragging turns it off. */
    var follow = false
        set(value) {
            field = value
            if (value) {
                zoom = zoom.coerceAtLeast(FOLLOW_ZOOM)
                centerOnHead()
            }
        }

    private val density = resources.displayMetrics.density
    private val tilePx = 256.0 * (density / 1.5).coerceAtLeast(1.0)
    private var tracks: List<Track> = emptyList()
    private var cursorIndex: Int? = null
    private var centerX = mercatorX(78.96)   // India until there is a track to show
    private var centerY = mercatorY(22.59)
    private var zoom = 4.0
    private var fitPending = false

    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val creditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1D1C20")
        textSize = 10f * density
    }
    private val tileRect = RectF()
    private val path = Path()

    private val worldPx: Double get() = tilePx * 2.0.pow(zoom)
    private fun sx(x: Double): Float = ((x - centerX) * worldPx + width / 2.0).toFloat()
    private fun sy(y: Double): Float = ((y - centerY) * worldPx + height / 2.0).toFloat()

    fun setTracks(newTracks: List<Track>, fit: Boolean) {
        tracks = newTracks
        if (fit) fitTracks() else if (follow) centerOnHead()
        invalidate()
    }

    val hasTrack: Boolean get() = tracks.any { it.points.isNotEmpty() }

    fun setCursor(index: Int?) {
        cursorIndex = index
        invalidate()
    }

    fun fitTracks() {
        if (width == 0 || height == 0) {
            fitPending = true
            return
        }
        fitPending = false
        val used = tracks.filter { it.points.isNotEmpty() }
        if (used.isEmpty()) return
        val minX = used.minOf { it.xs.min() }
        val maxX = used.maxOf { it.xs.max() }
        val minY = used.minOf { it.ys.min() }
        val maxY = used.maxOf { it.ys.max() }
        centerX = (minX + maxX) / 2
        centerY = (minY + maxY) / 2
        val pad = 36 * density
        val w = (width - 2 * pad).coerceAtLeast(1f) / (maxX - minX).coerceAtLeast(1e-9)
        val h = (height - 2 * pad).coerceAtLeast(1f) / (maxY - minY).coerceAtLeast(1e-9)
        zoom = log2(minOf(w, h) / tilePx).coerceIn(MIN_ZOOM, 17.0)
        invalidate()
    }

    fun zoomBy(steps: Double) = zoomAt(steps, width / 2f, height / 2f)

    private fun zoomAt(steps: Double, focusX: Float, focusY: Float) {
        // While following, keep the bike in the middle instead of the fingers
        val dx = if (follow) 0.0 else focusX - width / 2.0
        val dy = if (follow) 0.0 else focusY - height / 2.0
        val before = worldPx
        zoom = (zoom + steps).coerceIn(MIN_ZOOM, MAX_ZOOM)
        centerX += dx / before - dx / worldPx
        centerY += dy / before - dy / worldPx
        clampCenter()
    }

    private fun clampCenter() {
        centerX = centerX.coerceIn(0.0, 1.0)
        centerY = centerY.coerceIn(0.0, 1.0)
        invalidate()
    }

    private fun centerOnHead() {
        val t = tracks.firstOrNull() ?: return
        if (t.points.isEmpty()) return
        centerX = t.xs.last()
        centerY = t.ys.last()
        invalidate()
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaler.isInProgress) return true
            follow = false
            centerX += dx / worldPx
            centerY += dy / worldPx
            clampCenter()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomAt(1.0, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            reportTap(e.x, e.y)
            return true
        }
    })

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (d.scaleFactor > 0f) zoomAt(log2(d.scaleFactor.toDouble()), d.focusX, d.focusY)
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility") // zoom and recentre also have their own buttons
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    private fun reportTap(x: Float, y: Float) {
        val callback = onTrackTapped ?: return
        var best = 28f * density
        var hit: Pair<Int, Int>? = null
        tracks.forEachIndexed { ti, t ->
            for (i in t.points.indices) {
                val x1 = sx(t.xs[i])
                val y1 = sy(t.ys[i])
                val j = (i + 1).coerceAtMost(t.points.lastIndex)
                val vx = sx(t.xs[j]) - x1
                val vy = sy(t.ys[j]) - y1
                val lenSq = vx * vx + vy * vy
                // Measure to the line, not just its points: older trips have points far apart
                val f = if (lenSq > 0f) (((x - x1) * vx + (y - y1) * vy) / lenSq).coerceIn(0f, 1f) else 0f
                val d = hypot(x - x1 - f * vx, y - y1 - f * vy)
                if (d < best) {
                    best = d
                    hit = ti to (if (f > 0.5f) j else i)
                }
            }
        }
        hit?.let { callback(it.first, it.second) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (fitPending) fitTracks()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(BACKGROUND)
        drawTiles(canvas)
        tracks.forEach { drawTrack(canvas, it) }
        if (tracks.size == 1) drawMarkers(canvas, tracks[0])
        drawCredit(canvas)
    }

    private fun drawTiles(canvas: Canvas) {
        val z = floor(zoom).toInt()
        val size = tilePx * 2.0.pow(zoom - z)
        val left = centerX * worldPx - width / 2.0
        val top = centerY * worldPx - height / 2.0
        val cache = tiles(context)
        for (ty in floor(top / size).toInt()..floor((top + height) / size).toInt()) {
            for (tx in floor(left / size).toInt()..floor((left + width) / size).toInt()) {
                val bmp = cache.getOrRequestTile(z, tx, ty) { postInvalidate() } ?: continue
                val x = (tx * size - left).toFloat()
                val y = (ty * size - top).toFloat()
                tileRect.set(x, y, ceil(x + size).toFloat(), ceil(y + size).toFloat())
                canvas.drawBitmap(bmp, null, tileRect, tilePaint)
            }
        }
    }

    private fun drawTrack(canvas: Canvas, t: Track) {
        if (t.points.size < 2) return
        path.rewind()
        path.moveTo(sx(t.xs[0]), sy(t.ys[0]))
        for (i in 1..t.points.lastIndex) path.lineTo(sx(t.xs[i]), sy(t.ys[i]))
        linePaint.color = Color.WHITE
        linePaint.strokeWidth = 7f * density
        canvas.drawPath(path, linePaint)
        linePaint.strokeWidth = 4f * density
        if (t.color != null) {
            linePaint.color = t.color
            canvas.drawPath(path, linePaint)
            return
        }
        var px = sx(t.xs[0])
        var py = sy(t.ys[0])
        for (i in 1..t.points.lastIndex) {
            val x = sx(t.xs[i])
            val y = sy(t.ys[i])
            // Zoomed out, many points share a pixel; skip them
            if (i < t.points.lastIndex && hypot(x - px, y - py) < 2f * density) continue
            linePaint.color = speedColor(t.points[i].speedKmh)
            canvas.drawLine(px, py, x, y, linePaint)
            px = x
            py = y
        }
    }

    private fun drawMarkers(canvas: Canvas, t: Track) {
        if (t.points.isEmpty()) return
        dot(canvas, t, 0, Color.parseColor("#2F8564"), 6f)
        dot(canvas, t, t.points.lastIndex, Color.parseColor("#1D1C20"), 6f)
        cursorIndex?.takeIf { it in t.points.indices }?.let { dot(canvas, t, it, Color.parseColor("#78619C"), 9f) }
    }

    private fun dot(canvas: Canvas, t: Track, i: Int, color: Int, radiusDp: Float) {
        fillPaint.color = Color.WHITE
        canvas.drawCircle(sx(t.xs[i]), sy(t.ys[i]), (radiusDp + 2.5f) * density, fillPaint)
        fillPaint.color = color
        canvas.drawCircle(sx(t.xs[i]), sy(t.ys[i]), radiusDp * density, fillPaint)
    }

    private fun drawCredit(canvas: Canvas) {
        val text = "© OpenStreetMap contributors"
        val w = creditPaint.measureText(text)
        fillPaint.color = 0xCCFFFFFF.toInt()
        canvas.drawRect(0f, height - 16f * density, w + 10 * density, height.toFloat(), fillPaint)
        canvas.drawText(text, 5 * density, height - 4.5f * density, creditPaint)
    }
}

/** Small line graph over ride time with a cursor at the replay position. */
class TripProfileView(context: Context, private val lineColor: Int) : View(context) {
    private var times: List<Int> = emptyList()
    private var values: List<Float> = emptyList()
    private var cursorIndex = -1
    private val density = resources.displayMetrics.density
    private val path = Path()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = lineColor
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.75f * density
    }
    private val cursor = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1D1C20")
        strokeWidth = density
    }

    fun setData(newTimes: List<Int>, newValues: List<Float>) {
        times = newTimes
        values = newValues
        invalidate()
    }

    fun setCursor(index: Int) {
        cursorIndex = index
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (values.size < 2) return
        val span = (times.last() - times.first()).coerceAtLeast(1).toFloat()
        val min = values.min()
        val range = (values.max() - min).coerceAtLeast(1f)
        val pad = 4 * density
        fun x(i: Int) = (times[i] - times.first()) / span * width
        fun y(i: Int) = height - pad - (values[i] - min) / range * (height - 2 * pad)
        path.rewind()
        path.moveTo(x(0), y(0))
        for (i in 1..values.lastIndex) path.lineTo(x(i), y(i))
        canvas.drawPath(path, line)
        if (cursorIndex in values.indices) {
            canvas.drawLine(x(cursorIndex), 0f, x(cursorIndex), height.toFloat(), cursor)
            canvas.drawCircle(x(cursorIndex), y(cursorIndex), 3.5f * density, cursor)
        }
    }
}
