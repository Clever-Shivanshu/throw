package com.throwapp.systemgesture

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Transparent micro-activity launched from Quick Settings Tile.
 * Uses taskAffinity="" so it never brings MainActivity to foreground over Gallery/YouTube/Spotify,
 * grants TOP_APP exemption for Camera + FGS startup on Android 11-15, optionally shows native
 * Bluetooth/Wi-Fi/Camera popups if missing, starts ThrowGestureShareService, and finishes instantly.
 */
class ThrowTileBridgeActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FAST_CAMERA_WARMUP = "fast_camera_warmup"
        private const val REQ_PERMS = 51001
        private const val REQ_BT = 51002
        private const val REQ_WIFI = 51003
    }

    private val handler = Handler(Looper.getMainLooper())
    private var startedService = false
    private var fastWarmup = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)

        fastWarmup = intent?.getBooleanExtra(EXTRA_FAST_CAMERA_WARMUP, false) == true

        if (fastWarmup) {
            // Zero-popup fast path: silent radio attempt + instant TOP_APP exemption for Camera2, close in 75ms
            RadioStateManager.trySilentEnableFromService(this)
            if (!ThrowGestureShareService.isRunning) {
                launchServiceNow()
            }
            handler.postDelayed({ finishCleanly() }, 75L)
            return
        }

        if (ThrowGestureShareService.isRunning) {
            finishCleanly()
            return
        }

        val missing = collectMissingPermissions()
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMS)
        } else {
            proceedWithRadiosAndStart()
        }
    }

    private fun collectMissingPermissions(): List<String> {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
            needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            needed.add(Manifest.permission.READ_MEDIA_VIDEO)
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
            needed.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            needed.add(Manifest.permission.BLUETOOTH_SCAN)
            needed.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasCam) {
            GestureSharePrefs.setGestureModeEnabled(this, false)
            ThrowQuickTileService.requestTileSync(this)
            finishCleanly()
            return
        }
        proceedWithRadiosAndStart()
    }

    private fun proceedWithRadiosAndStart() {
        val snap = RadioStateManager.trySilentEnableFromService(this)
        val hasBtPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

        if (!snap.btNowOn && hasBtPerm) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT)
                return
            } catch (_: Exception) {}
        }

        if (!snap.wifiNowOn && !snap.hotspotActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Settings.Panel.ACTION_WIFI), REQ_WIFI)
                return
            } catch (_: Exception) {}
        }

        launchServiceAndFinish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BT) {
            if (!RadioStateManager.isWifiEnabled(this) &&
                !RadioStateManager.isHotspotActive(this) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            ) {
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Settings.Panel.ACTION_WIFI), REQ_WIFI)
                    return
                } catch (_: Exception) {}
            }
            launchServiceAndFinish()
        } else if (requestCode == REQ_WIFI) {
            launchServiceAndFinish()
        }
    }

    private fun launchServiceNow() {
        if (startedService) return
        startedService = true
        try {
            GestureSharePrefs.setGestureModeEnabled(this, true)
            ContextCompat.startForegroundService(
                applicationContext,
                Intent(applicationContext, ThrowGestureShareService::class.java).apply {
                    action = ThrowGestureShareService.ACTION_START
                }
            )
        } catch (_: Exception) {
            GestureSharePrefs.setGestureModeEnabled(this, false)
        }
    }

    private fun launchServiceAndFinish() {
        launchServiceNow()
        handler.postDelayed({ finishCleanly() }, 75L)
    }

    private fun finishCleanly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
