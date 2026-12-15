package com.throwapp.systemgesture

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

data class RadioSnapshotResult(
    val btWasOn: Boolean,
    val wifiWasOn: Boolean,
    val btNowOn: Boolean,
    val wifiNowOn: Boolean,
    val hotspotActive: Boolean
)

data class RadioRestoreResult(
    val hadSnapshot: Boolean,
    val btWasOffBefore: Boolean,
    val btDisabledNow: Boolean,
    val btStillOnRequiresManual: Boolean,
    val wifiWasOffBefore: Boolean,
    val wifiDisabledNow: Boolean,
    val wifiStillOnRequiresPanel: Boolean
)

object RadioStateManager {
    private const val TAG = "ThrowRadioMgr"
    private const val PREFS_NAME = "throw_gesture_prefs"
    private const val KEY_HAS_SNAPSHOT = "radio_has_snapshot"
    private const val KEY_BT_WAS_ON = "radio_bt_was_on"
    private const val KEY_WIFI_WAS_ON = "radio_wifi_was_on"

    private fun getBluetoothAdapter(context: Context): BluetoothAdapter? {
        return try {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            mgr?.adapter
        } catch (_: Exception) {
            null
        }
    }

    private fun getWifiManager(context: Context): WifiManager? {
        return try {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        } catch (_: Exception) {
            null
        }
    }

    fun isBluetoothEnabled(context: Context): Boolean {
        return try {
            getBluetoothAdapter(context)?.isEnabled == true
        } catch (_: SecurityException) {
            false
        }
    }

    fun isWifiEnabled(context: Context): Boolean {
        return try {
            getWifiManager(context)?.isWifiEnabled == true
        } catch (_: Exception) {
            false
        }
    }

    fun isHotspotActive(context: Context): Boolean {
        val wm = getWifiManager(context) ?: return false
        return try {
            val m = wm.javaClass.getDeclaredMethod("isWifiApEnabled")
            m.isAccessible = true
            (m.invoke(wm) as? Boolean) == true
        } catch (_: Exception) {
            try {
                val m = wm.javaClass.getDeclaredMethod("getWifiApState")
                m.isAccessible = true
                val st = m.invoke(wm) as? Int ?: -1
                st == 13 || st == 3
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADMIN) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * Captures BT & Wi-Fi state BEFORE Gesture Mode alters anything.
     * Idempotent while a snapshot is already active so Quick Tile / service restarts
     * never overwrite the user's true pre-session state.
     */
    fun captureBaselineIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_HAS_SNAPSHOT, false)) return

        val btOn = isBluetoothEnabled(context)
        val wifiOn = isWifiEnabled(context)
        prefs.edit()
            .putBoolean(KEY_HAS_SNAPSHOT, true)
            .putBoolean(KEY_BT_WAS_ON, btOn)
            .putBoolean(KEY_WIFI_WAS_ON, wifiOn)
            .apply()
        Log.d(TAG, "Captured radio baseline: btWasOn=$btOn, wifiWasOn=$wifiOn")
    }

    /**
     * Attempts silent enable for Bluetooth & Wi-Fi (< Android 10) when service starts
     * (including via Quick Settings Tile). Returns current status afterwards.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun trySilentEnableFromService(context: Context): RadioSnapshotResult {
        captureBaselineIfNeeded(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val btWasOn = prefs.getBoolean(KEY_BT_WAS_ON, false)
        val wifiWasOn = prefs.getBoolean(KEY_WIFI_WAS_ON, false)

        if (!isBluetoothEnabled(context) && hasBluetoothConnectPermission(context)) {
            try {
                getBluetoothAdapter(context)?.enable()
            } catch (e: Exception) {
                Log.w(TAG, "Silent BT enable skipped: ${e.message}")
            }
        }

        val hotspot = isHotspotActive(context)
        if (!isWifiEnabled(context) && !hotspot && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                getWifiManager(context)?.isWifiEnabled = true
            } catch (e: Exception) {
                Log.w(TAG, "Legacy Wi-Fi enable skipped: ${e.message}")
            }
        }

        return RadioSnapshotResult(
            btWasOn = btWasOn,
            wifiWasOn = wifiWasOn,
            btNowOn = isBluetoothEnabled(context),
            wifiNowOn = isWifiEnabled(context),
            hotspotActive = hotspot
        )
    }

    /**
     * Restores Bluetooth & Wi-Fi strictly to their pre-Gesture-Mode state:
     * - If BT was ON before -> leaves it ON.
     * - If BT was OFF before -> disables it (where permitted by Android API).
     * - If Wi-Fi was ON before -> leaves it ON.
     * - If Wi-Fi was OFF before -> disables it (< Android 10) or flags that Android 10+
     *   requires the floating Wi-Fi Settings Panel.
     */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun restoreRadiosOnStop(context: Context): RadioRestoreResult {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasSnapshot = prefs.getBoolean(KEY_HAS_SNAPSHOT, false)
        if (!hasSnapshot) {
            return RadioRestoreResult(
                hadSnapshot = false,
                btWasOffBefore = false,
                btDisabledNow = false,
                btStillOnRequiresManual = false,
                wifiWasOffBefore = false,
                wifiDisabledNow = false,
                wifiStillOnRequiresPanel = false
            )
        }

        val btWasOn = prefs.getBoolean(KEY_BT_WAS_ON, true)
        val wifiWasOn = prefs.getBoolean(KEY_WIFI_WAS_ON, true)

        prefs.edit()
            .remove(KEY_HAS_SNAPSHOT)
            .remove(KEY_BT_WAS_ON)
            .remove(KEY_WIFI_WAS_ON)
            .apply()

        var btDisabledNow = false
        var btStillOnRequiresManual = false
        if (!btWasOn && isBluetoothEnabled(context)) {
            if (hasBluetoothConnectPermission(context)) {
                try {
                    val ok = getBluetoothAdapter(context)?.disable() == true
                    btDisabledNow = ok
                    btStillOnRequiresManual = !ok && isBluetoothEnabled(context)
                } catch (e: Exception) {
                    Log.w(TAG, "BT disable blocked/failed: ${e.message}")
                    btStillOnRequiresManual = isBluetoothEnabled(context)
                }
            } else {
                btStillOnRequiresManual = true
            }
        }

        var wifiDisabledNow = false
        var wifiStillOnRequiresPanel = false
        if (!wifiWasOn && isWifiEnabled(context)) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                try {
                    val ok = getWifiManager(context)?.let {
                        it.isWifiEnabled = false
                        true
                    } ?: false
                    wifiDisabledNow = ok
                } catch (e: Exception) {
                    Log.w(TAG, "Legacy Wi-Fi disable failed: ${e.message}")
                }
            }
            if (!wifiDisabledNow && isWifiEnabled(context)) {
                wifiStillOnRequiresPanel = true
            }
        }

        Log.d(
            TAG,
            "Restored radios: btWasOn=$btWasOn btDisabled=$btDisabledNow btManual=$btStillOnRequiresManual " +
                "wifiWasOn=$wifiWasOn wifiDisabled=$wifiDisabledNow wifiPanel=$wifiStillOnRequiresPanel"
        )

        return RadioRestoreResult(
            hadSnapshot = true,
            btWasOffBefore = !btWasOn,
            btDisabledNow = btDisabledNow,
            btStillOnRequiresManual = btStillOnRequiresManual,
            wifiWasOffBefore = !wifiWasOn,
            wifiDisabledNow = wifiDisabledNow,
            wifiStillOnRequiresPanel = wifiStillOnRequiresPanel
        )
    }
}
