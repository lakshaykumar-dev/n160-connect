package com.n160connect.app.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.n160connect.app.location.LiveRideState
import com.n160connect.app.location.RideTrackPoint
import com.n160connect.app.location.RideTrackerManager
import com.n160connect.app.location.SavedRide
import com.n160connect.app.location.TripTrack
import com.n160connect.app.location.formatRideDuration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Trips on a map: one saved trip with replay, the ride in progress, or every trip in a period.
 * Tracks are read from this phone and never uploaded; only map tiles are downloaded.
 */
class TripMapActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_RIDE_ID = "ride_id"
        private const val EXTRA_LIVE = "live"
        private const val EXTRA_SINCE_MS = "since_ms"
        private const val REPLAY_MS = 12_000L
        private const val REPLAY_FRAME_MS = 50L

        private val TRIP_COLORS = intArrayOf(
            0xFF2563EB.toInt(), 0xFFB91C1C.toInt(), 0xFF15803D.toInt(),
            0xFFEA580C.toInt(), 0xFF0E7490.toInt(), 0xFF78350F.toInt()
        )

        fun rideIntent(context: Context, rideId: String): Intent =
            Intent(context, TripMapActivity::class.java).putExtra(EXTRA_RIDE_ID, rideId)

        fun liveIntent(context: Context): Intent =
            Intent(context, TripMapActivity::class.java).putExtra(EXTRA_LIVE, true)

        fun allIntent(context: Context, sinceMs: Long): Intent =
            Intent(context, TripMapActivity::class.java).putExtra(EXTRA_SINCE_MS, sinceMs)
    }

    private val rides by lazy { RideTrackerManager.getInstance(this) }
    private lateinit var map: TripMapView
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var panel: LinearLayout
    private lateinit var header: LinearLayout

    private var ride: SavedRide? = null
    private var points: List<RideTrackPoint> = emptyList()
    private var replayJob: Job? = null

    private val saveGpx = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/gpx+xml")
    ) { uri ->
        val r = ride ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    // Read again: Android may have rebuilt this screen while the file picker was open
                    val gpx = TripTrack.toGpx(rideName(r), r.startTimeMs, rides.loadMapTrack(r))
                    contentResolver.openOutputStream(uri, "wt")!!.use { it.write(gpx.toByteArray()) }
                }.isSuccess
            }
            toast(if (ok) "GPX file saved" else "Could not save the GPX file")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.parseColor("#F3F2F0")
        window.navigationBarColor = Color.parseColor("#F3F2F0")
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        setContentView(buildScreen())

        val rideId = intent.getStringExtra(EXTRA_RIDE_ID)
        when {
            rideId != null -> {
                val found = rides.savedRides.value.firstOrNull { it.id == rideId }
                if (found == null) finish() else showRide(found)
            }
            intent.getBooleanExtra(EXTRA_LIVE, false) -> showLive()
            else -> showAll(intent.getLongExtra(EXTRA_SINCE_MS, 0L))
        }
    }

    // --- One saved trip -------------------------------------------------------------------------

    private fun showRide(r: SavedRide) {
        ride = r
        title.text = "%.2f km · %s".format(r.distanceKm, formatRideDuration(r.durationSec))
        subtitle.text = rideName(r)
        lifecycleScope.launch {
            points = withContext(Dispatchers.IO) { rides.loadMapTrack(r) }
            if (points.size < 2) {
                panel.addView(text("No GPS route was recorded for this trip.", 13f, "#54505D"))
                return@launch
            }
            map.setTracks(listOf(TripMapView.Track(points)), fit = true)
            header.addView(smallButton("Save GPX") {
                val day = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date(r.startTimeMs))
                runCatching { saveGpx.launch("n160-trip-$day.gpx") }.onFailure { toast("No file picker on this phone") }
            })
            buildRidePanel(r)
        }
    }

    private fun buildRidePanel(r: SavedRide) {
        val moving = TripTrack.movingSeconds(points)
        panel.addView(statsRow(
            "AVG" to "%.0f km/h".format(r.avgSpeedKmh),
            "TOP" to "%.0f km/h".format(r.topSpeedKmh),
            "MOVING" to formatRideDuration(moving.coerceAtMost(r.durationSec)),
            "CLIMB" to "%.0f m".format(TripTrack.climbMeters(points)),
            "LEAN" to "${r.maxLeanDeg}°"
        ))
        panel.addView(speedLegend(), wide(top = 10))

        val times = points.map { it.timeOffsetSec }
        val speedGraph = TripProfileView(this, Color.parseColor("#78619C")).apply {
            setData(times, points.map { it.speedKmh })
            contentDescription = "Speed graph, top %.0f km/h".format(r.topSpeedKmh)
        }
        panel.addView(text("Speed", 11f, "#807C88"), wide(top = 10))
        panel.addView(speedGraph, wide(height = dp(44)))
        // 0.0 means the phone had no height yet: carry the nearest known height instead of a fake drop to sea level
        val firstHeight = points.firstOrNull { it.elevationM != 0.0 }?.elevationM
        val heightGraph = firstHeight?.let { first ->
            var last = first
            val heights = points.map { p -> if (p.elevationM != 0.0) last = p.elevationM; last.toFloat() }
            TripProfileView(this, Color.parseColor("#2F8564")).apply {
                setData(times, heights)
                contentDescription = "Height graph, %.0f to %.0f m".format(heights.min(), heights.max())
            }
        }
        if (heightGraph != null) {
            panel.addView(text("Height", 11f, "#807C88"), wide(top = 6))
            panel.addView(heightGraph, wide(height = dp(36)))
        }

        val readout = text("", 13f, "#1D1C20", bold = true)
        val clock = SimpleDateFormat("h:mm:ss a", Locale.getDefault())
        fun select(i: Int) {
            val p = points[i]
            map.setCursor(i)
            speedGraph.setCursor(i)
            heightGraph?.setCursor(i)
            readout.text = buildString {
                append(clock.format(Date(r.startTimeMs + p.timeOffsetSec * 1000L)))
                append(" · %.0f km/h".format(p.speedKmh))
                if (p.elevationM != 0.0) append(" · %.0f m".format(p.elevationM))
            }
        }

        val play = ImageButton(this)
        fun setPlaying(on: Boolean) {
            play.setImageResource(if (on) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
            play.contentDescription = if (on) "Pause replay" else "Play replay"
        }
        fun stopReplay() {
            replayJob?.cancel()
            replayJob = null
            setPlaying(false)
        }
        val seek = SeekBar(this).apply {
            max = points.lastIndex
            contentDescription = "Position in trip"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, i: Int, fromUser: Boolean) {
                    if (fromUser) stopReplay()
                    select(i)
                }
                override fun onStartTrackingTouch(bar: SeekBar) = stopReplay()
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        play.apply {
            background = rounded("#78619C", null, 21)
            setColorFilter(Color.WHITE)
            setOnClickListener {
                if (replayJob != null) {
                    stopReplay()
                    return@setOnClickListener
                }
                setPlaying(true)
                replayJob = lifecycleScope.launch {
                    val total = (times.last() - times.first()).coerceAtLeast(1)
                    val from = if (seek.progress >= seek.max) 0 else seek.progress
                    var t = times[from].toDouble()
                    var i = from
                    while (i < points.lastIndex) {
                        // Follows ride time, so stops and slow stretches look slow
                        t += total.toDouble() * REPLAY_FRAME_MS / REPLAY_MS
                        while (i < points.lastIndex && times[i + 1] <= t) i++
                        seek.progress = i
                        delay(REPLAY_FRAME_MS)
                    }
                    stopReplay()
                }
            }
        }
        setPlaying(false)

        panel.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(play, LinearLayout.LayoutParams(dp(42), dp(42)))
            addView(LinearLayout(this@TripMapActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(readout, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(16) })
                addView(seek, LinearLayout.LayoutParams(-1, dp(32)))
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }, wide(top = 10))

        map.onTrackTapped = { _, i ->
            stopReplay()
            seek.progress = i
            select(i)
        }
        select(0)
    }

    // --- Ride in progress -----------------------------------------------------------------------

    private fun showLive() {
        title.text = "Live ride"
        val stats = FrameLayout(this)
        panel.addView(stats, wide())
        panel.addView(speedLegend(), wide(top = 10))
        map.follow = true
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                rides.liveState.collect { showLiveState(it, stats) }
            }
        }
    }

    private fun showLiveState(s: LiveRideState, stats: FrameLayout) {
        if (!s.isRiding) {
            // Keep the last track on screen when the ride ends
            subtitle.text = if (map.hasTrack) "Ride ended. Find it in Trips" else "No ride in progress"
            return
        }
        val track = rides.liveMapTrack()
        subtitle.text = if (track.isEmpty()) "Waiting for GPS" else "Recording on this phone only"
        map.setTracks(listOf(TripMapView.Track(track)), fit = false)
        stats.removeAllViews()
        stats.addView(statsRow(
            "SPEED" to "${s.currentSpeedKmh} km/h",
            "DISTANCE" to "%.1f km".format(s.distanceKm),
            "TIME" to formatRideDuration(s.durationSec),
            "TOP" to "${s.topSpeedKmh} km/h"
        ))
    }

    // --- Every trip in a period -----------------------------------------------------------------

    private fun showAll(sinceMs: Long) {
        // Trips can be deleted or finished while this is open, so redraw from the live list
        title.text = "All trips"
        val hint = text("", 13f, "#54505D")
        panel.addView(hint)
        var first = true
        lifecycleScope.launch {
            rides.savedRides.collect { saved ->
                // ponytail: uses the 240-point summaries so 200 trips open at once without reading 200 files
                val shown = saved.filter { it.startTimeMs >= sinceMs && it.points.size >= 2 }
                subtitle.text = "${shown.size} trip${if (shown.size == 1) "" else "s"} · %.1f km"
                    .format(shown.sumOf { it.distanceKm })
                hint.text = if (shown.isEmpty()) "No trips with a GPS route in this period." else "Tap a line to open that trip."
                map.setTracks(
                    shown.mapIndexed { i, r -> TripMapView.Track(r.points, TRIP_COLORS[i % TRIP_COLORS.size]) },
                    fit = first
                )
                first = false
                map.onTrackTapped = { t, _ -> startActivity(rideIntent(this@TripMapActivity, shown[t].id)) }
            }
        }
    }

    // --- Views ----------------------------------------------------------------------------------

    private fun buildScreen(): View {
        title = text("", 18f, "#1D1C20", bold = true)
        subtitle = text("", 12f, "#54505D").apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(ImageButton(this@TripMapActivity).apply {
                background = rounded("#FFFFFF", "#E5E1EC", 14)
                setImageResource(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
                setColorFilter(Color.parseColor("#1D1C20"))
                contentDescription = "Back"
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(dp(42), dp(42)))
            addView(LinearLayout(this@TripMapActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
                addView(title)
                addView(subtitle)
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }

        map = TripMapView(this).apply { contentDescription = "Trip map" }
        val live = intent.getBooleanExtra(EXTRA_LIVE, false)
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(mapButton("+", "Zoom in") { map.zoomBy(1.0) })
            addView(mapButton("−", "Zoom out") { map.zoomBy(-1.0) })
            addView(mapButton("◎", if (live) "Follow my bike" else "Show whole route") {
                if (live) map.follow = true else map.fitTracks()
            })
        }
        val mapFrame = FrameLayout(this).apply {
            addView(map, FrameLayout.LayoutParams(-1, -1))
            addView(controls, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.TOP).apply {
                setMargins(0, dp(10), dp(10), 0)
            })
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F3F2F0"))
            addView(header, wide())
            addView(mapFrame, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(panel, wide())
            ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    private fun rideName(r: SavedRide): String {
        val day = SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(r.startTimeMs))
        val whenText = "$day, ${N160CompanionSheets.formatRideTimeOnlyRange(r)}"
        return if (r.fromLocation.isNullOrBlank() && r.toLocation.isNullOrBlank()) whenText
        else "$whenText · ${r.fromLocation ?: "Start"} → ${r.toLocation ?: "End"}"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun wide(height: Int = ViewGroup.LayoutParams.WRAP_CONTENT, top: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height).apply { topMargin = dp(top) }

    private fun rounded(fill: String, stroke: String?, radiusDp: Int) = GradientDrawable().apply {
        cornerRadius = dp(radiusDp).toFloat()
        setColor(Color.parseColor(fill))
        if (stroke != null) setStroke(dp(1), Color.parseColor(stroke))
    }

    private fun text(value: String, sizeSp: Float, color: String, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(Color.parseColor(color))
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    private fun mapButton(label: String, description: String, onClick: () -> Unit) =
        text(label, 20f, "#1D1C20").apply {
            gravity = Gravity.CENTER
            background = rounded("#FFFFFF", "#C9C5D0", 12)
            contentDescription = description
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { bottomMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun smallButton(label: String, onClick: () -> Unit) = MaterialButton(this).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        cornerRadius = dp(12)
        backgroundTintList = ColorStateList.valueOf(Color.parseColor("#F1ECF6"))
        setTextColor(Color.parseColor("#5E4A80"))
        setOnClickListener { onClick() }
    }

    private fun statsRow(vararg stats: Pair<String, String>) = LinearLayout(this).apply {
        stats.forEach { (label, value) ->
            addView(LinearLayout(this@TripMapActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(value, 14f, "#1D1C20", bold = true).apply { maxLines = 1 })
                addView(text(label, 10f, "#6B6674"))
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    private fun speedLegend(): TextView {
        val line = SpannableStringBuilder("km/h")
        var from = 0
        TripMapView.SPEED_COLORS.forEach { (limit, color) ->
            line.append("   ")
            val start = line.length
            line.append("■")
            line.setSpan(ForegroundColorSpan(color), start, line.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            line.append(if (limit == Float.MAX_VALUE) " $from+" else " $from–${limit.toInt()}")
            from = limit.toInt()
        }
        return text("", 11f, "#54505D").apply { text = line }
    }
}
