package com.n160connect.app.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.n160connect.app.maintenance.MaintenanceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

data class RideTrackPoint(
    val lat: Double,
    val lng: Double,
    val speedKmh: Float,
    val elevationM: Double,
    val timeOffsetSec: Int
)

data class SavedRide(
    val id: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationSec: Long,
    val distanceKm: Double,
    val avgSpeedKmh: Double,
    val topSpeedKmh: Double,
    val maxElevationM: Double,
    val maxLeanDeg: Int,
    val points: List<RideTrackPoint>,
    val startOdoKm: Double? = null,
    val endOdoKm: Double? = null,
    val fromLocation: String? = null,
    val toLocation: String? = null
)

data class LiveRideState(
    val isRiding: Boolean = false,
    val startTimeMs: Long = 0L,
    val durationSec: Long = 0L,
    val currentSpeedKmh: Int = 0,
    val topSpeedKmh: Int = 0,
    val avgSpeedKmh: Int = 0,
    val distanceKm: Double = 0.0,
    val currentElevationM: Double = 0.0,
    val maxElevationM: Double = 0.0,
    val maxLeanDeg: Int = 0,
    val pointCount: Int = 0
)

/**
 * Automatic engine-ON -> engine-OFF ride logger with GPS speed/elevation,
 * approximate accelerometer lean angle, and offline JSON persistence for Trip Replay.
 */
