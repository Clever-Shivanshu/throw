package com.throwapp.systemgesture

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

class ThrowQuickTileService : TileService() {

    companion object {
        @Volatile
        private var lastClickAtMs: Long = 0L

        @Volatile
        private var pendingTargetState: Boolean? = null

        @Volatile
        private var pendingStateUntilMs: Long = 0L

        fun clearPendingState() {
            pendingTargetState = null
            pendingStateUntilMs = 0L
        }

        fun requestTileSync(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    requestListeningState(
                        context,
                        ComponentName(context, ThrowQuickTileService::class.java)
                    )
                } catch (_: Exception) {}
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val now = SystemClock.uptimeMillis()
        val active = if (pendingTargetState != null && now < pendingStateUntilMs) {
            pendingTargetState!!
        } else {
            clearPendingState()
            ThrowGestureShareService.isRunning
        }
        if (GestureSharePrefs.isGestureModeEnabled(this) != active) {
            GestureSharePrefs.setGestureModeEnabled(this, active)
        }
        syncTileUi(active)
    }

    override fun onTileAdded() {
        super.onTileAdded()
        syncTileUi(ThrowGestureShareService.isRunning)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val now = SystemClock.uptimeMillis()
        if (now - lastClickAtMs < 400L) return
        lastClickAtMs = now

        val currentlyActive = if (pendingTargetState != null && now < pendingStateUntilMs) {
            pendingTargetState!!
        } else {
            ThrowGestureShareService.isRunning
        }

        if (currentlyActive) {
            pendingTargetState = false
            pendingStateUntilMs = now + 2000L
            GestureSharePrefs.setGestureModeEnabled(this, false)
            syncTileUi(false)
            try {
                startService(Intent(this, ThrowGestureShareService::class.java).apply {
                    action = ThrowGestureShareService.ACTION_STOP
                })
            } catch (_: Exception) {
                clearPendingState()
            }
            return
        }

        val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

        if (!hasCamera) {
            clearPendingState()
            GestureSharePrefs.setGestureModeEnabled(this, false)
            syncTileUi(false)
            launchBridgeActivity()
            return
        }

        // Instant zero-lag tile activation
        pendingTargetState = true
        pendingStateUntilMs = now + 2500L
        GestureSharePrefs.setGestureModeEnabled(this, true)
        syncTileUi(true)

        // Show starting pill immediately while service & CameraX boot
        GestureShareBus.update {
            it.copy(
                serviceRunning = true,
                gestureModeEnabled = true,
                cameraStatus = "starting",
                cameraDetail = "Starting Air Gesture..."
            )
        }

        try {
            val startIntent = Intent(this, ThrowGestureShareService::class.java).apply {
                action = ThrowGestureShareService.ACTION_START
            }
            ContextCompat.startForegroundService(this, startIntent)
            // On Android 11+, grant instant TOP_APP window briefly so Camera2 opens without background delay
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                launchBridgeActivity(fastWarmup = true)
            }
        } catch (_: Exception) {
            launchBridgeActivity(fastWarmup = false)
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchBridgeActivity(fastWarmup: Boolean = false) {
        val bridgeIntent = Intent(this, ThrowTileBridgeActivity::class.java).apply {
            putExtra(ThrowTileBridgeActivity.EXTRA_FAST_CAMERA_WARMUP, fastWarmup)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val opts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                    .toBundle()
                val pi = PendingIntent.getActivity(
                    this,
                    7303,
                    bridgeIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    opts
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(bridgeIntent)
            }
        } catch (_: Exception) {
            clearPendingState()
            GestureSharePrefs.setGestureModeEnabled(this, false)
            syncTileUi(false)
        }
    }

    private fun syncTileUi(active: Boolean) {
        val tile = qsTile ?: return
        tile.label = "THROW"
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) "Air Gesture ON" else "Air Gesture OFF"
        }
        tile.updateTile()
    }
}
