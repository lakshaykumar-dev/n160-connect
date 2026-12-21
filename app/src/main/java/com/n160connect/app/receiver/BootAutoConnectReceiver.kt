package com.n160connect.app.receiver

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.n160connect.app.ble.BajajBleManager
import com.n160connect.app.data.AppSettings
import com.n160connect.app.service.BikeBleForegroundService

/**
 * Resumes BLE auto-connect after phone reboot or app update when auto-connect is enabled.
 */
class BootAutoConnectReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootAutoConnect"
    }

    override fun onReceive(context: Context, intent: Intent) {
        com.n160connect.app.debug.DebugLogRepository.attachStore(java.io.File(context.filesDir, "debug_log.tsv"))
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val settings = AppSettings.getInstance(context)
        if (!settings.isAutoConnectEnabled) {
            Log.d(TAG, "Auto-connect disabled; skipping $action")
            return
        }

        val hasBtConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasBtConnect) {
            Log.d(TAG, "BLUETOOTH_CONNECT not granted yet; skipping $action")
            return
        }

        val btAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (btAdapter?.isEnabled != true) {
            Log.d(TAG, "Bluetooth adapter is OFF; skipping $action")
            return
        }

        Log.i(TAG, "Resuming Pulsar N160 BLE auto-connect after $action")
        BikeBleForegroundService.start(context)
        BajajBleManager.getInstance(context).startAutoConnect(force = true)
    }
}
