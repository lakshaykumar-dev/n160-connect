package com.pulsarnav.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.pulsarnav.app.R
import com.pulsarnav.app.location.ParkingManager
import com.pulsarnav.app.location.RideTrackerManager
import com.pulsarnav.app.location.SavedRide
import com.pulsarnav.app.maintenance.MaintenanceManager
import com.pulsarnav.app.location.formatRideDuration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clean MILO-styled bottom sheets for:
 *  1) Find My N160 (last parked pin + live compass arrow + distance + Google Maps link)
 *  2) Auto Ride Log & Trip Replay (offline GPS trip history + animated route playback)
 */
object N160CompanionSheets {

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun roundedCard(context: Context, fillHex: String, strokeHex: String, radiusDp: Int = 20): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(context, 1), Color.parseColor(strokeHex))
        }

    /**
     * Ensures BottomSheetDialogs stay completely above the soft keyboard on Android 10-17
     * (including edge-to-edge mode where SOFT_INPUT_ADJUST_RESIZE alone is ignored).
     */
    @Suppress("DEPRECATION")
    fun applyImeSafeSheet(dialog: BottomSheetDialog, contentRoot: View) {
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val baseLeft = contentRoot.paddingLeft
        val baseTop = contentRoot.paddingTop
        val baseRight = contentRoot.paddingRight
        val baseBottom = contentRoot.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(contentRoot) { v, insets ->
            val bottomInset = insets.getInsets(
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.systemBars()
            ).bottom
            v.setPadding(baseLeft, baseTop, baseRight, baseBottom + bottomInset)
            insets
        }
        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let { bs ->
                val behavior = BottomSheetBehavior.from(bs)
                behavior.skipCollapsed = true
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
            }
            ViewCompat.requestApplyInsets(contentRoot)
        }
    }

    private fun createDragHandle(context: Context): View = View(context).apply {
        background = roundedCard(context, "#D8D3E1", "#D8D3E1", 4)
        layoutParams = LinearLayout.LayoutParams(dp(context, 40), dp(context, 4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(context, 14)
        }
    }

    fun formatRideTimeOnlyRange(ride: SavedRide): String {
        val locale = Locale.getDefault()
        val effectiveEndMs = if (ride.endTimeMs > ride.startTimeMs) {
            ride.endTimeMs
        } else {
            ride.startTimeMs + (ride.durationSec.coerceAtLeast(0L) * 1000L)
        }
        val dayKeyFmt = SimpleDateFormat("yyyyMMdd", locale)
        val timeFmt = SimpleDateFormat("h:mm a", locale)
        val startDate = Date(ride.startTimeMs)
        val endDate = Date(effectiveEndMs)
        val sameDay = dayKeyFmt.format(startDate) == dayKeyFmt.format(endDate)
        return if (sameDay) {
            "${timeFmt.format(startDate)} → ${timeFmt.format(endDate)}"
        } else {
            "${timeFmt.format(startDate)} → ${SimpleDateFormat("MMM d", locale).format(endDate)}, ${timeFmt.format(endDate)}"
        }
    }

    private fun formatRideDateTimeRange(ride: SavedRide): String {
        val locale = Locale.getDefault()
        val effectiveEndMs = if (ride.endTimeMs > ride.startTimeMs) {
            ride.endTimeMs
        } else {
            ride.startTimeMs + (ride.durationSec.coerceAtLeast(0L) * 1000L)
        }
        val dayKeyFmt = SimpleDateFormat("yyyyMMdd", locale)
        val dateFmt = SimpleDateFormat("EEE, MMM d", locale)
        val timeFmt = SimpleDateFormat("h:mm a", locale)
        val startDate = Date(ride.startTimeMs)
        val endDate = Date(effectiveEndMs)
        val sameDay = dayKeyFmt.format(startDate) == dayKeyFmt.format(endDate)
        return if (sameDay) {
            "${dateFmt.format(startDate)} · ${timeFmt.format(startDate)} → ${timeFmt.format(endDate)}"
        } else {
            "${dateFmt.format(startDate)} · ${timeFmt.format(startDate)} → ${SimpleDateFormat("MMM d", locale).format(endDate)}, ${timeFmt.format(endDate)}"
        }
    }

    @SuppressLint("MissingPermission")
    fun showFindMyN160Sheet(
        context: Context,
        onPinNow: () -> Unit,
        onFeedback: (String) -> Unit
    ) {
        val parkingManager = ParkingManager.getInstance(context)
        val sheet = BottomSheetDialog(context, R.style.ObsidianBottomSheetDialog)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(context, 22), dp(context, 14), dp(context, 22), dp(context, 26))
        }
        root.addView(createDragHandle(context))

        root.addView(TextView(context).apply {
            text = "FIND MY N160"
            setTextColor(Color.parseColor("#78619C"))
            textSize = 11f
            letterSpacing = 0.08f
            setTypeface(null, Typeface.BOLD)
        })

        val tvAddress = TextView(context).apply {
            text = parkingManager.lastParkedLocation.value?.address ?: "No parked pin saved yet"
            setTextColor(Color.parseColor("#1D1C20"))
            textSize = 19f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(context, 6), 0, dp(context, 2))
        }
        root.addView(tvAddress)

        val tvMeta = TextView(context).apply {
            val saved = parkingManager.lastParkedLocation.value
            text = if (saved != null) {
                val t = SimpleDateFormat("MMM d · h:mm a", Locale.getDefault()).format(Date(saved.timestampMs))
                "Last parked $t"
            } else {
                "Auto-saves when PULSAR1494 disconnects"
            }
            setTextColor(Color.parseColor("#807C88"))
            textSize = 12.5f
            gravity = Gravity.CENTER
        }
        root.addView(tvMeta)

        val compass = CompassArrowView(context)
        root.addView(
            compass,
            LinearLayout.LayoutParams(dp(context, 176), dp(context, 176)).apply {
                topMargin = dp(context, 18)
                bottomMargin = dp(context, 12)
            }
        )

        val tvDistance = TextView(context).apply {
            text = "Calculating distance..."
            setTextColor(Color.parseColor("#1D1C20"))
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(tvDistance)

        val tvBearingHint = TextView(context).apply {
            text = "Turn your phone until the arrow points straight up"
            setTextColor(Color.parseColor("#807C88"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(context, 2), 0, dp(context, 18))
        }
        root.addView(tvBearingHint)

        val btnMaps = MaterialButton(context).apply {
            text = "Walk to N160 in Google Maps"
            isAllCaps = false
            cornerRadius = dp(context, 18)
            setBackgroundColor(Color.parseColor("#8C77AD"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                val navIntent = parkingManager.getWalkingDirectionsIntent()
                    ?: parkingManager.getFallbackWalkingDirectionsIntent()
                if (navIntent != null) {
                    try {
                        context.startActivity(navIntent)
                    } catch (_: Exception) {
                        parkingManager.getFallbackWalkingDirectionsIntent()?.let { fb ->
                            runCatching { context.startActivity(fb) }
                        }
                    }
                    sheet.dismiss()
                } else {
                    onFeedback("No parked location saved yet — tap Pin Current Spot")
                }
            }
        }
        root.addView(btnMaps, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 50)))

        val btnPin = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Pin Current Spot Now"
            isAllCaps = false
            cornerRadius = dp(context, 18)
            setTextColor(Color.parseColor("#78619C"))
            setOnClickListener {
                onPinNow()
                val updated = parkingManager.lastParkedLocation.value
                if (updated != null) {
                    tvAddress.text = updated.address
                    tvMeta.text = "Pinned just now"
                }
            }
        }
        root.addView(
            btnPin,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 48)).apply {
                topMargin = dp(context, 10)
            }
        )

        sheet.setContentView(root)

        // Live compass + distance sensor wiring
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val locManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        var currentLoc: Location? = null
        var headingDeg = 0f

        fun updateCompassUi() {
            val target = parkingManager.lastParkedLocation.value ?: run {
                tvDistance.text = "--"
                return
            }
            val me = currentLoc ?: return
            val targetLoc = Location("bike").apply {
                latitude = target.latitude
                longitude = target.longitude
            }
            val distM = me.distanceTo(targetLoc)
            tvDistance.text = if (distM >= 1000f) "%.2f km".format(distM / 1000f) else "%.0f m".format(distM)
            val bearing = me.bearingTo(targetLoc)
            val relative = ((bearing - headingDeg) + 540f) % 360f - 180f
            compass.setRotationAngle(relative)
        }

        val sensorListener = object : SensorEventListener {
            private val rotMatrix = FloatArray(9)
            private val orient = FloatArray(3)
            override fun onSensorChanged(event: SensorEvent?) {
                event ?: return
                if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
                    SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                    SensorManager.getOrientation(rotMatrix, orient)
                    headingDeg = Math.toDegrees(orient[0].toDouble()).toFloat()
                    updateCompassUi()
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        val locListener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                currentLoc = location
                updateCompassUi()
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }

        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            try {
                currentLoc = locManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: locManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                if (hasFine && locManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                    locManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 1f, locListener, Looper.getMainLooper())
                }
                if (locManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                    locManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 3f, locListener, Looper.getMainLooper())
                }
            } catch (_: Exception) {}
        } else {
            tvDistance.text = "Grant Location"
        }

        val rotSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotSensor != null) {
            sensorManager.registerListener(sensorListener, rotSensor, SensorManager.SENSOR_DELAY_UI)
        }
        updateCompassUi()

        sheet.setOnDismissListener {
            try { sensorManager?.unregisterListener(sensorListener) } catch (_: Exception) {}
            try { locManager?.removeUpdates(locListener) } catch (_: Exception) {}
        }
        sheet.show()
    }

    fun showRideLogSheet(context: Context) {
        val manager = RideTrackerManager.getInstance(context)
        val sheet = BottomSheetDialog(context, R.style.ObsidianBottomSheetDialog)

        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 14), dp(context, 20), dp(context, 28))
        }
        scroll.addView(root)

        fun renderList() {
            root.removeAllViews()
            root.addView(createDragHandle(context))
            val rides = manager.savedRides.value
            val totalKm = rides.sumOf { it.distanceKm }
            val currentOdo = MaintenanceManager.getInstance(context).status.value.totalOdometerKm

            root.addView(TextView(context).apply {
                text = "AUTO RIDE LOG & REPLAY"
                setTextColor(Color.parseColor("#78619C"))
                textSize = 11f
                letterSpacing = 0.08f
                setTypeface(null, Typeface.BOLD)
            })
            root.addView(TextView(context).apply {
                text = "${rides.size} rides · %.1f km recorded".format(totalKm)
                setTextColor(Color.parseColor("#1D1C20"))
                textSize = 20f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(context, 4), 0, dp(context, 2))
            })
            root.addView(TextView(context).apply {
                text = "Current ODO: %.1f km · Auto-updates after each trip".format(currentOdo)
                setTextColor(Color.parseColor("#807C88"))
                textSize = 12f
                setPadding(0, 0, 0, dp(context, 14))
            })

            if (rides.isEmpty()) {
                val emptyBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedCard(context, "#F8F7F5", "#E5E1EC", 20)
                    setPadding(dp(context, 18), dp(context, 20), dp(context, 18), dp(context, 20))
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                emptyBox.addView(TextView(context).apply {
                    text = "No rides recorded yet"
                    setTextColor(Color.parseColor("#1D1C20"))
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                })
                emptyBox.addView(TextView(context).apply {
                    text = "Every time your N160 connects and turns off, PulsarNav saves distance, speed, elevation, lean angle & GPS replay automatically."
                    setTextColor(Color.parseColor("#807C88"))
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(context, 6), 0, dp(context, 14))
                })
                emptyBox.addView(MaterialButton(context).apply {
                    text = "Add Sample Ride to Preview Replay"
                    isAllCaps = false
                    cornerRadius = dp(context, 14)
                    setBackgroundColor(Color.parseColor("#8C77AD"))
                    setTextColor(Color.WHITE)
                    setOnClickListener {
                        manager.addSampleRideForPreview()
                        renderList()
                    }
                })
                root.addView(emptyBox)
            } else {
                rides.forEach { ride ->
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        background = roundedCard(context, "#FFFFFF", "#E5E1EC", 20)
                        setPadding(dp(context, 16), dp(context, 14), dp(context, 16), dp(context, 14))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            sheet.dismiss()
                            showTripReplaySheet(context, ride)
                        }
                    }
                    val dateStr = formatRideDateTimeRange(ride)
                    card.addView(TextView(context).apply {
                        text = dateStr
                        setTextColor(Color.parseColor("#807C88"))
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                    })
                    card.addView(TextView(context).apply {
                        text = "%.2f km · %s".format(ride.distanceKm, formatRideDuration(ride.durationSec))
                        setTextColor(Color.parseColor("#1D1C20"))
                        textSize = 18f
                        setTypeface(null, Typeface.BOLD)
                        setPadding(0, dp(context, 3), 0, dp(context, 3))
                    })
                    if (ride.startOdoKm != null && ride.endOdoKm != null) {
                        card.addView(TextView(context).apply {
                            text = "ODO %.1f → %.1f km".format(ride.startOdoKm, ride.endOdoKm)
                            setTextColor(Color.parseColor("#78619C"))
                            textSize = 12f
                            setTypeface(null, Typeface.BOLD)
                            setPadding(0, 0, 0, dp(context, 3))
                        })
                    }
                    card.addView(TextView(context).apply {
                        text = "Avg %.0f · Top %.0f km/h · Elev %.0fm · Lean %d°".format(
                            ride.avgSpeedKmh, ride.topSpeedKmh, ride.maxElevationM, ride.maxLeanDeg
                        )
                        setTextColor(Color.parseColor("#54505D"))
                        textSize = 12f
                    })
                    card.addView(TextView(context).apply {
                        text = "Tap to replay route →"
                        setTextColor(Color.parseColor("#78619C"))
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                        setPadding(0, dp(context, 6), 0, 0)
                    })
                    root.addView(
                        card,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(context, 10)
                        }
                    )
                }
            }
        }

        renderList()
        sheet.setContentView(scroll)
        applyImeSafeSheet(sheet, scroll)
        sheet.show()
    }

    fun showTripReplaySheet(context: Context, ride: SavedRide) {
        val sheet = BottomSheetDialog(context, R.style.ObsidianBottomSheetDialog)
        val handler = Handler(Looper.getMainLooper())
        var progress = 1f
        var playing = false

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 20), dp(context, 20), dp(context, 26))
        }

        root.addView(TextView(context).apply {
            text = "TRIP REPLAY"
            setTextColor(Color.parseColor("#78619C"))
            textSize = 11f
            letterSpacing = 0.08f
            setTypeface(null, Typeface.BOLD)
        })
        val dateStr = formatRideDateTimeRange(ride)
        root.addView(TextView(context).apply {
            text = "%.2f km · %s".format(ride.distanceKm, formatRideDuration(ride.durationSec))
            setTextColor(Color.parseColor("#1D1C20"))
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(context, 4), 0, 0)
        })
        root.addView(TextView(context).apply {
            text = if (ride.startOdoKm != null && ride.endOdoKm != null) {
                "$dateStr · ODO %.1f → %.1f km".format(ride.startOdoKm, ride.endOdoKm)
            } else {
                dateStr
            }
            setTextColor(Color.parseColor("#807C88"))
            textSize = 12.5f
            setPadding(0, 0, 0, dp(context, if (!ride.fromLocation.isNullOrBlank() || !ride.toLocation.isNullOrBlank()) 4 else 12))
        })
        if (!ride.fromLocation.isNullOrBlank() || !ride.toLocation.isNullOrBlank()) {
            root.addView(TextView(context).apply {
                text = "${ride.fromLocation ?: "Start"} → ${ride.toLocation ?: "End"}"
                setTextColor(Color.parseColor("#1D1C20"))
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, dp(context, 12))
            })
        }

        val canvasView = RideRouteCanvasView(context).apply {
            setRidePoints(ride.points, 1f)
        }
        root.addView(canvasView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 220)))

        val statsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context, 14), 0, dp(context, 14))
        }
        fun addStat(label: String, value: String) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundedCard(context, "#F8F7F5", "#E5E1EC", 16)
                setPadding(dp(context, 6), dp(context, 10), dp(context, 6), dp(context, 10))
            }
            box.addView(TextView(context).apply {
                text = value
                setTextColor(Color.parseColor("#1D1C20"))
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
            })
            box.addView(TextView(context).apply {
                text = label
                setTextColor(Color.parseColor("#807C88"))
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
            })
            statsRow.addView(
                box,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(context, 6)
                }
            )
        }
        addStat("AVG", "%.0f km/h".format(ride.avgSpeedKmh))
        addStat("TOP", "%.0f km/h".format(ride.topSpeedKmh))
        addStat("ELEV", "%.0f m".format(ride.maxElevationM))
        addStat("LEAN", "${ride.maxLeanDeg}°")
        root.addView(statsRow)

        val btnReplay = MaterialButton(context).apply {
            text = if (ride.points.size >= 2) "Play Route Replay" else "Close"
            isAllCaps = false
            cornerRadius = dp(context, 18)
            setBackgroundColor(Color.parseColor("#8C77AD"))
            setTextColor(Color.WHITE)
        }

        val replayRunnable = object : Runnable {
            override fun run() {
                if (!playing) return
                progress += 0.025f
                if (progress >= 1f) {
                    progress = 1f
                    playing = false
                    btnReplay.text = "Replay Again"
                } else {
                    handler.postDelayed(this, 60L)
                }
                canvasView.setProgress(progress)
            }
        }

        btnReplay.setOnClickListener {
            if (ride.points.size < 2) {
                sheet.dismiss()
                return@setOnClickListener
            }
            if (playing) {
                playing = false
                handler.removeCallbacks(replayRunnable)
                btnReplay.text = "Resume Replay"
            } else {
                if (progress >= 1f) progress = 0f
                playing = true
                btnReplay.text = "Pause Replay"
                handler.post(replayRunnable)
            }
        }
        root.addView(btnReplay, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 50)))

        sheet.setOnDismissListener {
            playing = false
            handler.removeCallbacks(replayRunnable)
        }
        sheet.setContentView(root)
        applyImeSafeSheet(sheet, root)
        sheet.show()
    }

    fun showLiveLocationShareSheet(
        context: Context,
        onFeedback: (String) -> Unit
    ) {
        val settings = com.pulsarnav.app.data.AppSettings.getInstance(context)
        val rideTracker = RideTrackerManager.getInstance(context)
        val tel = com.pulsarnav.app.telemetry.PhoneTelemetryManager.getInstance(context).telemetryState.value
        val sheet = BottomSheetDialog(context, R.style.ObsidianBottomSheetDialog)
        val scroll = ScrollView(context).apply {
            isFillViewport = false
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 22), dp(context, 14), dp(context, 22), dp(context, 28))
        }
        scroll.addView(root)
        root.addView(createDragHandle(context))

        root.addView(TextView(context).apply {
            text = "FAMILY LIVE LOCATION"
            setTextColor(Color.parseColor("#78619C"))
            textSize = 11f
            letterSpacing = 0.08f
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(context).apply {
            text = "Share your N160 ride safely"
            setTextColor(Color.parseColor("#1D1C20"))
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        })
        root.addView(TextView(context).apply {
            text = "Use Google Maps for a live moving dot, or share a clickable pin instantly via Email, WhatsApp, or auto SMS."
            setTextColor(Color.parseColor("#807C88"))
            textSize = 12.5f
            setPadding(0, 0, 0, dp(context, 14))
        })

        val etEmail = android.widget.EditText(context).apply {
            hint = "Family email (e.g. mom@gmail.com)"
            setText(settings.familyEmail)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            background = roundedCard(context, "#F8F7F5", "#E5E1EC", 14)
            setTextColor(Color.parseColor("#1D1C20"))
            setHintTextColor(Color.parseColor("#807C88"))
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        }
        root.addView(etEmail, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val etPhone = android.widget.EditText(context).apply {
            hint = "Family phone for SMS (e.g. +9198...)"
            setText(settings.familyPhone)
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            background = roundedCard(context, "#F8F7F5", "#E5E1EC", 14)
            setTextColor(Color.parseColor("#1D1C20"))
            setHintTextColor(Color.parseColor("#807C88"))
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 12))
        }
        root.addView(
            etPhone,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 8)
            }
        )

        fun saveContacts() {
            settings.familyEmail = etEmail.text.toString()
            settings.familyPhone = etPhone.text.toString()
        }

        fun buildShareMessage(): String {
            val loc = rideTracker.getBestQuickLocation()
                ?: ParkingManager.getInstance(context).lastParkedLocation.value?.let {
                    Location("parked").apply {
                        latitude = it.latitude
                        longitude = it.longitude
                    }
                }
            val ride = rideTracker.liveState.value
            val rider = settings.riderName.trim().ifEmpty { "I'm" }
            val status = if (ride.isRiding) "riding my Pulsar N160 (${ride.currentSpeedKmh} km/h)" else "with my Pulsar N160"
            val mapUrl = if (loc != null) {
                "https://maps.google.com/?q=%.6f,%.6f".format(loc.latitude, loc.longitude)
            } else {
                "Location unavailable — please ensure GPS is ON."
            }
            return "$rider $status · Phone Battery ${tel.batteryPercent}% · Signal ${tel.signalBars}/4\nLive pin: $mapUrl"
        }

        // Auto-SMS toggle when engine ON
        val swRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 12), 0, dp(context, 8))
        }
        swRow.addView(TextView(context).apply {
            text = "Auto-SMS family when ride starts"
            setTextColor(Color.parseColor("#1D1C20"))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val swAutoSms = com.google.android.material.materialswitch.MaterialSwitch(context).apply {
            isChecked = settings.isAutoRideStartSmsEnabled
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            trackTintList = android.content.res.ColorStateList(
                states,
                intArrayOf(Color.parseColor("#8C77AD"), Color.parseColor("#E0DAE8"))
            )
            thumbTintList = android.content.res.ColorStateList(
                states,
                intArrayOf(Color.WHITE, Color.parseColor("#78619C"))
            )
            setOnCheckedChangeListener { _, checked ->
                saveContacts()
                settings.isAutoRideStartSmsEnabled = checked
                if (checked && ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                    onFeedback("Grant SMS permission in Account → Telephony Permissions for auto-SMS")
                }
            }
        }
        swRow.addView(swAutoSms)
        root.addView(swRow)

        // Primary: Open Google Find My Device (Find Hub) + copy family email to clipboard for 1-paste sharing
        root.addView(
            MaterialButton(context).apply {
                text = "Open Find My Device & Copy Family Email"
                isAllCaps = false
                cornerRadius = dp(context, 18)
                setBackgroundColor(Color.parseColor("#8C77AD"))
                setTextColor(Color.WHITE)
                setOnClickListener {
                    saveContacts()
                    val email = settings.familyEmail.trim()
                    if (email.isNotEmpty()) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Family Email", email))
                    }
                    val admIntent = context.packageManager.getLaunchIntentForPackage("com.google.android.apps.adm")
                    try {
                        if (admIntent != null) {
                            context.startActivity(admIntent)
                        } else {
                            context.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse("https://www.google.com/android/find/")
                                )
                            )
                        }
                        onFeedback(
                            if (email.isNotEmpty()) "Copied $email — paste in People / Share"
                            else "Open People / Share to add your family email"
                        )
                    } catch (_: Exception) {
                        onFeedback("Could not open Find My Device — try Google Maps below")
                    }
                    sheet.dismiss()
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 48))
        )

        // Secondary: Real 24/7 Google Maps Live Location Sharing
        root.addView(
            MaterialButton(context).apply {
                text = "Open Google Maps Live Sharing"
                isAllCaps = false
                cornerRadius = dp(context, 16)
                setBackgroundColor(Color.parseColor("#F1ECF6"))
                setTextColor(Color.parseColor("#78619C"))
                setOnClickListener {
                    saveContacts()
                    val email = settings.familyEmail.trim()
                    if (email.isNotEmpty()) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Family Email", email))
                    }
                    val gmaps = android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://www.google.com/maps/@?api=1&map_action=map")
                    ).apply { setPackage("com.google.android.apps.maps") }
                    try {
                        context.startActivity(gmaps)
                        onFeedback("In Maps: tap Profile → Location sharing → paste email")
                    } catch (_: Exception) {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse("https://maps.google.com/")
                                )
                            )
                        }
                    }
                    sheet.dismiss()
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 46)).apply {
                topMargin = dp(context, 8)
            }
        )

        // Email + WhatsApp side-by-side
        val rowBtns = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(context, 10), 0, 0)
        }
        rowBtns.addView(
            MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "Email Pin"
                isAllCaps = false
                cornerRadius = dp(context, 16)
                setTextColor(Color.parseColor("#78619C"))
                setOnClickListener {
                    saveContacts()
                    val email = settings.familyEmail
                    val mailIntent = android.content.Intent(android.content.Intent.ACTION_SENDTO).apply {
                        data = android.net.Uri.parse("mailto:")
                        if (email.isNotBlank()) putExtra(android.content.Intent.EXTRA_EMAIL, arrayOf(email))
                        putExtra(android.content.Intent.EXTRA_SUBJECT, "My Pulsar N160 Location")
                        putExtra(android.content.Intent.EXTRA_TEXT, buildShareMessage())
                    }
                    try {
                        context.startActivity(mailIntent)
                    } catch (_: Exception) {
                        onFeedback("No email app found on this phone")
                    }
                }
            },
            LinearLayout.LayoutParams(0, dp(context, 46), 1f).apply { marginEnd = dp(context, 6) }
        )
        rowBtns.addView(
            MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "WhatsApp / Share"
                isAllCaps = false
                cornerRadius = dp(context, 16)
                setTextColor(Color.parseColor("#78619C"))
                setOnClickListener {
                    saveContacts()
                    val msg = buildShareMessage()
                    val waIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_TEXT, msg)
                        setPackage("com.whatsapp")
                    }
                    try {
                        context.startActivity(waIntent)
                    } catch (_: Exception) {
                        val generic = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(android.content.Intent.EXTRA_TEXT, msg)
                        }
                        runCatching { context.startActivity(android.content.Intent.createChooser(generic, "Share N160 Location")) }
                    }
                }
            },
            LinearLayout.LayoutParams(0, dp(context, 46), 1f).apply { marginStart = dp(context, 6) }
        )
        root.addView(rowBtns)

        // Direct SMS pin button
        root.addView(
            MaterialButton(context).apply {
                text = "Send Live Pin via SMS"
                isAllCaps = false
                cornerRadius = dp(context, 16)
                setBackgroundColor(Color.parseColor("#F1ECF6"))
                setTextColor(Color.parseColor("#78619C"))
                setOnClickListener {
                    saveContacts()
                    val phone = settings.familyPhone
                    val smsIntent = android.content.Intent(android.content.Intent.ACTION_SENDTO).apply {
                        data = android.net.Uri.parse("smsto:${android.net.Uri.encode(phone)}")
                        putExtra("sms_body", buildShareMessage())
                    }
                    runCatching { context.startActivity(smsIntent) }
                }
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 46)).apply {
                topMargin = dp(context, 8)
            }
        )

        sheet.setOnDismissListener { saveContacts() }
        sheet.setContentView(scroll)
        applyImeSafeSheet(sheet, scroll)
        sheet.show()
    }
}
