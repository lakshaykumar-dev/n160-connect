package com.n160connect.app.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TripTrackTest {

    private fun pt(lat: Double, speed: Float = 40f, ele: Double = 100.0, t: Int = 0) =
        RideTrackPoint(lat, 77.0, speed, ele, t)

    @Test
    fun recorderKeepsGpsAndDropsNetworkJitterJumpsAndPoorFixes() {
        val r = TripTrackRecorder()
        r.add(28.0, 77.0, 30f, 0.0, 0, 5f, isGps = true)
        r.add(28.0005, 77.0005, null, 0.0, 1_000, 20f, isGps = false)   // network fix while GPS is fresh
        r.add(28.00001, 77.0, 0f, 0.0, 2_000, 5f, isGps = true)        // 1 m drift
        r.add(29.0, 77.0, 30f, 0.0, 4_000, 5f, isGps = true)           // 111 km jump
        r.add(28.0003, 77.0, 30f, 0.0, 5_000, 75f, isGps = true)       // poor accuracy
        r.add(28.0004, 77.0, 30f, 0.0, 6_000, 5f, isGps = true)
        assertEquals(listOf(28.0, 28.0004), r.snapshot().map { it.lat })
    }

    @Test
    fun recorderUsesNetworkWhenGpsIsLostAndDerivesSpeed() {
        val r = TripTrackRecorder()
        r.add(28.0, 77.0, 30f, 0.0, 0, 5f, isGps = true)
        r.add(28.005, 77.0, null, 0.0, 60_000, 20f, isGps = false)      // ~556 m in 60 s
        assertEquals(33.4f, r.snapshot().last().speedKmh, 0.5f)
    }

    @Test
    fun recorderStaysUnderCapAndSpansWholeRide() {
        val r = TripTrackRecorder(maxPoints = 100)
        repeat(1000) { r.add(28.0 + it * 0.0002, 77.0, 40f, 0.0, it * 2_000L, 5f, isGps = true) }
        val pts = r.snapshot()
        assertTrue(pts.size in 50..100)
        assertEquals(0, pts.first().timeOffsetSec)
        assertEquals(1998, pts.last().timeOffsetSec)
    }

    @Test
    fun encodeDecodeRoundTripsAndSkipsDamagedLines() {
        val pts = listOf(pt(28.123456, t = 1), pt(-12.5, speed = 0f, ele = -3.0, t = 9))
        assertEquals(pts, TripTrack.decode(TripTrack.encode(pts) + "28.1,77.0,4"))
        assertEquals(emptyList<RideTrackPoint>(), TripTrack.decode("NaN,77,1,1,1\n999,77,1,1,1\n"))
    }

    @Test
    fun movingTimeSkipsStopsAndGaps() {
        val pts = listOf(pt(1.0, t = 0), pt(1.1, t = 10), pt(1.1, 0f, t = 20), pt(1.1, 0f, t = 50), pt(1.2, t = 900))
        assertEquals(20L, TripTrack.movingSeconds(pts))
    }

    @Test
    fun climbIgnoresWobbleAndCountsHills() {
        assertEquals(0.0, TripTrack.climbMeters(List(50) { pt(1.0, ele = 100.0 + it % 2 * 3) }), 0.0)
        val hill = List(101) { pt(1.0, ele = 100.0 + it) } + List(101) { pt(1.0, ele = 200.0 - it) }
        assertEquals(100.0, TripTrack.climbMeters(hill), 6.0)
    }

    @Test
    fun gpxEscapesNameAndUsesUtc() {
        val gpx = TripTrack.toGpx("A & B <x>", 0L, listOf(pt(28.5, t = 61)))
        assertTrue(gpx.contains("<name>A &amp; B &lt;x&gt;</name>"))
        assertTrue(gpx.contains("lat=\"28.500000\" lon=\"77.000000\""))
        assertTrue(gpx.contains("<time>1970-01-01T00:01:01Z</time>"))
    }
}
