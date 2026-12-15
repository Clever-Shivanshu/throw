package com.throwapp.systemgesture

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

data class ActiveMediaItem(
    val uriString: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val source: String, // THROW_PICKER | SHARE_SHEET | GALLERY_MATCH | SCREEN_CAPTURE | PDF_MATCH | SPOTIFY_SONG | YOUTUBE_VIDEO | INCOMING
    val updatedAtMs: Long,
    val songTitle: String = "",
    val artistName: String = "",
    val searchQuery: String = "",
    val durationMs: Long = 0L,
    val pageCount: Int = 0,
    val aspectRatio: Float = 0f,
    val previewPath: String = "",
    val thumbnailUrl: String = "",
    val youtubeVideoId: String = "",
    val sha256: String = ""
) {
    val uri: Uri get() = Uri.parse(uriString)
    val isImage: Boolean get() = mimeType.startsWith("image/", ignoreCase = true)
    val isVideo: Boolean get() = mimeType.startsWith("video/", ignoreCase = true)
    val isPdf: Boolean get() = mimeType.equals("application/pdf", ignoreCase = true) || name.endsWith(".pdf", ignoreCase = true)
    val isSpotifyLink: Boolean get() = source == "SPOTIFY_SONG" || mimeType == "application/x-throw-spotify"
    val isYouTubeLink: Boolean get() = source == "YOUTUBE_VIDEO" || mimeType == "application/x-throw-youtube"
    val isActionLink: Boolean get() = isSpotifyLink || isYouTubeLink
    val isScreenPreview: Boolean get() = source == "SCREEN_CAPTURE"
}

data class DiscoveredReceiverCandidate(
    val endpointId: String,
    val deviceName: String,
    val discoveredAtMs: Long
)

data class GestureShareUiState(
    val serviceRunning: Boolean = false,
    val gestureModeEnabled: Boolean = false,
    val cameraStatus: String = "stopped", // stopped | starting | streaming | restricted | error
    val cameraDetail: String = "Gesture Mode is OFF",
    val currentGesture: String = "UNKNOWN",
    val gestureConfidence: Float = 0f,
    val handDetected: Boolean = false,
    val transitionHint: String = "Open→Close = SEND · Close→Open = RECEIVE",
    val sessionRole: String = "idle", // idle | send | receive
    val sessionPhase: String = "standby", // standby | discovering | select_receiver | advertising | connecting | transferring | saving | completed | error
    val transferStage: String = "IDLE", // IDLE | MEDIA_SELECTED | SESSION_CREATED | CONNECTING | TRANSFERRING | VERIFYING | COMPLETED | FAILED
    val statusMessage: String = "Share a photo/video to THROW, then Open→Close palm to Send",
    val peerDeviceName: String = "",
    val candidates: List<DiscoveredReceiverCandidate> = emptyList(),
    val progress: Float = 0f,
    val bytesTransferred: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBps: Double = 0.0,
    val currentFileIndex: Int = 0,
    val fileCount: Int = 0,
    val activeMedia: ActiveMediaItem? = null,
    val activeMediaList: List<ActiveMediaItem> = emptyList(),
    val savedDisplayPath: String = "",
    val savedUri: String = "",
    val hasScreenCaptureConsent: Boolean = false,
    val pendingOpenGestureShare: Boolean = false
)

object GestureSharePrefs {
    private const val PREFS_NAME = "throw_gesture_prefs"
    private const val KEY_GESTURE_MODE_ENABLED = "gesture_mode_enabled"

