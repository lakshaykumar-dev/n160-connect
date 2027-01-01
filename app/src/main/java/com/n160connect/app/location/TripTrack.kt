package com.n160connect.app.location

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

fun metersBetween(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val dLat = Math.toRadians(lat2 - lat1)
    val dLng = Math.toRadians(lng2 - lng1)
    val h = sin(dLat / 2).pow(2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
    return 2 * 6_371_000.0 * asin(sqrt(h.coerceIn(0.0, 1.0)))
}

/**
 * Collects the detailed track drawn on the trip map, separate from the 240-point summary kept in
 * the ride list, so the line follows the road on long rides. Not thread safe: main thread only.
 */
class TripTrackRecorder(private val maxPoints: Int = 6000) {
    private val points = ArrayList<RideTrackPoint>()
    private var lastPointMs = 0L
    private var lastGpsMs: Long? = null

    fun clear() {
        points.clear()
        lastPointMs = 0L
        lastGpsMs = null
    }

    fun snapshot(): List<RideTrackPoint> = points.toList()

    /** [speedKmh] is null when the fix carried no speed; it is then worked out from the last point. */
    fun add(
        lat: Double,
        lng: Double,
        speedKmh: Float?,
        elevationM: Double,
        offsetMs: Long,
        accuracyM: Float?,
        isGps: Boolean
    ) {
        if (isGps) {
            lastGpsMs = offsetMs
        } else {
            // Cell/Wi-Fi fixes land tens of metres off the road and zig-zag the line between GPS fixes
            lastGpsMs?.let { if (offsetMs - it < GPS_FRESH_MS) return }
        }
        if (accuracyM != null && accuracyM > MAX_ACCURACY_M) return

        var speed = speedKmh ?: 0f
        points.lastOrNull()?.let { last ->
            val meters = metersBetween(last.lat, last.lng, lat, lng)
            val sec = (offsetMs - lastPointMs) / 1000.0
            if (meters < MIN_MOVE_M && sec < STILL_POINT_EVERY_SEC) return
            if (sec <= 0.0 || meters / sec > MAX_SPEED_MPS) return
            if (speedKmh == null) speed = (meters / sec * 3.6).toFloat()
        }
        if (points.size >= maxPoints) {
            val kept = points.filterIndexed { i, _ -> i % 2 == 0 }
            points.clear()
            points.addAll(kept)
        }
        points.add(RideTrackPoint(lat, lng, speed, elevationM, (offsetMs / 1000L).toInt()))
        lastPointMs = offsetMs
    }

    private companion object {
        const val GPS_FRESH_MS = 30_000L
        const val MAX_ACCURACY_M = 50f
        const val MIN_MOVE_M = 5.0
        const val STILL_POINT_EVERY_SEC = 30.0
        const val MAX_SPEED_MPS = 70.0
    }
}

object TripTrack {
    private const val MOVING_KMH = 3f
    private const val MAX_MOVING_GAP_SEC = 120
    private const val CLIMB_STEP_M = 5.0

    fun encode(points: List<RideTrackPoint>): String = buildString {
        points.forEach { append("${it.lat},${it.lng},${it.speedKmh},${it.elevationM},${it.timeOffsetSec}\n") }
    }

    /** Skips damaged lines, so a half-written file still shows the rest of the trip. */
    fun decode(text: String): List<RideTrackPoint> = text.lineSequence().mapNotNull { line ->
        val f = line.split(',')
        if (f.size != 5) return@mapNotNull null
        RideTrackPoint(
            lat = f[0].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return@mapNotNull null,
            lng = f[1].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return@mapNotNull null,
            speedKmh = f[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null,
            elevationM = f[3].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null,
            timeOffsetSec = f[4].toIntOrNull() ?: return@mapNotNull null
        )
    }.toList()

    /** Seconds spent moving; stops and long GPS gaps are left out. */
    fun movingSeconds(points: List<RideTrackPoint>): Long = points.zipWithNext().sumOf { (a, b) ->
        val dt = b.timeOffsetSec - a.timeOffsetSec
        if (dt in 1..MAX_MOVING_GAP_SEC && maxOf(a.speedKmh, b.speedKmh) >= MOVING_KMH) dt.toLong() else 0L
    }

    /** Metres climbed. GPS height wobbles by a few metres, so average it and count only real steps. */
    fun climbMeters(points: List<RideTrackPoint>): Double {
        // 0.0 means the phone had no height yet
        val raw = points.map { it.elevationM }.filter { it != 0.0 }
        if (raw.size < 2) return 0.0
        val smooth = raw.indices.map { i ->
            raw.subList((i - 2).coerceAtLeast(0), (i + 3).coerceAtMost(raw.size)).average()
        }
        var low = smooth.first()
        var climbed = 0.0
        smooth.forEach { e ->
            if (e < low) {
                low = e
            } else if (e - low >= CLIMB_STEP_M) {
                climbed += e - low
                low = e
            }
        }
        return climbed
    }

    fun toGpx(name: String, startTimeMs: Long, points: List<RideTrackPoint>): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val safeName = name.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<gpx version=\"1.1\" creator=\"N160 Connect\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
            append("<trk><name>$safeName</name><trkseg>\n")
            points.forEach { p ->
                append("<trkpt lat=\"%.6f\" lon=\"%.6f\">".format(Locale.US, p.lat, p.lng))
                if (p.elevationM != 0.0) append("<ele>%.1f</ele>".format(Locale.US, p.elevationM))
                append("<time>${iso.format(Date(startTimeMs + p.timeOffsetSec * 1000L))}</time></trkpt>\n")
            }
            append("</trkseg></trk>\n</gpx>\n")
        }
    }
}
