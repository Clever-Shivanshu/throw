package com.throwapp.systemgesture

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.BaseActivityEventListener
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.facebook.react.modules.core.PermissionAwareActivity
import com.facebook.react.modules.core.PermissionListener
import com.throwapp.R

class ThrowSystemGestureModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), GestureShareBus.Listener {

    companion object {
        private const val MODULE_NAME = "ThrowSystemGesture"
        private const val PICK_MEDIA_REQ = 43001
        private const val OVERLAY_REQ = 43002
        private const val SCREEN_CAP_REQ = 43003
        private const val PERMS_REQ = 43004
        private const val BT_ENABLE_REQ = 43005
        private const val WIFI_PANEL_REQ = 43006
        private const val WIFI_RESTORE_PANEL_REQ = 43007
    }

    override fun getName(): String = MODULE_NAME

    private var pickMediaPromise: Promise? = null
    private var overlayPromise: Promise? = null
    private var screenCapPromise: Promise? = null
    private var permsPromise: Promise? = null
    private var radioPreparePromise: Promise? = null
    private var radioRestorePromise: Promise? = null
    private var pendingRestoreResult: RadioRestoreResult? = null

    private val activityListener = object : BaseActivityEventListener() {
        override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
            when (requestCode) {
                PICK_MEDIA_REQ -> {
                    val p = pickMediaPromise ?: return
                    pickMediaPromise = null
                    if (resultCode != Activity.RESULT_OK || data == null) {
                        p.reject("CANCELLED", "Media selection cancelled")
                        return
                    }
                    val uris = mutableListOf<Uri>()
                    val clip = data.clipData
                    if (clip != null && clip.itemCount > 0) {
                        for (i in 0 until clip.itemCount) {
                            clip.getItemAt(i).uri?.let { uris.add(it) }
                        }
                    } else {
                        data.data?.let { uris.add(it) }
                    }
                    val items = CurrentMediaRepository.setFromPickerUris(reactContext, uris)
                    if (items.isEmpty()) {
                        p.reject("UNSUPPORTED", "Selected file is not a valid image or video.")
                    } else {
                        p.resolve(mediaToMap(items.first()))
                    }
                }

                OVERLAY_REQ -> {
                    val p = overlayPromise ?: return
                    overlayPromise = null
                    val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(reactContext)
                    p.resolve(granted)
                }

                SCREEN_CAP_REQ -> {
                    val p = screenCapPromise ?: return
                    screenCapPromise = null
                    if (resultCode == Activity.RESULT_OK && data != null) {
                        CurrentMediaRepository.setMediaProjectionConsent(resultCode, data)
                        p.resolve(true)
                    } else {
                        p.resolve(false)
                    }
                }

                BT_ENABLE_REQ -> {
                    val p = radioPreparePromise ?: return
                    val act = currentActivity
                    if (act != null &&
                        !RadioStateManager.isWifiEnabled(reactContext) &&
                        !RadioStateManager.isHotspotActive(reactContext) &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ) {
                        try {
                            act.startActivityForResult(Intent(Settings.Panel.ACTION_WIFI), WIFI_PANEL_REQ)
                            return
                        } catch (_: Exception) {}
                    }
                    radioPreparePromise = null
                    p.resolve(true)
                }

                WIFI_PANEL_REQ -> {
                    val p = radioPreparePromise ?: return
                    radioPreparePromise = null
                    p.resolve(true)
                }

                WIFI_RESTORE_PANEL_REQ -> {
                    val p = radioRestorePromise ?: return
                    radioRestorePromise = null
                    val res = pendingRestoreResult
                    pendingRestoreResult = null
                    p.resolve(buildRestoreMap(res))
                }
            }
        }
    }

    init {
        reactContext.addActivityEventListener(activityListener)
        GestureShareBus.addListener(this)
    }

    override fun invalidate() {
        super.invalidate()
        GestureShareBus.removeListener(this)
    }

    @ReactMethod
    fun addListener(eventName: String) {}

    @ReactMethod
    fun removeListeners(count: Int) {}

    override fun onStateUpdated(state: GestureShareUiState) {
        if (!reactContext.hasActiveReactInstance()) return
        reactContext
            .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
            .emit("onSystemGestureState", buildFullStateMap(state))
    }

    @ReactMethod
    fun getState(promise: Promise) {
        promise.resolve(buildFullStateMap(GestureShareBus.currentState))
    }

    @ReactMethod
    fun consumePendingShareNavigation(promise: Promise) {
        val hadPending = GestureShareBus.currentState.pendingOpenGestureShare
        if (hadPending) {
            GestureShareBus.update { it.copy(pendingOpenGestureShare = false) }
        }
        promise.resolve(hadPending)
    }

    @ReactMethod
    fun prepareRadiosForGestureMode(promise: Promise) {
        val status = RadioStateManager.trySilentEnableFromService(reactContext)
        val act = currentActivity
        if (act == null) {
            promise.resolve(true)
            return
        }

        if (!status.btNowOn) {
            radioPreparePromise = promise
            try {
                act.startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), BT_ENABLE_REQ)
                return
            } catch (_: Exception) {
                radioPreparePromise = null
            }
        }

        if (!status.wifiNowOn && !status.hotspotActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            radioPreparePromise = promise
            try {
                act.startActivityForResult(Intent(Settings.Panel.ACTION_WIFI), WIFI_PANEL_REQ)
                return
            } catch (_: Exception) {
                radioPreparePromise = null
            }
        }

        promise.resolve(true)
    }

    @ReactMethod
    fun restoreRadiosAfterGestureMode(promise: Promise) {
        val res = RadioStateManager.restoreRadiosOnStop(reactContext)
        val act = currentActivity
        if (res.wifiStillOnRequiresPanel && act != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            radioRestorePromise = promise
            pendingRestoreResult = res
            try {
                act.startActivityForResult(Intent(Settings.Panel.ACTION_WIFI), WIFI_RESTORE_PANEL_REQ)
                return
            } catch (_: Exception) {
                radioRestorePromise = null
                pendingRestoreResult = null
            }
        }
        promise.resolve(buildRestoreMap(res))
    }

    private fun buildRestoreMap(res: RadioRestoreResult?): WritableMap {
        return Arguments.createMap().apply {
            putBoolean("btWasOffBefore", res?.btWasOffBefore ?: false)
            putBoolean("btRestoredOff", res?.btDisabledNow ?: false)
            putBoolean("btStillOn", res?.btWasOffBefore == true && RadioStateManager.isBluetoothEnabled(reactContext))
            putBoolean("wifiWasOffBefore", res?.wifiWasOffBefore ?: false)
            putBoolean("wifiRestoredOff", res?.wifiWasOffBefore == true && !RadioStateManager.isWifiEnabled(reactContext))
            putBoolean("wifiStillOn", res?.wifiWasOffBefore == true && RadioStateManager.isWifiEnabled(reactContext))
        }
    }

    @ReactMethod
    fun startGestureMode(promise: Promise) {
        val hasCam = ContextCompat.checkSelfPermission(reactContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasCam) {
            promise.reject("NO_CAMERA_PERMISSION", "Grant Camera permission before enabling Gesture Mode.")
            return
        }

        try {
            val intent = Intent(reactContext, ThrowGestureShareService::class.java).apply {
                action = ThrowGestureShareService.ACTION_START
            }
            ContextCompat.startForegroundService(reactContext, intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SERVICE_START_FAILED", e.message ?: "Unable to start Gesture Mode service", e)
        }
    }

    @ReactMethod
    fun stopGestureMode(promise: Promise) {
        try {
            reactContext.startService(
                Intent(reactContext, ThrowGestureShareService::class.java).apply {
                    action = ThrowGestureShareService.ACTION_STOP
                }
            )
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun pickMedia(promise: Promise) {
        val activity = currentActivity
        if (activity == null) {
            promise.reject("NO_ACTIVITY", "No active screen")
            return
        }
        pickMediaPromise = promise
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*", "application/pdf"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            activity.startActivityForResult(intent, PICK_MEDIA_REQ)
        } catch (e: Exception) {
            pickMediaPromise = null
            promise.reject("PICK_FAILED", e.message ?: "Unable to open media picker", e)
        }
    }

    @ReactMethod
    fun clearMedia(promise: Promise) {
        CurrentMediaRepository.releaseSessionMedia(reactContext)
        promise.resolve(true)
    }

    @ReactMethod
    fun requestOverlayPermission(promise: Promise) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(reactContext)) {
            promise.resolve(true)
            return
        }
        val activity = currentActivity
        if (activity == null) {
            promise.reject("NO_ACTIVITY", "No active screen")
            return
        }
        overlayPromise = promise
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${reactContext.packageName}")
        )
        activity.startActivityForResult(intent, OVERLAY_REQ)
    }

    @ReactMethod
    fun requestScreenCaptureConsent(promise: Promise) {
        val activity = currentActivity
        if (activity == null) {
            promise.reject("NO_ACTIVITY", "No active screen")
            return
        }
        screenCapPromise = promise
        val mgr = reactContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        activity.startActivityForResult(mgr.createScreenCaptureIntent(), SCREEN_CAP_REQ)
    }

    @ReactMethod
    fun clearScreenCaptureConsent(promise: Promise) {
        CurrentMediaRepository.clearMediaProjectionConsent()
        promise.resolve(true)
    }

    @ReactMethod
    fun openAllFilesAccessSettings(promise: Promise) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            promise.resolve(MediaStoreMatcher.hasMediaReadPermission(reactContext))
            return
        }
        if (PdfDocumentMatcher.hasAllFilesAccess(reactContext)) {
            promise.resolve(true)
            return
        }
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${reactContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (_: Exception) {
            try {
                reactContext.startActivity(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                promise.resolve(true)
            } catch (e: Exception) {
                promise.reject("SETTINGS_ERROR", e.message ?: "Unable to open All Files settings", e)
            }
        }
    }

    @ReactMethod
    fun openAccessibilitySettings(promise: Promise) {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SETTINGS_ERROR", e.message ?: "Unable to open Accessibility settings", e)
        }
    }

    @ReactMethod
    fun openAppInfoSettings(promise: Promise) {
        try {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${reactContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SETTINGS_ERROR", e.message ?: "Unable to open App Info", e)
        }
    }

    @ReactMethod
    fun requestGestureSharePermissions(promise: Promise) {
        val activity = currentActivity as? PermissionAwareActivity
        if (activity == null) {
            promise.reject("NO_ACTIVITY", "Unable to access permission activity")
            return
        }

        val list = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
            list.add(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        val missing = list.filter {
            ContextCompat.checkSelfPermission(reactContext, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            promise.resolve(true)
            return
        }

        permsPromise = promise
        val listener = PermissionListener { code, _, _ ->
            if (code != PERMS_REQ) return@PermissionListener false
            val p = permsPromise
            permsPromise = null
            onStateUpdated(GestureShareBus.currentState)
            val camGranted = ContextCompat.checkSelfPermission(reactContext, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            p?.resolve(camGranted)
            true
        }
        activity.requestPermissions(missing.toTypedArray(), PERMS_REQ, listener)
    }

    @ReactMethod
    fun requestAddQuickSettingsTile(promise: Promise) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val mgr = reactContext.getSystemService(StatusBarManager::class.java)
                val comp = ComponentName(reactContext, ThrowQuickTileService::class.java)
                val icon = Icon.createWithResource(reactContext, R.drawable.ic_throw_tile)
                mgr.requestAddTileService(
                    comp,
                    "THROW",
                    icon,
                    ContextCompat.getMainExecutor(reactContext)
                ) { result ->
                    when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> promise.resolve("added")
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> promise.resolve("already_added")
                        else -> promise.resolve("declined")
                    }
                }
                return
            } catch (_: Exception) {}
        }
        promise.resolve("manual")
    }

    @ReactMethod
    fun selectReceiverCandidate(endpointId: String, promise: Promise) {
        try {
            reactContext.startService(
                Intent(reactContext, ThrowGestureShareService::class.java).apply {
                    action = ThrowGestureShareService.ACTION_SELECT_CANDIDATE
                    putExtra(ThrowGestureShareService.EXTRA_ENDPOINT_ID, endpointId)
                }
            )
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun triggerSendSession(promise: Promise) {
        try {
            reactContext.startService(
                Intent(reactContext, ThrowGestureShareService::class.java).apply {
                    action = ThrowGestureShareService.ACTION_TRIGGER_SEND
                }
            )
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun triggerReceiveSession(promise: Promise) {
        try {
            reactContext.startService(
                Intent(reactContext, ThrowGestureShareService::class.java).apply {
                    action = ThrowGestureShareService.ACTION_TRIGGER_RECEIVE
                }
            )
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun cancelActiveSession(promise: Promise) {
        ThrowGestureShareService.coordinatorRef?.cancelSession()
        promise.resolve(true)
    }

    @ReactMethod
    fun openSavedTarget(uriString: String, mimeType: String?, promise: Promise) {
        try {
            val uri = Uri.parse(uriString)
            if (uriString.startsWith("spotify:") ||
                uriString.startsWith("vnd.youtube:") ||
                uriString.startsWith("http://") ||
                uriString.startsWith("https://")
            ) {
                val isYouTube = mimeType == "application/x-throw-youtube" ||
                    uriString.startsWith("vnd.youtube:") ||
                    uriString.contains("youtube.com", ignoreCase = true) ||
                    uriString.contains("youtu.be", ignoreCase = true)
                val launched = try {
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        if (uriString.startsWith("spotify:")) {
                            setPackage("com.spotify.music")
                        } else if (isYouTube) {
                            setPackage("com.google.android.youtube")
                        }
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    reactContext.startActivity(intent)
                    true
                } catch (_: Exception) {
                    if (uriString.startsWith("spotify:search:")) {
                        val encodedQuery = uriString.removePrefix("spotify:search:")
                        val fallback = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://open.spotify.com/search/$encodedQuery")
                        ).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        reactContext.startActivity(fallback)
                        true
                    } else if (isYouTube) {
                        reactContext.startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                        true
                    } else {
                        false
                    }
                }
                promise.resolve(launched)
                return
            }

            val resolvedMime = mimeType?.takeIf {
                it.isNotBlank() && it != "application/x-throw-spotify" && it != "application/x-throw-youtube"
            } ?: reactContext.contentResolver.getType(uri) ?: "*/*"

            if (resolvedMime.startsWith("image/", ignoreCase = true) ||
                resolvedMime.startsWith("video/", ignoreCase = true) ||
                resolvedMime.equals("application/pdf", ignoreCase = true)
            ) {
                val active = GestureShareBus.currentState.activeMedia
                val viewerIntent = Intent(reactContext, ThrowMediaViewerActivity::class.java).apply {
                    putExtra(ThrowMediaViewerActivity.EXTRA_URI, uriString)
                    putExtra(ThrowMediaViewerActivity.EXTRA_MIME, resolvedMime)
                    putExtra(ThrowMediaViewerActivity.EXTRA_NAME, active?.name ?: "Received Media")
                    putExtra(ThrowMediaViewerActivity.EXTRA_SENDER, GestureShareBus.currentState.peerDeviceName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                reactContext.startActivity(viewerIntent)
                promise.resolve(true)
                return
            }

            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, resolvedMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(viewIntent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("OPEN_ERROR", e.message ?: "Unable to open received target", e)
        }
    }

    @ReactMethod
    fun hasCompletedSetup(promise: Promise) {
        val prefs = reactContext.getSharedPreferences("throw_gesture_prefs", Context.MODE_PRIVATE)
        promise.resolve(prefs.getBoolean("onboarding_completed_v2", false))
    }

    @ReactMethod
    fun setSetupCompleted(completed: Boolean, promise: Promise) {
        val prefs = reactContext.getSharedPreferences("throw_gesture_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("onboarding_completed_v2", completed).apply()
        promise.resolve(true)
    }

    @ReactMethod
    fun getThemeMode(promise: Promise) {
        val prefs = reactContext.getSharedPreferences("throw_gesture_prefs", Context.MODE_PRIVATE)
        promise.resolve(prefs.getString("ui_theme_mode", "system") ?: "system")
    }

    @ReactMethod
    fun setThemeMode(mode: String, promise: Promise) {
        val normalized = when (mode) {
            "light", "dark", "system" -> mode
            else -> "system"
        }
        val prefs = reactContext.getSharedPreferences("throw_gesture_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("ui_theme_mode", normalized).apply()
        promise.resolve(true)
    }

    @ReactMethod
    fun applySystemBarAppearance(isDark: Boolean, promise: Promise) {
        val activity = currentActivity
        if (activity == null) {
            promise.resolve(false)
            return
        }
        activity.runOnUiThread {
            try {
                val bg = Color.parseColor(if (isDark) "#080506" else "#F7F3F4")
                val topBg = Color.parseColor(if (isDark) "#C31127" else "#EB233A")
                val window = activity.window
                window.decorView.setBackgroundColor(bg)
                @Suppress("DEPRECATION")
                window.statusBarColor = topBg
                @Suppress("DEPRECATION")
                window.navigationBarColor = bg
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = false
                controller.isAppearanceLightNavigationBars = !isDark
            } catch (_: Exception) {}
        }
        promise.resolve(true)
    }

    private fun buildFullStateMap(state: GestureShareUiState): WritableMap {
        val hasCamera = ContextCompat.checkSelfPermission(reactContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val hasOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(reactContext)
        val hasNotif = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(reactContext, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        val hasMedia = MediaStoreMatcher.hasFullMediaPermission(reactContext)
        val hasAllFiles = PdfDocumentMatcher.hasAllFilesAccess(reactContext)
        val hasA11y = ThrowGalleryAccessibilityService.isServiceEnabled(reactContext)

        val candidatesArr = Arguments.createArray()
        for (c in state.candidates) {
            candidatesArr.pushMap(Arguments.createMap().apply {
                putString("endpointId", c.endpointId)
                putString("deviceName", c.deviceName)
            })
        }

        val mediaListArr = Arguments.createArray()
        for (m in state.activeMediaList) {
            mediaListArr.pushMap(mediaToMap(m))
        }

        return Arguments.createMap().apply {
            putBoolean("serviceRunning", state.serviceRunning)
            putBoolean("gestureModeEnabled", state.gestureModeEnabled)
            putString("cameraStatus", state.cameraStatus)
            putString("cameraDetail", state.cameraDetail)
            putString("currentGesture", state.currentGesture)
            putDouble("gestureConfidence", state.gestureConfidence.toDouble())
            putBoolean("handDetected", state.handDetected)
            putString("transitionHint", state.transitionHint)
            putString("sessionRole", state.sessionRole)
            putString("sessionPhase", state.sessionPhase)
            putString("transferStage", state.transferStage)
            putString("statusMessage", state.statusMessage)
            putString("peerDeviceName", state.peerDeviceName)
            putArray("candidates", candidatesArr)
            putDouble("progress", state.progress.toDouble())
            putDouble("bytesTransferred", state.bytesTransferred.toDouble())
            putDouble("totalBytes", state.totalBytes.toDouble())
            putDouble("speedBps", state.speedBps)
            putInt("currentFileIndex", state.currentFileIndex)
            putInt("fileCount", state.fileCount)
            putString("savedDisplayPath", state.savedDisplayPath)
            putString("savedUri", state.savedUri)
            putBoolean("hasScreenCaptureConsent", state.hasScreenCaptureConsent)
            putBoolean("pendingOpenGestureShare", state.pendingOpenGestureShare)
            putArray("activeMediaList", mediaListArr)
            if (state.activeMedia != null) {
                putMap("activeMedia", mediaToMap(state.activeMedia))
            } else {
                putNull("activeMedia")
            }

            putBoolean("hasCameraPermission", hasCamera)
            putBoolean("hasOverlayPermission", hasOverlay)
            putBoolean("hasNotificationPermission", hasNotif)
            putBoolean("hasMediaPermission", hasMedia)
            putBoolean("hasAllFilesPermission", hasAllFiles)
            putBoolean("hasAccessibilityEnabled", hasA11y)
            putBoolean("supportsAutoAddTile", Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        }
    }

    private fun mediaToMap(m: ActiveMediaItem): WritableMap {
        return Arguments.createMap().apply {
            putString("uri", m.uriString)
            putString("name", m.name)
            putDouble("size", m.size.toDouble())
            putString("mimeType", m.mimeType)
            putString("source", m.source)
            putDouble("durationMs", m.durationMs.toDouble())
            putInt("pageCount", m.pageCount)
            putDouble("aspectRatio", m.aspectRatio.toDouble())
        }
    }
}
