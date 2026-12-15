package com.throwapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps both Nearby (local P2P) and Far Away (WebRTC) transfers alive when THROW
 * is minimized or the screen turns off, with a live progress notification.
 */
class ThrowTransferKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "throw_transfer_keepalive"
        private const val NOTIFICATION_ID = 7402
        private const val ACTION_UPDATE = "com.throwapp.action.TRANSFER_KEEPALIVE_UPDATE"
        private const val ACTION_STOP = "com.throwapp.action.TRANSFER_KEEPALIVE_STOP"

        private const val EXTRA_MODE = "mode"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_DETAIL = "detail"
        private const val EXTRA_PROGRESS = "progress"
        private const val EXTRA_ROUTE = "open_route"
        const val EXTRA_OPEN_MODE = "open_transfer_mode"

        @Volatile
        private var lastUpdateMs: Long = 0L

        @Volatile
        private var activeRunning: Boolean = false

        @Volatile
        private var currentOpenRoute: String = ""

        fun startOrUpdate(
            context: Context,
            mode: String,
            title: String,
            detail: String,
            progressPct: Int = -1,
            force: Boolean = false,
            openRoute: String = ""
        ) {
            val now = System.currentTimeMillis()
            if (!force && activeRunning && progressPct in 1..99 && now - lastUpdateMs < 450L) {
                return
            }
            lastUpdateMs = now
            if (openRoute.isNotBlank()) {
                currentOpenRoute = openRoute
            }

            val intent = Intent(context, ThrowTransferKeepAliveService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PROGRESS, progressPct)
                if (currentOpenRoute.isNotBlank()) {
                    putExtra(EXTRA_ROUTE, currentOpenRoute)
                }
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activeRunning) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                try {
                    ContextCompat.startForegroundService(context, intent)
                } catch (_: Exception) {
                    // Android 12+ background restriction fallback if app has no FGS exemption
                }
            }
        }

        fun stop(context: Context) {
            if (!activeRunning) return
            activeRunning = false
            try {
                context.stopService(Intent(context, ThrowTransferKeepAliveService::class.java))
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            activeRunning = false
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }

        val mode = intent?.getStringExtra(EXTRA_MODE) ?: "anywhere"
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "THROW Transfer Active"
        val detail = intent?.getStringExtra(EXTRA_DETAIL) ?: "Encrypted peer-to-peer session running in background"
        val progressPct = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1
        val route = intent?.getStringExtra(EXTRA_ROUTE) ?: currentOpenRoute

        val notif = buildNotification(title, detail, progressPct, route)
        promoteForeground(mode, notif)
        activeRunning = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeRunning = false
        super.onDestroy()
    }

    private fun promoteForeground(mode: String, notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val primaryType = if (mode == "nearby") {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            try {
                startForeground(NOTIFICATION_ID, notif, primaryType)
                return
            } catch (_: Exception) {
                // Fallback to dataSync if Nearby permissions aren't fully active yet
                try {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    return
                } catch (_: Exception) {}
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    if (mode == "nearby") {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    }
                )
                return
            } catch (_: Exception) {}
        }
        try {
            startForeground(NOTIFICATION_ID, notif)
        } catch (_: Exception) {}
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Active File Transfers",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps Nearby and THROW Anywhere transfers running reliably in background"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, detail: String, progressPct: Int, openRoute: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            if (openRoute.isNotBlank()) {
                putExtra(EXTRA_OPEN_MODE, openRoute)
            }
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            7402,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_throw_tile)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)

        if (progressPct in 0..100) {
            builder.setProgress(100, progressPct, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }
}
