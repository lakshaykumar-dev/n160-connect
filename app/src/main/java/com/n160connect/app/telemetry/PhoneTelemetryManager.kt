package com.n160connect.app.telemetry

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.n160connect.app.ble.BajajBleManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class TelemetryState(
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val signalBars: Int = 4
)

@SuppressLint("MissingPermission")
class PhoneTelemetryManager private constructor(private val context: Context) {

    companion object {
        private const val TAG = "PhoneTelemetry"
        private const val HEARTBEAT_INTERVAL_MS = 20_000L

        @Volatile
        private var INSTANCE: PhoneTelemetryManager? = null

        fun getInstance(context: Context): PhoneTelemetryManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: PhoneTelemetryManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val bleManager get() = BajajBleManager.getInstance(context)

    private val _telemetryState = MutableStateFlow(TelemetryState())
    val telemetryState: StateFlow<TelemetryState> = _telemetryState

    private var isReceiverRegistered = false
    private var isSignalListenerRegistered = false
    private var isHeartbeatRunning = false
    private var lowBatteryAlertSent = false
    private var registeredTelephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var registeredPhoneStateListener: PhoneStateListener? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                applyBatteryIntent(intent)
                pushTelemetryToCluster()
            }
        }
    }

    private fun readBatteryFallbackPercent(): Int {
        return try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val cap = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            if (cap in 0..100) cap else _telemetryState.value.batteryPercent
        } catch (_: Exception) {
            _telemetryState.value.batteryPercent
        }
    }

    private fun applyBatteryIntent(intent: Intent?) {
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) {
            ((level * 100) / scale).coerceIn(0, 100)
        } else {
            readBatteryFallbackPercent()
        }
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        _telemetryState.value = _telemetryState.value.copy(
            batteryPercent = pct,
            isCharging = charging
        )
    }

    private fun mapSignalLevelToBars(rawLevel: Int): Int {
        val clamped = rawLevel.coerceIn(0, 4)
        // Guard against transient 0-level dual-SIM / 5G-NSA blips while actually in service
        if (clamped == 0) {
            val inService = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    telephonyManager?.serviceState?.state == ServiceState.STATE_IN_SERVICE
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
            if (inService && _telemetryState.value.signalBars > 0) {
                return _telemetryState.value.signalBars
            }
        }
        return clamped
    }

    fun currentSnapshot(): TelemetryState {
        // Refresh battery synchronously from sticky broadcast or BatteryManager
        try {
            val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) {
                applyBatteryIntent(sticky)
            } else {
                _telemetryState.value = _telemetryState.value.copy(batteryPercent = readBatteryFallbackPercent())
            }
        } catch (_: Exception) {}

        // Refresh signal synchronously on API 28+ if permission is granted
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                telephonyManager?.signalStrength?.level?.let { lvl ->
                    _telemetryState.value = _telemetryState.value.copy(signalBars = mapSignalLevelToBars(lvl))
                }
            } catch (_: Exception) {}
        }
        return _telemetryState.value
    }

    fun ensureSignalListenerRegistered() {
        if (!isSignalListenerRegistered) {
            setupSignalListener()
        }
    }

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            pushTelemetryToCluster()
            mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    fun initialize() {
        // Register Battery Receiver once and seed real battery immediately
        if (!isReceiverRegistered) {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val sticky = ContextCompat.registerReceiver(context, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            if (sticky != null) {
                applyBatteryIntent(sticky)
            } else {
                _telemetryState.value = _telemetryState.value.copy(batteryPercent = readBatteryFallbackPercent())
            }
            isReceiverRegistered = true
        }

        // Register Cellular Signal Listener (can be retried after READ_PHONE_STATE is granted)
        if (!isSignalListenerRegistered) {
            setupSignalListener()
        }
        // Populate initial live snapshot immediately
        currentSnapshot()

        // Start periodic sync heartbeat once
        if (!isHeartbeatRunning) {
            isHeartbeatRunning = true
            mainHandler.post(heartbeatRunnable)
        }
    }

    fun release() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        isHeartbeatRunning = false
        if (isReceiverRegistered) {
            try {
                context.unregisterReceiver(batteryReceiver)
            } catch (_: Exception) {}
            isReceiverRegistered = false
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (registeredTelephonyCallback as? TelephonyCallback)?.let {
                    telephonyManager?.unregisterTelephonyCallback(it)
                }
            } else {
                @Suppress("DEPRECATION")
                registeredPhoneStateListener?.let {
                    telephonyManager?.listen(it, PhoneStateListener.LISTEN_NONE)
                }
            }
        } catch (_: Exception) {}
        registeredTelephonyCallback = null
        registeredPhoneStateListener = null
        isSignalListenerRegistered = false
    }

    private fun setupSignalListener() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "READ_PHONE_STATE not granted; using default cellular signal bars")
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callback = object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener {
                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                        // Android SignalStrength.level is 0..4; do NOT add +1 or LCD clusters drop out-of-range bar 5
                        val bars = mapSignalLevelToBars(signalStrength.level)
                        _telemetryState.value = _telemetryState.value.copy(signalBars = bars)
                        pushTelemetryToCluster()
                    }
                }
                telephonyManager?.registerTelephonyCallback(context.mainExecutor, callback)
                registeredTelephonyCallback = callback
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength?) {
                        val level = signalStrength?.level ?: 3
                        val bars = mapSignalLevelToBars(level)
                        _telemetryState.value = _telemetryState.value.copy(signalBars = bars)
                        pushTelemetryToCluster()
                    }
                }
                @Suppress("DEPRECATION")
                telephonyManager?.listen(listener, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS)
                registeredPhoneStateListener = listener
            }
            isSignalListenerRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Signal strength listener registration failed: ${e.message}")
        }
    }

    private fun pushTelemetryToCluster() {
        val settings = com.n160connect.app.data.AppSettings.getInstance(context)
        if (!settings.isTelemetrySyncEnabled) return
        if (!bleManager.isLinkReady) return
        val state = _telemetryState.value
        bleManager.updateTelemetry(
            batteryPercent = state.batteryPercent,
            isCharging = state.isCharging,
            signalBars = state.signalBars
        )
        if (settings.isLowBatteryAlertEnabled) {
            if (state.batteryPercent in 1..20 && !state.isCharging && !lowBatteryAlertSent) {
                lowBatteryAlertSent = true
                bleManager.sendCustomMeterMessage("Phone ${state.batteryPercent}% Low")
            } else if (state.batteryPercent >= 25 || state.isCharging) {
                lowBatteryAlertSent = false
            }
        }
    }
}
