package com.n160connect.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import com.n160connect.app.location.RideTrackPoint

/**
 * Calm MILO-styled trip replay canvas showing the GPS route polyline and animated rider marker.
 */
class RideRouteCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var points: List<RideTrackPoint> = emptyList()
    private var progress: Float = 1f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F1ECF6")
        style = Paint.Style.FILL
    }
    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DCD2E8")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 10f
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#78619C")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 10f
    }
    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2F8564")
        style = Paint.Style.FILL
    }
    private val dotHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#448C77AD")
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8C77AD")
        style = Paint.Style.FILL
    }
    private val dotBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val emptyTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#807C88")
        textSize = 34f
        textAlign = Paint.Align.CENTER
    }

    fun setRidePoints(newPoints: List<RideTrackPoint>, replayProgress: Float = 1f) {
        points = newPoints
        progress = replayProgress.coerceIn(0f, 1f)
        invalidate()
    }

    fun setProgress(replayProgress: Float) {
        progress = replayProgress.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = 24f * resources.displayMetrics.density
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint)

        if (points.size < 2) {
            canvas.drawText("No GPS route points recorded", w / 2f, h / 2f + 12f, emptyTextPaint)
            return
        }

        val minLat = points.minOf { it.lat }
        val maxLat = points.maxOf { it.lat }
        val minLng = points.minOf { it.lng }
        val maxLng = points.maxOf { it.lng }

        val latSpan = (maxLat - minLat).coerceAtLeast(0.0005)
        val lngSpan = (maxLng - minLng).coerceAtLeast(0.0005)
        val pad = 28f * resources.displayMetrics.density
        val usableW = (w - pad * 2).coerceAtLeast(10f)
        val usableH = (h - pad * 2).coerceAtLeast(10f)

        val scale = minOf(usableW / lngSpan, usableH / latSpan)
        val offsetX = (w - (lngSpan * scale).toFloat()) / 2f
        val offsetY = (h - (latSpan * scale).toFloat()) / 2f

        fun toX(lng: Double): Float = offsetX + ((lng - minLng) * scale).toFloat()
        fun toY(lat: Double): Float = h - offsetY - ((lat - minLat) * scale).toFloat()

        val fullPath = Path()
        points.forEachIndexed { idx, p ->
            if (idx == 0) fullPath.moveTo(toX(p.lng), toY(p.lat))
            else fullPath.lineTo(toX(p.lng), toY(p.lat))
        }
        canvas.drawPath(fullPath, trackBgPaint)

        val maxIdx = ((points.lastIndex) * progress).toInt().coerceIn(0, points.lastIndex)
        val activePath = Path()
        for (i in 0..maxIdx) {
            val p = points[i]
            if (i == 0) activePath.moveTo(toX(p.lng), toY(p.lat))
            else activePath.lineTo(toX(p.lng), toY(p.lat))
        }
        canvas.drawPath(activePath, trackPaint)

        // Start marker
        val start = points.first()
        canvas.drawCircle(toX(start.lng), toY(start.lat), 11f, startPaint)
        canvas.drawCircle(toX(start.lng), toY(start.lat), 11f, dotBorderPaint)

        // Active replay cursor
        val cur = points[maxIdx]
        val cx = toX(cur.lng)
        val cy = toY(cur.lat)
        canvas.drawCircle(cx, cy, 24f, dotHaloPaint)
        canvas.drawCircle(cx, cy, 13f, dotPaint)
        canvas.drawCircle(cx, cy, 13f, dotBorderPaint)
    }
}

/**
 * Rotating MILO-styled compass arrow pointing directly toward the parked Pulsar N160.
 */
class CompassArrowView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var arrowAngleDeg: Float = 0f

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6DFF0")
        style = Paint.Style.FILL
    }
    private val ringStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#C9BADE")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#78619C")
        style = Paint.Style.FILL
    }
    private val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B6A5CE")
        style = Paint.Style.FILL
    }

    fun setRotationAngle(degrees: Float) {
        arrowAngleDeg = degrees
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = (minOf(width, height) / 2f) - 10f

        canvas.drawCircle(cx, cy, r, ringPaint)
        canvas.drawCircle(cx, cy, r, ringStrokePaint)

        canvas.save()
        canvas.rotate(arrowAngleDeg, cx, cy)

        val headPath = Path().apply {
            moveTo(cx, cy - r * 0.62f)
            lineTo(cx - r * 0.28f, cy + r * 0.12f)
            lineTo(cx, cy - r * 0.02f)
            lineTo(cx + r * 0.28f, cy + r * 0.12f)
            close()
        }
        val tailPath = Path().apply {
            moveTo(cx, cy + r * 0.44f)
            lineTo(cx - r * 0.18f, cy + r * 0.10f)
            lineTo(cx, cy - r * 0.02f)
            lineTo(cx + r * 0.18f, cy + r * 0.10f)
            close()
        }
        canvas.drawPath(tailPath, tailPaint)
        canvas.drawPath(headPath, arrowPaint)
        canvas.restore()
    }
}
