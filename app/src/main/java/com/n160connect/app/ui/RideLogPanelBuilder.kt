package com.n160connect.app.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.n160connect.app.location.RideTrackerManager
import com.n160connect.app.location.SavedRide
import com.n160connect.app.location.formatRideDuration
import com.n160connect.app.maintenance.MaintenanceManager
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Reusable MILO-styled Trips / Ride Logs screen used both by the
 * second bottom-navigation tab (`Trips`) and by [RideLogActivity].
 */
object RideLogPanelBuilder {

    private enum class RideFilter(val label: String) {
        ALL("All Rides"),
        TODAY("Today"),
        WEEK("This Week")
    }

    fun build(
        activity: ComponentActivity,
        showBackButton: Boolean,
        onBack: (() -> Unit)? = null
    ): View {
        val rideManager = RideTrackerManager.getInstance(activity)
        val maintenanceManager = MaintenanceManager.getInstance(activity)

        fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

        fun roundedBg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 20): GradientDrawable =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(radiusDp).toFloat()
                setColor(Color.parseColor(fillHex))
                if (strokeHex != null) {
                    setStroke(dp(1), Color.parseColor(strokeHex))
                }
            }

        fun formatCompactDuration(seconds: Long): String {
            val totalMin = (seconds.coerceAtLeast(0L) / 60L)
            val h = totalMin / 60L
            val m = totalMin % 60L
            return if (h > 0L) "${h}h ${m}m" else "${m}m"
        }

        val rootContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F3F2F0"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(if (showBackButton) 14 else 16), dp(16), dp(12))
        }
        if (showBackButton) {
            val btnBack = ImageButton(activity).apply {
                background = roundedBg("#FFFFFF", "#E5E1EC", 14)
                setImageResource(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
                setColorFilter(Color.parseColor("#1D1C20"))
                contentDescription = "Back"
                layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                setOnClickListener { onBack?.invoke() }
            }
            header.addView(btnBack)
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (showBackButton) setPadding(dp(14), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = if (showBackButton) "Ride Logs" else "Trips"
            setTextColor(Color.parseColor("#1D1C20"))
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
        })
        val tvSubtitle = TextView(activity).apply {
            text = "Current ODO: 0.0 km · Auto-updates after trips"
            setTextColor(Color.parseColor("#807C88"))
            textSize = 12f
        }
        titleCol.addView(tvSubtitle)
        val btnPreview = MaterialButton(activity).apply {
            text = "+ Sample"
            isAllCaps = false
            textSize = 12f
            cornerRadius = dp(12)
            backgroundTintList = ColorStateList.valueOf(Color.parseColor("#F1ECF6"))
            setTextColor(Color.parseColor("#78619C"))
            strokeColor = ColorStateList.valueOf(Color.parseColor("#DBD0EA"))
            strokeWidth = dp(1)
            insetTop = 0
            insetBottom = 0
            minimumHeight = dp(36)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                rideManager.addSampleRideForPreview()
                Toast.makeText(activity, "Added sample commute rides", Toast.LENGTH_SHORT).show()
            }
        }
        header.addView(titleCol)
        header.addView(btnPreview)
        val btnMap = MaterialButton(activity).apply {
            text = "Map"
            isAllCaps = false
            textSize = 12f
            cornerRadius = dp(12)
            backgroundTintList = ColorStateList.valueOf(Color.parseColor("#78619C"))
            setTextColor(Color.WHITE)
            insetTop = 0
            insetBottom = 0
            minimumHeight = dp(36)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(14), dp(6), dp(14), dp(6))
            contentDescription = "Show trips on a map"
        }
        header.addView(btnMap, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(8) })
        rootContainer.addView(header)

        // Subtle divider
        rootContainer.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor("#E5E1EC"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        })

        // Scrollable content body
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }
        scroll.addView(body)
        rootContainer.addView(scroll)

        // Shown only while a ride is being recorded
        val liveCard = TextView(activity).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            background = roundedBg("#2F6F56", null, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener { activity.startActivity(TripMapActivity.liveIntent(activity)) }
        }
        body.addView(
            liveCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        )

        // Summary stats card
        val summaryCard = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg("#FFFFFF", "#E5E1EC", 20)
            setPadding(dp(14), dp(16), dp(14), dp(16))
        }
        fun addStatCol(label: String): TextView {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valueView = TextView(activity).apply {
                text = "0"
                setTextColor(Color.parseColor("#1D1C20"))
                textSize = 20f
                setTypeface(null, Typeface.BOLD)
            }
            col.addView(valueView)
            col.addView(TextView(activity).apply {
                text = label
                setTextColor(Color.parseColor("#807C88"))
                textSize = 10.5f
                letterSpacing = 0.06f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(2), 0, 0)
            })
            summaryCard.addView(col)
            return valueView
        }
        val tvSummaryRides = addStatCol("RIDES")
        summaryCard.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor("#ECE8F2"))
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(34)).apply { gravity = Gravity.CENTER_VERTICAL }
        })
        val tvSummaryKm = addStatCol("DISTANCE")
        summaryCard.addView(View(activity).apply {
            setBackgroundColor(Color.parseColor("#ECE8F2"))
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(34)).apply { gravity = Gravity.CENTER_VERTICAL }
        })
        val tvSummaryTime = addStatCol("RIDE TIME")
        body.addView(
            summaryCard,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        )

        // Filter chips
        var activeFilter = RideFilter.ALL
        val filterChipRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        body.addView(
            filterChipRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        )

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        body.addView(listContainer)

        fun filterStartMs(): Long {
            val startOfToday = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            return when (activeFilter) {
                RideFilter.TODAY -> startOfToday
                RideFilter.WEEK -> startOfToday - 6L * 24L * 60L * 60L * 1000L
                RideFilter.ALL -> 0L
            }
        }

        fun filterRides(rides: List<SavedRide>): List<SavedRide> {
            val since = filterStartMs()
            return rides.filter { it.startTimeMs >= since }
        }

        btnMap.setOnClickListener { activity.startActivity(TripMapActivity.allIntent(activity, filterStartMs())) }

        fun makeLocationRow(dot: String, dotColorHex: String, label: String, topMarginDp: Int = 0): LinearLayout =
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (topMarginDp > 0) topMargin = dp(topMarginDp)
                }
                addView(TextView(activity).apply {
                    text = dot
                    setTextColor(Color.parseColor(dotColorHex))
                    textSize = 9.5f
                    setPadding(0, 0, dp(8), 0)
                })
                addView(TextView(activity).apply {
                    text = label
                    setTextColor(Color.parseColor("#1D1C20"))
                    textSize = 13f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
            }

        fun confirmDeleteRide(ride: SavedRide) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("Delete trip?")
                .setMessage("This removes the trip from your Trips log. Your saved bike odometer will not be changed.")
                .setPositiveButton("Delete") { _, _ ->
                    rideManager.deleteRide(ride.id)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        fun buildRideCard(ride: SavedRide): View {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg("#FFFFFF", "#E5E1EC", 20)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener { activity.startActivity(TripMapActivity.rideIntent(activity, ride.id)) }
            }

            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(activity).apply {
                text = N160CompanionSheets.formatRideTimeOnlyRange(ride)
                setTextColor(Color.parseColor("#54505D"))
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            topRow.addView(TextView(activity).apply {
                text = "Delete"
                setTextColor(Color.parseColor("#A59FB0"))
                textSize = 11.5f
                setPadding(dp(8), dp(2), dp(2), dp(2))
                setOnClickListener { confirmDeleteRide(ride) }
            })
            card.addView(topRow)

            val fromText = ride.fromLocation?.takeIf { it.isNotBlank() } ?: "Start point unavailable"
            val toText = ride.toLocation?.takeIf { it.isNotBlank() } ?: "End point unavailable"
            val routeBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg("#F8F6FB", "#ECE6F4", 14)
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            routeBox.addView(makeLocationRow("●", "#5C9E76", fromText))
            routeBox.addView(makeLocationRow("▼", "#8C77AD", toText, topMarginDp = 4))
            card.addView(
                routeBox,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(10)
                }
            )

            val metricRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            metricRow.addView(TextView(activity).apply {
                text = "%.2f km · %s".format(ride.distanceKm, formatRideDuration(ride.durationSec))
                setTextColor(Color.parseColor("#1D1C20"))
                textSize = 18f
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (ride.startOdoKm != null && ride.endOdoKm != null) {
                metricRow.addView(TextView(activity).apply {
                    text = "ODO %.1f → %.1f".format(ride.startOdoKm, ride.endOdoKm)
                    setTextColor(Color.parseColor("#78619C"))
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    background = roundedBg("#F1ECF6", null, 10)
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                })
            }
            card.addView(metricRow)

            card.addView(TextView(activity).apply {
                text = "Avg %.0f · Top %.0f km/h · Elev %.0fm · Lean %d°".format(
                    ride.avgSpeedKmh, ride.topSpeedKmh, ride.maxElevationM, ride.maxLeanDeg
                )
                setTextColor(Color.parseColor("#807C88"))
                textSize = 11.5f
                setPadding(0, dp(5), 0, dp(6))
            })

            card.addView(TextView(activity).apply {
                text = "Tap for map and replay →"
                setTextColor(Color.parseColor("#78619C"))
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
            })
            return card
        }

        fun renderRides(allRides: List<SavedRide>) {
            val filtered = filterRides(allRides).sortedByDescending { it.startTimeMs }
            tvSummaryRides.text = "${filtered.size}"
            tvSummaryKm.text = "%.1f km".format(filtered.sumOf { it.distanceKm })
            tvSummaryTime.text = formatCompactDuration(filtered.sumOf { it.durationSec })

            listContainer.removeAllViews()
            if (filtered.isEmpty()) {
                val emptyCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    background = roundedBg("#FFFFFF", "#E5E1EC", 20)
                    setPadding(dp(22), dp(28), dp(22), dp(28))
                }
                emptyCard.addView(TextView(activity).apply {
                    text = if (allRides.isEmpty()) "No trips logged yet" else "No trips in this period"
                    setTextColor(Color.parseColor("#1D1C20"))
                    textSize = 16f
                    setTypeface(null, Typeface.BOLD)
                })
                emptyCard.addView(TextView(activity).apply {
                    text = "Every time your N160 connects and turns off, N160 Connect logs distance, time, Start → Stop times, From → To locations, and updates your ODO automatically."
                    setTextColor(Color.parseColor("#807C88"))
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setPadding(0, dp(8), 0, dp(16))
                })
                if (allRides.isEmpty()) {
                    emptyCard.addView(MaterialButton(activity).apply {
                        text = "Preview Sample Commute Rides"
                        isAllCaps = false
                        cornerRadius = dp(14)
                        backgroundTintList = ColorStateList.valueOf(Color.parseColor("#8C77AD"))
                        setTextColor(Color.WHITE)
                        setOnClickListener { rideManager.addSampleRideForPreview() }
                    })
                }
                listContainer.addView(emptyCard)
                return
            }

            val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.getDefault())
            val todayKey = dayFmt.format(Date())
            val yesterdayKey = dayFmt.format(Date(System.currentTimeMillis() - 24L * 60L * 60L * 1000L))
            val headerFmt = SimpleDateFormat("EEE, MMM d", Locale.getDefault())

            val grouped = linkedMapOf<String, MutableList<SavedRide>>()
            filtered.forEach { ride ->
                grouped.getOrPut(dayFmt.format(Date(ride.startTimeMs))) { mutableListOf() }.add(ride)
            }

            grouped.forEach { (dayKey, dayRides) ->
                val dayLabel = when (dayKey) {
                    todayKey -> "TODAY"
                    yesterdayKey -> "YESTERDAY"
                    else -> headerFmt.format(Date(dayRides.first().startTimeMs)).uppercase(Locale.getDefault())
                }
                val groupHeader = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), dp(6), dp(4), dp(8))
                }
                groupHeader.addView(TextView(activity).apply {
                    text = dayLabel
                    setTextColor(Color.parseColor("#78619C"))
                    textSize = 11.5f
                    letterSpacing = 0.08f
                    setTypeface(null, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                groupHeader.addView(TextView(activity).apply {
                    text = "${dayRides.size} trip${if (dayRides.size == 1) "" else "s"} · %.1f km · %s".format(
                        dayRides.sumOf { it.distanceKm },
                        formatCompactDuration(dayRides.sumOf { it.durationSec })
                    )
                    setTextColor(Color.parseColor("#807C88"))
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                })
                listContainer.addView(groupHeader)

                dayRides.forEach { ride ->
                    listContainer.addView(
                        buildRideCard(ride),
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(10)
                        }
                    )
                }
            }
        }

        fun renderFilterChips() {
            filterChipRow.removeAllViews()
            RideFilter.entries.forEachIndexed { idx, filter ->
                val selected = filter == activeFilter
                val chip = TextView(activity).apply {
                    text = filter.label
                    textSize = 12.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(if (selected) Color.WHITE else Color.parseColor("#54505D"))
                    background = if (selected) {
                        roundedBg("#8C77AD", null, 18)
                    } else {
                        roundedBg("#FFFFFF", "#E5E1EC", 18)
                    }
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    setOnClickListener {
                        if (activeFilter != filter) {
                            activeFilter = filter
                            renderFilterChips()
                            renderRides(rideManager.savedRides.value)
                        }
                    }
                }
                filterChipRow.addView(
                    chip,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        if (idx < RideFilter.entries.lastIndex) marginEnd = dp(8)
                    }
                )
            }
        }

        renderFilterChips()
        rideManager.resolveMissingLocationsAsync()

        activity.lifecycleScope.launch {
            maintenanceManager.status.collectLatest { status ->
                tvSubtitle.text = "Current ODO: %.1f km · Auto-updates after trips".format(status.totalOdometerKm)
            }
        }
        activity.lifecycleScope.launch {
            rideManager.liveState.collectLatest { live ->
                liveCard.visibility = if (live.isRiding) View.VISIBLE else View.GONE
                if (live.isRiding) {
                    liveCard.text = "Riding now · %.1f km · %s\nOpen live map →".format(
                        live.distanceKm, formatRideDuration(live.durationSec)
                    )
                }
            }
        }
        activity.lifecycleScope.launch {
            rideManager.savedRides.collectLatest { rides ->
                renderRides(rides)
            }
        }

        return rootContainer
    }
}