    fun isGestureModeEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_GESTURE_MODE_ENABLED, false)
    }

    fun setGestureModeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_GESTURE_MODE_ENABLED, enabled)
            .apply()
    }

    fun isDarkThemePreferred(context: Context): Boolean {
        val mode = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("ui_theme_mode", "dark") ?: "dark"
        return when (mode) {
            "dark" -> true
            "light" -> false
            else -> {
                val nightFlags = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                nightFlags == Configuration.UI_MODE_NIGHT_YES
            }
        }
    }

    fun getCustomDeviceName(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("custom_device_name", "")?.trim() ?: ""
    }

    fun setCustomDeviceName(context: Context, name: String?): String {
        val cleaned = name?.trim()?.take(40) ?: ""
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (cleaned.isEmpty()) {
            editor.remove("custom_device_name")
        } else {
            editor.putString("custom_device_name", cleaned)
        }
        editor.apply()
        return resolveEffectiveDeviceName(context)
    }

    fun resolveEffectiveDeviceName(context: Context): String {
        val overrideName = getCustomDeviceName(context)
        if (overrideName.isNotBlank()) return overrideName
        val sysName = try {
            Settings.Global.getString(context.contentResolver, "device_name")
        } catch (_: Exception) {
            null
        }
        if (!sysName.isNullOrBlank()) return sysName
        val model = Build.MODEL?.trim()
        val manufacturer = Build.MANUFACTURER?.trim()
        return when {
            !model.isNullOrBlank() && !manufacturer.isNullOrBlank() &&
                !model.startsWith(manufacturer, ignoreCase = true) ->
                "${manufacturer.replaceFirstChar { it.uppercase() }} $model"
            !model.isNullOrBlank() -> model
            else -> "Android Device"
        }
    }

    @Synchronized
    fun appendTransferHistory(
        context: Context,
        direction: String,
        title: String,
        peerName: String,
        size: Long,
        viaAir: Boolean,
        uri: String = "",
        mimeType: String = "*/*",
        viaAnywhere: Boolean = false
    ) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = try {
                JSONArray(prefs.getString("transfer_history_v1", "[]") ?: "[]")
            } catch (_: Exception) {
                JSONArray()
            }
            val item = JSONObject().apply {
                put("id", "$direction-${System.currentTimeMillis()}-${(100..999).random()}")
                put("direction", direction)
                put("title", title.ifBlank { "Shared File" })
                put("subtitle", if (direction == "sent") "To ${peerName.ifBlank { "Nearby Device" }}" else "From ${peerName.ifBlank { "Nearby Device" }}")
                put("peerName", peerName.ifBlank { "Nearby Device" })
                put("size", size.coerceAtLeast(0L))
                put("viaAir", viaAir)
                put("viaAnywhere", viaAnywhere)
                put("timestampMs", System.currentTimeMillis())
                put("uri", uri)
                put("mimeType", mimeType.ifBlank { "*/*" })
            }
            val updated = JSONArray()
            updated.put(item)
            val maxItems = 60
            for (i in 0 until minOf(existing.length(), maxItems - 1)) {
                updated.put(existing.get(i))
            }
            prefs.edit().putString("transfer_history_v1", updated.toString()).apply()
        } catch (_: Exception) {}
    }

    @Synchronized
    fun getTransferHistoryJson(context: Context): JSONArray {
        return try {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString("transfer_history_v1", "[]") ?: "[]"
            JSONArray(raw)
        } catch (_: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    fun clearTransferHistory(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("transfer_history_v1")
            .apply()
    }

    const val DEFAULT_ANYWHERE_SERVER_URL = "https://assured-yellow-armadillo-23.hostingersite.com"

    fun getAnywhereServerUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString("anywhere_server_url", null)?.trim()
        return if (!saved.isNullOrEmpty() && !saved.contains("throwsb.vercel.app", ignoreCase = true)) {
            saved
        } else {
            DEFAULT_ANYWHERE_SERVER_URL
        }
    }

    fun setAnywhereServerUrl(context: Context, url: String) {
        val cleaned = url.trim().trimEnd('/')
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("anywhere_server_url", cleaned)
            .apply()
    }

    fun getAnywhereIceConfig(context: Context): Map<String, String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return mapOf(
            "stunUrl" to (prefs.getString("anywhere_stun_url", "stun:stun.l.google.com:19302") ?: "stun:stun.l.google.com:19302"),
            "turnUrl" to (prefs.getString("anywhere_turn_url", "") ?: ""),
            "turnUsername" to (prefs.getString("anywhere_turn_user", "") ?: ""),
            "turnCredential" to (prefs.getString("anywhere_turn_pass", "") ?: "")
        )
    }

    fun setAnywhereIceConfig(
        context: Context,
        stunUrl: String,
        turnUrl: String,
        turnUsername: String,
        turnCredential: String
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("anywhere_stun_url", stunUrl.trim().ifBlank { "stun:stun.l.google.com:19302" })
            .putString("anywhere_turn_url", turnUrl.trim())
            .putString("anywhere_turn_user", turnUsername.trim())
            .putString("anywhere_turn_pass", turnCredential)
            .apply()
    }
}

object GestureShareBus {
    interface Listener {
        fun onStateUpdated(state: GestureShareUiState)
    }

    private val listeners = java.util.concurrent.CopyOnWriteArraySet<Listener>()

    @Volatile
    var currentState: GestureShareUiState = GestureShareUiState()
        private set

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onStateUpdated(currentState)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun update(transform: (GestureShareUiState) -> GestureShareUiState) {
        val next = transform(currentState)
        currentState = next
        for (l in listeners) {
            try {
                l.onStateUpdated(next)
            } catch (_: Exception) {}
        }
    }
}