@SuppressLint("MissingPermission")
class RideTrackerManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "RideTracker"
        private const val PREFS_NAME = "n160connect_ride_history"
        private const val KEY_RIDES_JSON = "saved_rides_v1"
        private const val MAX_SAVED_RIDES = 200
        private const val MAX_POINTS_PER_RIDE = 240
        private const val MIN_POINT_DISTANCE_M = 15f
        private const val MIN_POINT_INTERVAL_MS = 4000L
        // Bike switched on but never ridden (GPS drift only) must not become a trip
        private const val MIN_SAVE_DISTANCE_KM = 0.5
        private const val FAMILY_SMS_INTERVAL_MS = 10 * 60 * 1000L
        private const val SPEED_ALERT_COOLDOWN_MS = 10 * 60 * 1000L
        private const val STOP_ALERT_AFTER_MS = 5 * 60 * 1000L
        private const val STOP_RADIUS_M = 50f                   // staying within this counts as not moving
        private const val STOP_ALERT_MIN_RIDE_M = 500.0         // only after the ride has really started
        private const val FAMILY_UPDATE_MIN_MOVE_M = 100.0      // 10-minute update only if moved this far since the last one
        private const val SPEED_ALERT_READINGS = 3              // GPS fixes over the limit in a row before texting (~6 s)
        private const val MAX_PLAUSIBLE_SPEED_MPS = 70.0        // ~250 km/h; faster jumps between fixes are GPS glitches

        @Volatile
        private var INSTANCE: RideTrackerManager? = null

        fun getInstance(context: Context): RideTrackerManager =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: RideTrackerManager(context.applicationContext).also { INSTANCE = it }
            }
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val _liveState = MutableStateFlow(LiveRideState())
    val liveState: StateFlow<LiveRideState> = _liveState.asStateFlow()

    private val _savedRides = MutableStateFlow<List<SavedRide>>(loadRides())
    val savedRides: StateFlow<List<SavedRide>> = _savedRides.asStateFlow()

    private var isTracking = false
    private var startElapsedMs = 0L
    private var startWallMs = 0L
    private var distanceMeters = 0.0
    private var topSpeedKmh = 0.0
    private var maxElevationM = 0.0
    private var currentElevationM = 0.0
    private var currentSpeedKmh = 0.0
    private var maxLeanDeg = 0
    private var baselineRollDeg: Double? = null
    private var lastLocation: Location? = null
    private var rideStartFix: Location? = null
    private var familyUpdateLastDistanceM = 0.0
    private var lastSpeedAlertMs = 0L
    private var overLimitReadings = 0
    private var stopAnchor: Location? = null
    private var stopAnchorMs = 0L
    private var stopAlertSent = false
    private var lastPointSavedMs = 0L
    private var fixCount = 0
    private val trackPoints = mutableListOf<RideTrackPoint>()
    private val mapTrack = TripTrackRecorder()
    private val mapTrackDir = File(context.filesDir, "trip_tracks")
    private val geocodingInFlight = mutableSetOf<String>()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isTracking) return
            val elapsedSec = ((SystemClock.elapsedRealtime() - startElapsedMs) / 1000L).coerceAtLeast(0L)
            val avg = if (elapsedSec > 2L) (distanceMeters / 1000.0) / (elapsedSec / 3600.0) else 0.0
            _liveState.value = LiveRideState(
                isRiding = true,
                startTimeMs = startWallMs,
                durationSec = elapsedSec,
                currentSpeedKmh = currentSpeedKmh.roundToInt(),
                topSpeedKmh = topSpeedKmh.roundToInt(),
                avgSpeedKmh = avg.roundToInt().coerceAtMost(200),
                distanceKm = distanceMeters / 1000.0,
                currentElevationM = currentElevationM,
                maxElevationM = maxElevationM,
                maxLeanDeg = maxLeanDeg,
                pointCount = trackPoints.size
            )
            checkStopAlert()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            handleNewLocation(location)
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            event ?: return
            if (!isTracking) return
            val gx = event.values[0].toDouble()
            val gy = event.values[1].toDouble()
            val rawRoll = Math.toDegrees(atan2(gx, abs(gy).coerceAtLeast(1.5)))
            val base = baselineRollDeg
            if (base == null) {
                baselineRollDeg = rawRoll
                return
            }
            // Only count lean angle when moving above walking speed to avoid pocket tilt spikes
            if (currentSpeedKmh >= 12.0) {
                val delta = abs(rawRoll - base).roundToInt().coerceIn(0, 55)
                if (delta > maxLeanDeg) {
                    maxLeanDeg = delta
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun startRide() {
        mainHandler.post {
            if (isTracking) return@post
            isTracking = true
            startElapsedMs = SystemClock.elapsedRealtime()
            startWallMs = System.currentTimeMillis()
            distanceMeters = 0.0
            topSpeedKmh = 0.0
            maxElevationM = 0.0
            currentElevationM = 0.0
            currentSpeedKmh = 0.0
            maxLeanDeg = 0
            baselineRollDeg = null
            lastLocation = null
            rideStartFix = getBestQuickLocation()
            familyUpdateLastDistanceM = 0.0
            lastSpeedAlertMs = 0L
            overLimitReadings = 0
            stopAnchor = null
            stopAlertSent = false
            lastPointSavedMs = 0L
            fixCount = 0
            trackPoints.clear()
            mapTrack.clear()

            registerSensorsAndGps()
            tripLog("Trip started | gps=${locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true} " +
                "fine=${granted(Manifest.permission.ACCESS_FINE_LOCATION)} " +
                "allTheTime=${Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)}")
            _liveState.value = LiveRideState(isRiding = true, startTimeMs = startWallMs)
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.post(tickRunnable)
            Log.i(TAG, "Auto ride tracking started")
            sendFamilyLocationSms("started riding Pulsar N160")
            mainHandler.removeCallbacks(familyUpdateRunnable)
            mainHandler.postDelayed(familyUpdateRunnable, FAMILY_SMS_INTERVAL_MS)
        }
    }

    private val familyUpdateRunnable = object : Runnable {
        override fun run() {
            if (!isTracking) return
            // Not moving (stopped, or the stop alert covers it): skip this update
            val movedM = distanceMeters - familyUpdateLastDistanceM
            if (movedM >= FAMILY_UPDATE_MIN_MOVE_M) {
                sendFamilyLocationSms("is riding (%.1f km so far, %.0f km/h)".format(distanceMeters / 1000.0, currentSpeedKmh))
            } else {
                com.n160connect.app.debug.DebugLogRepository.log(
                    com.n160connect.app.debug.DebugCategory.TELEPHONY, "FAMILY_SMS", "10-minute update skipped: GPS moved only %.0f m in 10 min (%d GPS fixes so far)".format(movedM, fixCount)
                )
            }
            familyUpdateLastDistanceM = distanceMeters
            mainHandler.postDelayed(this, FAMILY_SMS_INTERVAL_MS)
        }
    }

    private fun checkSpeedAlert(speedKmh: Double) {
        val limit = com.n160connect.app.data.AppSettings.getInstance(context).familySpeedAlertKmh
        val now = SystemClock.elapsedRealtime()
        if (limit <= 0 || speedKmh <= limit) {
            overLimitReadings = 0
            return
        }
        // One GPS spike must not text the family: wait for a few readings in a row over the limit,
        // then at most once per cooldown so a fast stretch isn't dozens of SMS
        if (++overLimitReadings < SPEED_ALERT_READINGS) return
        if (lastSpeedAlertMs == 0L || now - lastSpeedAlertMs >= SPEED_ALERT_COOLDOWN_MS) {
            lastSpeedAlertMs = now
            sendFamilyLocationSms("is riding at %.0f km/h, over the %d km/h limit".format(speedKmh, limit), alert = true)
        }
    }

    /** Bike still connected but the rider hasn't moved for 5 minutes: maybe a fall or breakdown. */
    private fun checkStopAlert() {
        if (stopAlertSent || stopAnchor == null || distanceMeters < STOP_ALERT_MIN_RIDE_M) return
        if (!com.n160connect.app.data.AppSettings.getInstance(context).isFamilyStopAlertEnabled) return
        if (SystemClock.elapsedRealtime() - stopAnchorMs < STOP_ALERT_AFTER_MS) return
        stopAlertSent = true
        sendFamilyLocationSms("has not moved for 5 minutes and the bike is still on. Please check they are OK", alert = true)
    }

    /**
     * Texts the family phone a Google Maps pin. Ride updates need "SMS my location during rides";
     * speed and stop alerts ([alert] = true) have their own settings.
     */
    private fun sendFamilyLocationSms(what: String, alert: Boolean = false) {
        val settings = com.n160connect.app.data.AppSettings.getInstance(context)
        if (!alert && !settings.isAutoRideStartSmsEnabled) return
        val phone = settings.familyPhone.trim()
        if (phone.isEmpty()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            com.n160connect.app.debug.DebugLogRepository.error("FAMILY_SMS", "SMS permission not granted; location not sent")
            return
        }
        try {
            val loc = getBestQuickLocation()
            val tel = com.n160connect.app.telemetry.PhoneTelemetryManager.getInstance(context).telemetryState.value
            val link = if (loc != null) {
                "https://maps.google.com/?q=%.6f,%.6f".format(java.util.Locale.US, loc.latitude, loc.longitude)
            } else {
                "(GPS warming up)"
            }
            val rider = settings.riderName.trim().ifEmpty { "Rider" }
            val msg = "$rider $what. Battery ${tel.batteryPercent}%. Location: $link"
            val smsManager = context.getSystemService(android.telephony.SmsManager::class.java) ?: return
            smsManager.sendMultipartTextMessage(phone, null, smsManager.divideMessage(msg), null, null)
            com.n160connect.app.debug.DebugLogRepository.log(com.n160connect.app.debug.DebugCategory.TELEPHONY, "FAMILY_SMS", "Sent location SMS: $what")
        } catch (e: Exception) {
            com.n160connect.app.debug.DebugLogRepository.error("FAMILY_SMS", "Location SMS failed", e.message ?: "")
        }
    }

    fun getBestQuickLocation(): Location? {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return lastLocation
        return try {
            lastLocation
                ?: (if (hasFine) locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null)
                ?: locationManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            lastLocation
        }
    }

    fun stopAndSaveRide() {
        mainHandler.post {
            if (!isTracking) return@post
            isTracking = false
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.removeCallbacks(familyUpdateRunnable)

            val endWallMs = System.currentTimeMillis()
            val durationSec = ((SystemClock.elapsedRealtime() - startElapsedMs) / 1000L).coerceAtLeast(0L)
            val distKm = distanceMeters / 1000.0
            val avgSpeed = if (durationSec > 0L) distKm / (durationSec / 3600.0) else 0.0

            if (distKm.isFinite() && distKm >= MIN_SAVE_DISTANCE_KM) {
                val maint = MaintenanceManager.getInstance(context)
                val startOdoKm = maint.status.value.totalOdometerKm
                maint.addDistance(distKm)
                val endOdoKm = maint.status.value.totalOdometerKm
                Log.i(TAG, "Auto-updated ODO after trip: %.1f -> %.1f km (+%.2f km)".format(startOdoKm, endOdoKm, distKm))
                val startPt = trackPoints.firstOrNull()?.let { it.lat to it.lng }
                    ?: rideStartFix?.let { it.latitude to it.longitude }
                // Last GPS fix first: trackPoints is capped and may stop short of where the ride ended
                val endPt = lastLocation?.let { it.latitude to it.longitude }
                    ?: trackPoints.lastOrNull()?.let { it.lat to it.lng }
                    ?: getBestQuickLocation()?.let { it.latitude to it.longitude }
                val rideId = UUID.randomUUID().toString()
                val ride = SavedRide(
                    id = rideId,
                    startTimeMs = startWallMs,
                    endTimeMs = endWallMs,
                    durationSec = durationSec,
                    distanceKm = distKm,
                    avgSpeedKmh = avgSpeed.coerceAtMost(200.0),
                    topSpeedKmh = topSpeedKmh.coerceAtMost(220.0),
                    maxElevationM = maxElevationM,
                    maxLeanDeg = maxLeanDeg,
                    points = trackPoints.toList(),
                    startOdoKm = startOdoKm,
                    endOdoKm = endOdoKm,
                    fromLocation = startPt?.let { formatCoordShort(it.first, it.second) },
                    toLocation = endPt?.let { formatCoordShort(it.first, it.second) }
                )
                val all = listOf(ride) + _savedRides.value
                val updated = all.take(MAX_SAVED_RIDES)
                _savedRides.value = updated
                saveRides(updated)
                saveMapTrack(rideId, mapTrack.snapshot(), droppedIds = all.drop(MAX_SAVED_RIDES).map { it.id })
                if (startPt != null || endPt != null) {
                    resolveRideLocationsAsync(rideId, startPt, endPt)
                }
                Log.i(TAG, "Saved ride: %.2f km, %ds, top %.0f km/h".format(distKm, durationSec, topSpeedKmh))
                tripLog("Trip saved: %.2f km, %d min, %d GPS fixes".format(distKm, durationSec / 60, fixCount))
                sendFamilyLocationSms("finished riding (%.1f km)".format(distKm))
            } else {
                Log.i(TAG, "Discarded ride under %.1f km (%.2f km, %ds)".format(MIN_SAVE_DISTANCE_KM, distKm, durationSec))
                tripLog("Trip not saved: %.2f km is under %.1f km (%d min, %d GPS fixes)".format(
                    distKm, MIN_SAVE_DISTANCE_KM, durationSec / 60, fixCount))
            }

            unregisterSensorsAndGps()
            rideStartFix = null
            _liveState.value = LiveRideState(isRiding = false)
        }
    }

    fun deleteRide(id: String) {
        val updated = _savedRides.value.filterNot { it.id == id }
        _savedRides.value = updated
        saveRides(updated)
        ioScope.launch { mapTrackFile(id).delete() }
    }

    private fun mapTrackFile(rideId: String) = File(mapTrackDir, "$rideId.csv")

    private fun saveMapTrack(rideId: String, points: List<RideTrackPoint>, droppedIds: List<String>) {
        ioScope.launch {
            try {
                droppedIds.forEach { mapTrackFile(it).delete() }
                if (points.size < 2) return@launch
                mapTrackDir.mkdirs()
                mapTrackFile(rideId).writeText(TripTrack.encode(points))
            } catch (e: Exception) {
                // The ride itself is already saved; its map falls back to the summary points
                Log.w(TAG, "Map track not saved: ${e.message}")
            }
        }
    }

    /** Track of the ride in progress. Call on the main thread. */
    fun liveMapTrack(): List<RideTrackPoint> = mapTrack.snapshot()

    /** Detailed track from the phone's storage; older rides only have their summary points. Reads a file. */
    fun loadMapTrack(ride: SavedRide): List<RideTrackPoint> =
        runCatching { TripTrack.decode(mapTrackFile(ride.id).readText()) }.getOrNull()
            ?.takeIf { it.size >= 2 } ?: ride.points

    fun resolveMissingLocationsAsync() {
        val pending = _savedRides.value.filter { r ->
            r.points.isNotEmpty() && (isCoordOrBlank(r.fromLocation) || isCoordOrBlank(r.toLocation))
        }
        pending.take(10).forEach { r ->
            val startPt = r.points.firstOrNull()?.let { it.lat to it.lng }
            val endPt = r.points.lastOrNull()?.let { it.lat to it.lng }
            resolveRideLocationsAsync(r.id, startPt, endPt)
        }
    }

    private fun isCoordOrBlank(label: String?): Boolean {
        if (label.isNullOrBlank()) return true
        return Regex("""^-?\d+\.\d{2,},\s*-?\d+\.\d{2,}$""").matches(label.trim())
    }

    private fun formatCoordShort(lat: Double, lng: Double): String =
        String.format(Locale.US, "%.3f, %.3f", lat, lng)

    private fun resolveRideLocationsAsync(
        rideId: String,
        startPt: Pair<Double, Double>?,
        endPt: Pair<Double, Double>?
    ) {
        synchronized(geocodingInFlight) {
            if (!geocodingInFlight.add(rideId)) return
        }
        ioScope.launch {
            try {
                val fromName = startPt?.let { reverseGeocodeShort(it.first, it.second) }
                val toName = endPt?.let { reverseGeocodeShort(it.first, it.second) }
                if (!fromName.isNullOrBlank() || !toName.isNullOrBlank()) {
                    mainHandler.post {
                        val updated = _savedRides.value.map { r ->
                            if (r.id == rideId) {
                                r.copy(
                                    fromLocation = fromName ?: r.fromLocation,
                                    toLocation = toName ?: r.toLocation
                                )
                            } else r
                        }
                        _savedRides.value = updated
                        saveRides(updated)
                    }
                }
            } finally {
                synchronized(geocodingInFlight) {
                    geocodingInFlight.remove(rideId)
                }
            }
        }
    }

    private fun reverseGeocodeShort(lat: Double, lng: Double): String? {
        return try {
            val geocoder = Geocoder(context, Locale.getDefault())
            val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                var result: List<android.location.Address>? = null
                val latch = java.util.concurrent.CountDownLatch(1)
                geocoder.getFromLocation(lat, lng, 1) { list ->
                    result = list
                    latch.countDown()
                }
                latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
                result
            } else {
                @Suppress("DEPRECATION")
                geocoder.getFromLocation(lat, lng, 1)
            }
            val addr = addresses?.firstOrNull() ?: return null
            val parts = listOfNotNull(
                addr.subLocality?.trim()?.takeIf { it.isNotBlank() },
                addr.thoroughfare?.trim()?.takeIf { it.isNotBlank() && !it.equals(addr.subLocality, ignoreCase = true) },
                addr.locality?.trim()?.takeIf { it.isNotBlank() },
                addr.subAdminArea?.trim()?.takeIf { it.isNotBlank() }
            ).distinct()
            when {
                parts.size >= 2 -> "${parts[0]}, ${parts[1]}"
                parts.size == 1 -> parts[0]
                else -> addr.getAddressLine(0)?.split(',')?.take(2)?.joinToString(",")?.trim()
            }?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun addSampleRideForPreview() {
        val now = System.currentTimeMillis()
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 8)
        cal.set(java.util.Calendar.MINUTE, 42)
        cal.set(java.util.Calendar.SECOND, 0)
        val todayMorningStart = cal.timeInMillis.coerceAtMost(now - 60 * 60 * 1000L)
        val todayMorningEnd = todayMorningStart + 28 * 60 * 1000L

        val yesterdayEnd = now - 24 * 60 * 60 * 1000L
        val yesterdayStart = yesterdayEnd - 31 * 60 * 1000L

        val ptsMorning = listOf(
            RideTrackPoint(19.1197, 72.8464, 24f, 14.0, 0),
            RideTrackPoint(19.1120, 72.8520, 38f, 15.0, 240),
            RideTrackPoint(19.0980, 72.8580, 52f, 18.0, 520),
            RideTrackPoint(19.0840, 72.8630, 44f, 19.0, 960),
            RideTrackPoint(19.0710, 72.8675, 32f, 16.0, 1340),
            RideTrackPoint(19.0653, 72.8687, 0f, 15.0, 1680)
        )
        val ptsEvening = listOf(
            RideTrackPoint(19.0653, 72.8687, 22f, 15.0, 0),
            RideTrackPoint(19.0790, 72.8645, 41f, 18.0, 420),
            RideTrackPoint(19.0960, 72.8565, 58f, 20.0, 960),
            RideTrackPoint(19.1110, 72.8510, 39f, 16.0, 1410),
            RideTrackPoint(19.1197, 72.8464, 0f, 14.0, 1860)
        )
        val samples = listOf(
            SavedRide(
                id = UUID.randomUUID().toString(),
                startTimeMs = todayMorningStart,
                endTimeMs = todayMorningEnd,
                durationSec = 1680L,
                distanceKm = 8.4,
                avgSpeedKmh = 18.0,
                topSpeedKmh = 54.0,
                maxElevationM = 19.0,
                maxLeanDeg = 22,
                points = ptsMorning,
                startOdoKm = 12450.0,
                endOdoKm = 12458.4,
                fromLocation = "Andheri West, Mumbai",
                toLocation = "BKC, Bandra East"
            ),
            SavedRide(
                id = UUID.randomUUID().toString(),
                startTimeMs = yesterdayStart,
                endTimeMs = yesterdayEnd,
                durationSec = 1860L,
                distanceKm = 8.7,
                avgSpeedKmh = 16.8,
                topSpeedKmh = 58.0,
                maxElevationM = 20.0,
                maxLeanDeg = 25,
                points = ptsEvening,
                startOdoKm = 12441.3,
                endOdoKm = 12450.0,
                fromLocation = "BKC, Bandra East",
                toLocation = "Andheri West, Mumbai"
            )
        )
        val updated = (samples + _savedRides.value).take(MAX_SAVED_RIDES)
        _savedRides.value = updated
        saveRides(updated)
    }

    private fun handleNewLocation(loc: Location) {
        if (!isTracking) return
        if (loc.hasAccuracy() && loc.accuracy > 80f) return

        val prev = lastLocation
        fixCount++
        if (prev != null) {
            val deltaM = prev.distanceTo(loc)
            val dtSec = (loc.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1e9
            // Judge a jump by its speed, not a fixed 500 m cap: with the screen off Android can space
            // fixes a minute or more apart, and the old cap threw away every one of those gaps
            if (deltaM >= 1.5f && dtSec > 0.0 && deltaM / dtSec <= MAX_PLAUSIBLE_SPEED_MPS) {
                distanceMeters += deltaM.toDouble()
            }
        }
        lastLocation = loc

        val speedKmh = if (loc.hasSpeed()) {
            (loc.speed * 3.6).coerceIn(0.0, 220.0)
        } else 0.0
        currentSpeedKmh = speedKmh
        if (speedKmh > topSpeedKmh) topSpeedKmh = speedKmh
        checkSpeedAlert(speedKmh)
        val anchor = stopAnchor
        if (anchor == null || anchor.distanceTo(loc) > STOP_RADIUS_M) {
            stopAnchor = loc
            stopAnchorMs = SystemClock.elapsedRealtime()
            stopAlertSent = false
        }

        if (loc.hasAltitude()) {
            currentElevationM = loc.altitude
            if (maxElevationM == 0.0 || loc.altitude > maxElevationM) {
                maxElevationM = loc.altitude
            }
        }

        val nowMs = SystemClock.elapsedRealtime()
        // Time of the fix, not of its arrival: with the screen off Android can deliver several at once
        val fixOffsetMs = loc.elapsedRealtimeNanos / 1_000_000L - startElapsedMs
        if (fixOffsetMs >= 0L) {
            mapTrack.add(
                lat = loc.latitude,
                lng = loc.longitude,
                speedKmh = if (loc.hasSpeed()) speedKmh.toFloat() else null,
                elevationM = currentElevationM,
                offsetMs = fixOffsetMs,
                accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
                isGps = loc.provider == LocationManager.GPS_PROVIDER
            )
        }
        val shouldRecordPoint = trackPoints.isEmpty() ||
            (prev != null && prev.distanceTo(loc) >= MIN_POINT_DISTANCE_M) ||
            (nowMs - lastPointSavedMs) >= MIN_POINT_INTERVAL_MS

        if (shouldRecordPoint) {
            if (trackPoints.size >= MAX_POINTS_PER_RIDE) {
                // ponytail: drop every other point when full so the track spans the whole ride;
                // early points thin out on very long rides, store more points if replay needs it
                val kept = trackPoints.filterIndexed { i, _ -> i % 2 == 0 }
                trackPoints.clear()
                trackPoints.addAll(kept)
            }
            lastPointSavedMs = nowMs
            val offsetSec = ((nowMs - startElapsedMs) / 1000L).toInt().coerceAtLeast(0)
            trackPoints.add(
                RideTrackPoint(
                    lat = loc.latitude,
                    lng = loc.longitude,
                    speedKmh = speedKmh.toFloat(),
                    elevationM = currentElevationM,
                    timeOffsetSec = offsetSec
                )
            )
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun tripLog(summary: String) =
        com.n160connect.app.debug.DebugLogRepository.log(com.n160connect.app.debug.DebugCategory.MAPS, "TRIP", summary)

    private fun registerSensorsAndGps() {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            try {
                if (hasFine && locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                    locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 4f, locationListener, Looper.getMainLooper())
                }
                if (locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                    locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 4000L, 10f, locationListener, Looper.getMainLooper())
                }
            } catch (e: Exception) {
                Log.w(TAG, "GPS updates unavailable: ${e.message}")
            }
        }
        try {
            val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (accel != null) {
                sensorManager?.registerListener(sensorListener, accel, SensorManager.SENSOR_DELAY_NORMAL)
            }
        } catch (_: Exception) {}
    }

    private fun unregisterSensorsAndGps() {
        try { locationManager?.removeUpdates(locationListener) } catch (_: Exception) {}
        try { sensorManager?.unregisterListener(sensorListener) } catch (_: Exception) {}
    }

    private fun saveRides(rides: List<SavedRide>) {
        val arr = JSONArray()
        rides.forEach { r ->
            val ptsArr = JSONArray()
            r.points.forEach { p ->
                ptsArr.put(
                    JSONObject().apply {
                        put("lat", p.lat)
                        put("lng", p.lng)
                        put("s", p.speedKmh.toDouble())
                        put("e", p.elevationM)
                        put("t", p.timeOffsetSec)
                    }
                )
            }
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("start", r.startTimeMs)
                    put("end", r.endTimeMs)
                    put("dur", r.durationSec)
                    put("dist", r.distanceKm)
                    put("avg", r.avgSpeedKmh)
                    put("top", r.topSpeedKmh)
                    put("elev", r.maxElevationM)
                    put("lean", r.maxLeanDeg)
                    r.startOdoKm?.let { put("startOdo", it) }
                    r.endOdoKm?.let { put("endOdo", it) }
                    r.fromLocation?.let { put("fromLoc", it) }
                    r.toLocation?.let { put("toLoc", it) }
                    put("pts", ptsArr)
                }
            )
        }
        prefs.edit().putString(KEY_RIDES_JSON, arr.toString()).apply()
    }

    private fun loadRides(): List<SavedRide> {
        val raw = prefs.getString(KEY_RIDES_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val pArr = o.optJSONArray("pts") ?: JSONArray()
                val pts = List(pArr.length()) { j ->
                    val po = pArr.getJSONObject(j)
                    RideTrackPoint(
                        lat = po.getDouble("lat"),
                        lng = po.getDouble("lng"),
                        speedKmh = po.optDouble("s", 0.0).toFloat(),
                        elevationM = po.optDouble("e", 0.0),
                        timeOffsetSec = po.optInt("t", 0)
                    )
                }
                SavedRide(
                    id = o.getString("id"),
                    startTimeMs = o.optLong("start", 0L),
                    endTimeMs = o.optLong("end", 0L),
                    durationSec = o.optLong("dur", 0L),
                    distanceKm = o.optDouble("dist", 0.0),
                    avgSpeedKmh = o.optDouble("avg", 0.0),
                    topSpeedKmh = o.optDouble("top", 0.0),
                    maxElevationM = o.optDouble("elev", 0.0),
                    maxLeanDeg = o.optInt("lean", 0),
                    points = pts,
                    startOdoKm = if (o.has("startOdo") && !o.isNull("startOdo")) o.optDouble("startOdo") else null,
                    endOdoKm = if (o.has("endOdo") && !o.isNull("endOdo")) o.optDouble("endOdo") else null,
                    fromLocation = o.optString("fromLoc").takeIf { it.isNotBlank() },
                    toLocation = o.optString("toLoc").takeIf { it.isNotBlank() }
                )
            }
        }.getOrDefault(emptyList())
    }
}

fun formatRideDuration(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    val h = s / 3600L
    val m = (s % 3600L) / 60L
    val rem = s % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, rem) else "%02d:%02d".format(m, rem)
}
