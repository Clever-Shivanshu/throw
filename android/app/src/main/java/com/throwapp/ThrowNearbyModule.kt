package com.throwapp

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.location.LocationManagerCompat
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.BaseActivityEventListener
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.facebook.react.modules.core.PermissionAwareActivity
import com.facebook.react.modules.core.PermissionListener
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.BandwidthInfo
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionOptions
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionType
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.throwapp.crypto.ThrowDownloadsIO
import com.throwapp.crypto.ThrowE2eeCrypto
import com.throwapp.systemgesture.GestureSharePrefs
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import android.os.ConditionVariable
import kotlin.math.max

class ThrowNearbyModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    companion object {
        private const val MODULE_NAME = "ThrowNearby"
        private const val SERVICE_ID = "com.throwapp.THROW_V1"
        private const val PICK_FILES_REQUEST_CODE = 41001
        private const val PERMISSION_REQUEST_CODE = 41002
        private const val BT_ENABLE_REQUEST_CODE = 41003
        private const val WIFI_PANEL_REQUEST_CODE = 41004
        private const val STREAM_BUFFER_SIZE = 4 * 1024 * 1024 // 4 MB fast stream buffer
        private const val PROGRESS_EMIT_INTERVAL_MS = 70L
        private const val CONNECTION_TIMEOUT_MS = 25_000L
        private const val BANDWIDTH_UPGRADE_WAIT_MS = 850L
        private const val MAX_SUPPORTED_BYTES = 50L * 1024L * 1024L * 1024L
    }

    override fun getName(): String = MODULE_NAME

    private val connectionsClient: ConnectionsClient by lazy {
        Nearby.getConnectionsClient(reactContext)
    }

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val streamTxExecutor = Executors.newCachedThreadPool()
    private val streamRxExecutor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var e2eeKeyPair: KeyPair? = null
    @Volatile private var e2eeCtx: ThrowE2eeCrypto.SessionCipherContext? = null
    private val e2eeReadySignal = ConditionVariable(false)
    private var senderStreamThreadOut: PipedOutputStream? = null

    private var pickFilesPromise: Promise? = null
    private var permissionPromise: Promise? = null
    private var radioPopupPromise: Promise? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var connectionTimeoutRunnable: Runnable? = null
    private var upgradeWaitRunnable: Runnable? = null

    // Session state
    @Volatile private var currentRole: String = "idle" // idle | send | receive
    @Volatile private var currentStateSnapshot: String = "idle"
    @Volatile private var lastProgressFileName: String = ""
    @Volatile private var lastProgressValue: Double = 0.0
    @Volatile private var lastProgressSpeed: Double = 0.0
    @Volatile private var lastProgressEta: Double = 0.0
    @Volatile private var lastProgressBytes: Long = 0L
    @Volatile private var lastProgressTotalBytes: Long = 0L
    @Volatile private var lastProgressFileIndex: Int = 0
    @Volatile private var lastProgressFileCount: Int = 0
    @Volatile private var lastProgressFileBytes: Long = 0L
    @Volatile private var lastProgressFileTotal: Long = 0L
    @Volatile private var isConnecting: Boolean = false
    @Volatile private var connectedEndpointId: String? = null
    @Volatile private var connectedDeviceName: String? = null
    @Volatile private var activeSessionId: String? = null
    @Volatile private var activeFilePayloadId: Long? = null
    @Volatile private var sessionStartTimeMs: Long = 0L
    @Volatile private var lastProgressEmitMs: Long = 0L
    @Volatile private var isTransferCompleted: Boolean = false
    @Volatile private var isCancelling: Boolean = false
    @Volatile private var currentBandwidthQuality: Int = BandwidthInfo.Quality.UNKNOWN
    @Volatile private var sessionStartedSending: Boolean = false

    // Sender session queue
    private data class QueuedFile(
        val uri: Uri,
        val name: String,
        val size: Long,
        val mimeType: String
    )

    private val sendQueue = mutableListOf<QueuedFile>()
    private var currentSendIndex: Int = 0
    private var sessionTotalBytes: Long = 0L
    private var sessionCompletedBytes: Long = 0L
    private var senderPfd: ParcelFileDescriptor? = null
    private var awaitingSaveAckPayloadId: Long? = null

    // Receiver session state
    private data class IncomingFileMeta(
        val sessionId: String,
        val payloadId: Long,
        val fileIndex: Int,
        val fileCount: Int,
        val fileName: String,
        val fileSize: Long,
        val mimeType: String,
        val encryptedWireSize: Long = 0L
    )

    private data class SavedFileRecord(
        val fileName: String,
        val fileSize: Long,
        val savedUri: String,
        val displayPath: String,
        val mimeType: String
    )

    private var receiverSenderName: String = "Nearby Device"
    private var receiverExpectedCount: Int = 0
    private var receiverSessionTotalBytes: Long = 0L
    private var receiverCompletedBytes: Long = 0L
    private val incomingMetaByPayloadId = ConcurrentHashMap<Long, IncomingFileMeta>()
    private val incomingMetaSignals = ConcurrentHashMap<Long, ConditionVariable>()
    private val incomingShaByPayloadId = ConcurrentHashMap<Long, String>()
    private val incomingShaSignals = ConcurrentHashMap<Long, ConditionVariable>()
    private val streamVerifiedMap = ConcurrentHashMap<Long, SavedFileResult>()
    private val streamSuccessSet = ConcurrentHashMap.newKeySet<Long>()
    private val streamCompletedSet = ConcurrentHashMap.newKeySet<Long>()
    private val incomingPayloadById = ConcurrentHashMap<Long, Payload>()
    private val receivedSavedFiles = mutableListOf<SavedFileRecord>()

    private val activityEventListener = object : BaseActivityEventListener() {
        override fun onActivityResult(
            activity: Activity,
            requestCode: Int,
            resultCode: Int,
            data: Intent?
        ) {
            if (requestCode == BT_ENABLE_REQUEST_CODE) {
                val p = radioPopupPromise ?: return
                val wifiManager = reactContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val wifiEnabled = wifiManager?.isWifiEnabled == true
                val hotspotActive = isPersonalHotspotActive(wifiManager)
                if (!wifiEnabled && !hotspotActive) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            activity.startActivityForResult(
                                Intent(Settings.Panel.ACTION_WIFI),
                                WIFI_PANEL_REQUEST_CODE
                            )
                            return
                        } catch (_: Exception) {}
                    } else {
                        try {
                            @Suppress("DEPRECATION")
                            wifiManager?.isWifiEnabled = true
                        } catch (_: Exception) {}
                    }
                }
                radioPopupPromise = null
                p.resolve(buildRadioStateMap())
                return
            }

            if (requestCode == WIFI_PANEL_REQUEST_CODE) {
                val p = radioPopupPromise ?: return
                radioPopupPromise = null
                p.resolve(buildRadioStateMap())
                return
            }

            if (requestCode != PICK_FILES_REQUEST_CODE) return
            val promise = pickFilesPromise ?: return
            pickFilesPromise = null

            if (resultCode != Activity.RESULT_OK || data == null) {
                promise.reject("PICK_CANCELLED", "File selection cancelled")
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

            if (uris.isEmpty()) {
                promise.reject("PICK_CANCELLED", "No files selected")
                return
            }

            val takeFlags = data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            ioExecutor.execute {
                try {
                    val resultArray = Arguments.createArray()
                    for (uri in uris) {
                        try {
                            if (takeFlags != 0) {
                                reactContext.contentResolver.takePersistableUriPermission(uri, takeFlags)
                            }
                        } catch (_: Exception) {
                            // Temporary URI permission lasts for session
                        }
                        val meta = resolveFileMetadata(uri)
                        if (meta.size <= 0L) {
                            promise.reject(
                                "EMPTY_FILE",
                                "One of the selected files (${meta.name}) appears to be empty or unreadable."
                            )
                            return@execute
                        }
                        resultArray.pushMap(Arguments.createMap().apply {
                            putString("uri", uri.toString())
                            putString("name", meta.name)
                            putDouble("size", meta.size.toDouble())
                            putString("mimeType", meta.mimeType)
                        })
                    }
                    promise.resolve(resultArray)
                } catch (e: Exception) {
                    promise.reject("PICK_ERROR", e.message ?: "Failed to read selected files", e)
                }
            }
        }
    }

    init {
        reactContext.addActivityEventListener(activityEventListener)
    }

    override fun invalidate() {
        super.invalidate()
        resetInternalState(disconnectEndpoints = true)
        ioExecutor.shutdownNow()
        streamTxExecutor.shutdownNow()
        streamRxExecutor.shutdownNow()
    }

    @ReactMethod
    fun addListener(eventName: String) {
        // Required for NativeEventEmitter
    }

    @ReactMethod
    fun removeListeners(count: Int) {
        // Required for NativeEventEmitter
    }

    @ReactMethod
    fun getDeviceName(promise: Promise) {
        try {
            promise.resolve(resolveLocalDeviceName())
        } catch (_: Exception) {
            promise.resolve("Android Device")
        }
    }

    @ReactMethod
    fun setCustomDeviceName(name: String?, promise: Promise) {
        try {
            val resolved = GestureSharePrefs.setCustomDeviceName(reactContext, name)
            promise.resolve(resolved)
        } catch (e: Exception) {
            promise.reject("DEVICE_NAME_ERROR", e.message ?: "Unable to update device name", e)
        }
    }

    @ReactMethod
    fun getTransferHistory(promise: Promise) {
        try {
            val arr = GestureSharePrefs.getTransferHistoryJson(reactContext)
            val out = Arguments.createArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                out.pushMap(Arguments.createMap().apply {
                    putString("id", obj.optString("id"))
                    putString("direction", obj.optString("direction"))
                    putString("title", obj.optString("title"))
                    putString("subtitle", obj.optString("subtitle"))
                    putString("peerName", obj.optString("peerName"))
                    putDouble("size", obj.optDouble("size", 0.0))
                    putBoolean("viaAir", obj.optBoolean("viaAir", false))
                    putBoolean("viaAnywhere", obj.optBoolean("viaAnywhere", false))
                    putDouble("timestampMs", obj.optDouble("timestampMs", 0.0))
                    putString("uri", obj.optString("uri"))
                    putString("mimeType", obj.optString("mimeType", "*/*"))
                })
            }
            promise.resolve(out)
        } catch (e: Exception) {
            promise.reject("HISTORY_ERROR", e.message ?: "Unable to read history", e)
        }
    }

    @ReactMethod
    fun clearTransferHistory(promise: Promise) {
        try {
            GestureSharePrefs.clearTransferHistory(reactContext)
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun getEnvironmentStatus(promise: Promise) {
        try {
            val btManager = reactContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val btEnabled = btManager?.adapter?.isEnabled == true

            val wifiManager = reactContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val wifiEnabled = wifiManager?.isWifiEnabled == true
            val hotspotActive = isPersonalHotspotActive(wifiManager)

            val locManager = reactContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val locEnabled = if (locManager != null) {
                LocationManagerCompat.isLocationEnabled(locManager)
            } else {
                true
            }
            // Location services toggle is checked by Android Wi-Fi Direct / Nearby radio upgrades
            val locationRequired = true

            val required = getRequiredPermissionsList()
            val missing = Arguments.createArray()
            var allGranted = true
            for (perm in required) {
                if (ContextCompat.checkSelfPermission(reactContext, perm) != PackageManager.PERMISSION_GRANTED) {
                    allGranted = false
                    missing.pushString(perm)
                }
            }

            val map = Arguments.createMap().apply {
                putBoolean("bluetoothEnabled", btEnabled)
                putBoolean("wifiEnabled", wifiEnabled)
                putBoolean("hotspotActive", hotspotActive)
                putBoolean("locationEnabled", locEnabled)
                putBoolean("locationRequired", locationRequired)
                putBoolean("permissionsGranted", allGranted)
                putArray("missingPermissions", missing)
                putInt("sdkInt", Build.VERSION.SDK_INT)
                putString("deviceName", resolveLocalDeviceName())
            }
            promise.resolve(map)
        } catch (e: Exception) {
            promise.reject("ENV_ERROR", e.message ?: "Failed to inspect device environment", e)
        }
    }

    @ReactMethod
    fun requestRequiredPermissions(promise: Promise) {
        val activity = currentActivity
        if (activity !is PermissionAwareActivity) {
            promise.reject("NO_ACTIVITY", "Unable to access permission activity")
            return
        }

        val required = getRequiredPermissionsList()
        val missing = required.filter {
            ContextCompat.checkSelfPermission(reactContext, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            val result = Arguments.createMap().apply {
                putBoolean("granted", true)
                putArray("missing", Arguments.createArray())
            }
            promise.resolve(result)
            return
        }

        permissionPromise = promise
        val listener = PermissionListener { requestCode, permissions, grantResults ->
            if (requestCode != PERMISSION_REQUEST_CODE) return@PermissionListener false
            val p = permissionPromise
            permissionPromise = null
            val stillMissing = Arguments.createArray()
            var grantedAll = true
            for (i in permissions.indices) {
                if (grantResults.getOrNull(i) != PackageManager.PERMISSION_GRANTED) {
                    grantedAll = false
                    stillMissing.pushString(permissions[i])
                }
            }
            val res = Arguments.createMap().apply {
                putBoolean("granted", grantedAll)
                putArray("missing", stillMissing)
            }
            p?.resolve(res)
            true
        }

        activity.requestPermissions(missing.toTypedArray(), PERMISSION_REQUEST_CODE, listener)
    }

    @ReactMethod
    fun trySilentRadiosOnStart(promise: Promise) {
        try {
            com.throwapp.systemgesture.RadioStateManager.trySilentEnableFromService(reactContext)
        } catch (_: Exception) {}
        promise.resolve(buildRadioStateMap())
    }

    @ReactMethod
    fun consumePendingTransferRoute(promise: Promise) {
        val route = MainActivity.pendingNotificationRoute
        MainActivity.pendingNotificationRoute = null
        promise.resolve(route)
    }

    @ReactMethod
    fun getActiveSessionState(promise: Promise) {
        val bw = when (currentBandwidthQuality) {
            BandwidthInfo.Quality.HIGH -> "high"
            BandwidthInfo.Quality.MEDIUM -> "medium"
            BandwidthInfo.Quality.LOW -> "low"
            else -> "unknown"
        }
        val filesArr = Arguments.createArray()
        for (q in sendQueue) {
            filesArr.pushMap(Arguments.createMap().apply {
                putString("uri", q.uri.toString())
                putString("name", q.name)
                putDouble("size", q.size.toDouble())
                putString("mimeType", q.mimeType)
            })
        }
        val progressMap = if (currentStateSnapshot == "transferring" || currentStateSnapshot == "verifying") {
            Arguments.createMap().apply {
                putString("sessionId", activeSessionId ?: "")
                putString("role", currentRole)
                putInt("fileIndex", lastProgressFileIndex)
                putInt("fileCount", lastProgressFileCount)
                putString("fileName", lastProgressFileName)
                putDouble("fileBytesTransferred", lastProgressFileBytes.toDouble())
                putDouble("fileTotalBytes", lastProgressFileTotal.toDouble())
                putDouble("bytesTransferred", lastProgressBytes.toDouble())
                putDouble("totalBytes", lastProgressTotalBytes.toDouble())
                putDouble("progress", lastProgressValue)
                putDouble("speedBps", lastProgressSpeed)
                putDouble("etaSeconds", lastProgressEta)
            }
        } else {
            null
        }
        promise.resolve(Arguments.createMap().apply {
            putString("role", currentRole)
            putString("state", currentStateSnapshot)
            putString("peerName", connectedDeviceName ?: receiverSenderName)
            putString("bandwidth", bw)
            putArray("selectedFiles", filesArr)
            putMap("progress", progressMap)
        })
    }

    @ReactMethod
    fun ensureRadiosEnabledWithPopups(promise: Promise) {
        try {
            com.throwapp.systemgesture.RadioStateManager.trySilentEnableFromService(reactContext)
        } catch (_: Exception) {}
        val activity = currentActivity
        val btManager = reactContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val btEnabled = try {
            btManager?.adapter?.isEnabled == true
        } catch (_: SecurityException) {
            false
        }
        val wifiManager = reactContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiEnabled = wifiManager?.isWifiEnabled == true
        val hotspotActive = isPersonalHotspotActive(wifiManager)

        if ((btEnabled && (wifiEnabled || hotspotActive)) || activity == null) {
            promise.resolve(buildRadioStateMap())
            return
        }

        if (radioPopupPromise != null) {
            promise.resolve(buildRadioStateMap())
            return
        }

        val canLaunchBtPopup = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(reactContext, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

        if (!btEnabled && canLaunchBtPopup) {
            radioPopupPromise = promise
            try {
                activity.startActivityForResult(
                    Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE),
                    BT_ENABLE_REQUEST_CODE
                )
                return
            } catch (_: Exception) {
                radioPopupPromise = null
            }
        }

        if (!wifiEnabled && !hotspotActive) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                radioPopupPromise = promise
                try {
                    activity.startActivityForResult(
                        Intent(Settings.Panel.ACTION_WIFI),
                        WIFI_PANEL_REQUEST_CODE
                    )
                    return
                } catch (_: Exception) {
                    radioPopupPromise = null
                }
            } else {
                try {
                    @Suppress("DEPRECATION")
                    wifiManager?.isWifiEnabled = true
                } catch (_: Exception) {}
            }
        }

        promise.resolve(buildRadioStateMap())
    }

    private fun buildRadioStateMap(): WritableMap {
        val btManager = reactContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val btEnabled = try {
            btManager?.adapter?.isEnabled == true
        } catch (_: SecurityException) {
            false
        }
        val wifiManager = reactContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiEnabled = wifiManager?.isWifiEnabled == true
        val hotspotActive = isPersonalHotspotActive(wifiManager)
        return Arguments.createMap().apply {
            putBoolean("bluetoothEnabled", btEnabled)
            putBoolean("wifiEnabled", wifiEnabled)
            putBoolean("hotspotActive", hotspotActive)
        }
    }

    @ReactMethod
    fun openSettings(target: String, promise: Promise) {
        try {
            val intent = when (target) {
                "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
                "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                else -> Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", reactContext.packageName, null)
                )
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            reactContext.startActivity(intent)
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("SETTINGS_ERROR", e.message ?: "Unable to open settings", e)
        }
    }

    @ReactMethod
    fun pickFiles(promise: Promise) {
        val activity = currentActivity
        if (activity == null) {
            promise.reject("NO_ACTIVITY", "No active screen to open file picker")
            return
        }
        if (pickFilesPromise != null) {
            pickFilesPromise?.reject("PICK_CANCELLED", "Replaced by new picker request")
            pickFilesPromise = null
        }
        pickFilesPromise = promise

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            activity.startActivityForResult(intent, PICK_FILES_REQUEST_CODE)
        } catch (e: Exception) {
            pickFilesPromise = null
            promise.reject("PICK_ERROR", e.message ?: "Unable to launch Android file picker", e)
        }
    }

    @ReactMethod
    fun startDiscovery(promise: Promise) {
        try {
            com.throwapp.systemgesture.ThrowGestureShareService.coordinatorRef?.cancelSession()
        } catch (_: Exception) {}
        resetInternalState(disconnectEndpoints = true)
        currentRole = "send"

        val options = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT)
            .setLowPower(false)
            .build()

        mainHandler.postDelayed({
            if (currentRole != "send") {
                promise.resolve(false)
                return@postDelayed
            }
            connectionsClient.startDiscovery(SERVICE_ID, endpointDiscoveryCallback, options)
                .addOnSuccessListener {
                    emitState("discovering")
                    promise.resolve(true)
                }
                .addOnFailureListener { e ->
                    val raw = e.message ?: ""
                    if (raw.contains("8001")) {
                        try { connectionsClient.stopDiscovery() } catch (_: Exception) {}
                        connectionsClient.startDiscovery(SERVICE_ID, endpointDiscoveryCallback, options)
                            .addOnSuccessListener {
                                emitState("discovering")
                                promise.resolve(true)
                            }
                            .addOnFailureListener { e2 ->
                                currentRole = "idle"
                                val msg = mapNearbyException("Discovery failed", e2)
                                emitError("DISCOVERY_FAILED", msg)
                                promise.reject("DISCOVERY_FAILED", msg, e2)
                            }
                    } else {
                        currentRole = "idle"
                        val msg = mapNearbyException("Discovery failed", e)
                        emitError("DISCOVERY_FAILED", msg)
                        promise.reject("DISCOVERY_FAILED", msg, e)
                    }
                }
        }, 50L)
    }

    @ReactMethod
    fun stopDiscovery(promise: Promise) {
        try {
            connectionsClient.stopDiscovery()
            if (currentRole == "send" && connectedEndpointId == null && !isConnecting) {
                currentRole = "idle"
                emitState("idle")
            }
            promise.resolve(true)
        } catch (_: Exception) {
            promise.resolve(false)
        }
    }

    @ReactMethod
    fun startAdvertising(customName: String?, promise: Promise) {
        try {
            com.throwapp.systemgesture.ThrowGestureShareService.coordinatorRef?.cancelSession()
        } catch (_: Exception) {}
        resetInternalState(disconnectEndpoints = true)
        currentRole = "receive"
        val deviceName = customName?.takeIf { it.isNotBlank() } ?: resolveLocalDeviceName()

        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT)
            .setConnectionType(ConnectionType.DISRUPTIVE)
            .setLowPower(false)
            .build()

        mainHandler.postDelayed({
            if (currentRole != "receive") {
                promise.resolve(deviceName)
                return@postDelayed
            }
            connectionsClient.startAdvertising(
                deviceName,
                SERVICE_ID,
                connectionLifecycleCallback,
                options
            )
                .addOnSuccessListener {
                    emitState("advertising", Arguments.createMap().apply {
                        putString("deviceName", deviceName)
                    })
                    promise.resolve(deviceName)
                }
                .addOnFailureListener { e ->
                    val raw = e.message ?: ""
                    if (raw.contains("8002")) {
                        try { connectionsClient.stopAdvertising() } catch (_: Exception) {}
                        connectionsClient.startAdvertising(deviceName, SERVICE_ID, connectionLifecycleCallback, options)
                            .addOnSuccessListener {
                                emitState("advertising", Arguments.createMap().apply {
                                    putString("deviceName", deviceName)
                                })
                                promise.resolve(deviceName)
                            }
                            .addOnFailureListener { e2 ->
                                currentRole = "idle"
                                val msg = mapNearbyException("Failed to make device discoverable", e2)
                                emitError("ADVERTISE_FAILED", msg)
                                promise.reject("ADVERTISE_FAILED", msg, e2)
                            }
                    } else {
                        currentRole = "idle"
                        val msg = mapNearbyException("Failed to make device discoverable", e)
                        emitError("ADVERTISE_FAILED", msg)
                        promise.reject("ADVERTISE_FAILED", msg, e)
                    }
                }
        }, 50L)
    }

    @ReactMethod
    fun stopAll(promise: Promise) {
        resetInternalState(disconnectEndpoints = true)
        emitState("idle")
        promise.resolve(true)
    }

    @ReactMethod
    fun sendFilesToDevice(
        endpointId: String,
        targetDeviceName: String,
        filesArray: ReadableArray,
        promise: Promise
    ) {
        if (isConnecting || connectedEndpointId != null) {
            promise.reject("ALREADY_CONNECTING", "A connection is already in progress.")
            return
        }

        val parsedQueue = mutableListOf<QueuedFile>()
        var totalBytes = 0L
        for (i in 0 until filesArray.size()) {
            val map = filesArray.getMap(i) ?: continue
            val uriStr = map.getString("uri") ?: continue
            val name = map.getString("name") ?: "file"
            val size = map.getDouble("size").toLong()
            val mime = map.getString("mimeType") ?: "application/octet-stream"
            val parsedUri = try {
                Uri.parse(uriStr)
            } catch (_: Exception) {
                null
            } ?: continue

            if (size <= 0L || size > MAX_SUPPORTED_BYTES) {
                promise.reject("INVALID_SIZE", "Invalid file size for $name")
                return
            }
            totalBytes += size
            parsedQueue.add(
                QueuedFile(
                    uri = parsedUri,
                    name = sanitizeFileName(name),
                    size = size,
                    mimeType = mime.ifBlank { "application/octet-stream" }
                )
            )
        }

        if (parsedQueue.isEmpty()) {
            promise.reject("NO_FILES", "Please select at least one valid file.")
            return
        }

        currentRole = "send"
        isConnecting = true
        isTransferCompleted = false
        isCancelling = false
        sessionStartedSending = false
        currentBandwidthQuality = BandwidthInfo.Quality.UNKNOWN

        sendQueue.clear()
        sendQueue.addAll(parsedQueue)
        currentSendIndex = 0
        sessionTotalBytes = totalBytes
        sessionCompletedBytes = 0L
        awaitingSaveAckPayloadId = null

        val sessionId = UUID.randomUUID().toString()
        activeSessionId = sessionId
        connectedDeviceName = targetDeviceName

        acquireTransferLocks()
        emitState("connecting", Arguments.createMap().apply {
            putString("endpointId", endpointId)
            putString("deviceName", targetDeviceName)
            putString("sessionId", sessionId)
        })

        scheduleConnectionTimeout(targetDeviceName)

        val connectionOptions = ConnectionOptions.Builder()
            .setConnectionType(ConnectionType.DISRUPTIVE)
            .setLowPower(false)
            .build()

        // Stop discovery cleanly BEFORE requesting connection to avoid radio/Bluetooth clash
        try {
            connectionsClient.stopDiscovery()
        } catch (_: Exception) {}

        mainHandler.postDelayed({
            if (isCancelling || !isConnecting) return@postDelayed

            connectionsClient.requestConnection(
                resolveLocalDeviceName(),
                endpointId,
                connectionLifecycleCallback,
                connectionOptions
            )
                .addOnSuccessListener {
                    promise.resolve(sessionId)
                }
                .addOnFailureListener { e ->
                    cancelConnectionTimeout()
                    releaseTransferLocks()
                    val msg = mapNearbyException("Could not connect to $targetDeviceName", e)
                    emitError("CONNECTION_FAILED", msg)
                    resetInternalState(disconnectEndpoints = true)
                    promise.reject("CONNECTION_FAILED", msg, e)
                }
        }, 80L)
    }

    @ReactMethod
    fun cancelTransfer(promise: Promise) {
        isCancelling = true
        val endpointId = connectedEndpointId
        val payloadId = activeFilePayloadId
        val sessionId = activeSessionId

        if (payloadId != null) {
            try {
                connectionsClient.cancelPayload(payloadId)
            } catch (_: Exception) {}
        }
        if (endpointId != null && sessionId != null) {
            sendControlMessage(endpointId, JSONObject().apply {
                put("type", "FILE_CANCEL")
                put("sessionId", sessionId)
            })
        }
        resetInternalState(disconnectEndpoints = true)
        emitState("idle")
        promise.resolve(true)
    }

    @ReactMethod
    fun openReceivedFile(uriString: String, mimeType: String?, promise: Promise) {
        try {
            val uri = Uri.parse(uriString)
            val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
                ?: reactContext.contentResolver.getType(uri)
                ?: "*/*"

            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, resolvedMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(viewIntent)
            promise.resolve(true)
        } catch (_: ActivityNotFoundException) {
            promise.reject(
                "NO_VIEWER",
                "No app found to open this file type. It is saved in Downloads/THROW."
            )
        } catch (e: Exception) {
            promise.reject("OPEN_FAILED", e.message ?: "Unable to open file", e)
        }
    }

    // ------------------------------------------------------------------------
    // Nearby Connections Callbacks
    // ------------------------------------------------------------------------

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (info.serviceId != SERVICE_ID) return
            val map = Arguments.createMap().apply {
                putString("endpointId", endpointId)
                putString("deviceName", info.endpointName)
            }
            emitEvent("onDeviceFound", map)
        }

        override fun onEndpointLost(endpointId: String) {
            val map = Arguments.createMap().apply {
                putString("endpointId", endpointId)
            }
            emitEvent("onDeviceLost", map)
        }
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            // Prevent duplicate connections or connections outside active role
            if (currentRole != "receive" && currentRole != "send") {
                connectionsClient.rejectConnection(endpointId)
                return
            }
            if (connectedEndpointId != null && connectedEndpointId != endpointId) {
                connectionsClient.rejectConnection(endpointId)
                return
            }

            connectedEndpointId = endpointId
            connectedDeviceName = connectionInfo.endpointName

            if (currentRole == "receive") {
                // Stop advertising immediately to prevent duplicate peer connections
                try {
                    connectionsClient.stopAdvertising()
                } catch (_: Exception) {}
                acquireTransferLocks()
                emitState("connecting", Arguments.createMap().apply {
                    putString("endpointId", endpointId)
                    putString("deviceName", connectionInfo.endpointName)
                })
            }

            // Programmatically accept Nearby connection without Bluetooth pairing dialogs
            connectionsClient.acceptConnection(endpointId, payloadCallback)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            cancelConnectionTimeout()
            isConnecting = false

            if (result.status.isSuccess) {
                connectedEndpointId = endpointId
                val kp = ThrowE2eeCrypto.generateEphemeralKeyPair()
                e2eeKeyPair = kp
                e2eeCtx = null
                e2eeReadySignal.close()
                sendRawHandshakeBytes(endpointId, JSONObject().apply {
                    put("type", "E2EE_HELLO")
                    put("pub", ThrowE2eeCrypto.encodePublicKey(kp.public))
                })
                if (currentRole == "send") {
                    // Briefly allow Nearby to complete high-bandwidth Wi-Fi upgrade before blasting large files
                    scheduleBandwidthUpgradeAndSend(endpointId)
                } else if (currentRole == "receive") {
                    emitState("connected", Arguments.createMap().apply {
                        putString("endpointId", endpointId)
                        putString("deviceName", connectedDeviceName)
                    })
                }
            } else {
                releaseTransferLocks()
                val msg = when (result.status.statusCode) {
                    ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED ->
                        "Connection was rejected by the other device."
                    ConnectionsStatusCodes.STATUS_BLUETOOTH_ERROR ->
                        "Bluetooth/Wi-Fi radio error. Ensure both devices have Wi-Fi & Bluetooth on and try again."
                    ConnectionsStatusCodes.MISSING_SETTING_LOCATION_MUST_BE_ON ->
                        "Location services must be enabled on both devices for local Wi-Fi transfer."
                    ConnectionsStatusCodes.STATUS_ERROR ->
                        "Failed to establish local connection. Keep both phones nearby and retry."
                    else -> "Connection failed (${result.status.statusCode})."
                }
                emitError("CONNECTION_FAILED", msg)
                resetInternalState(disconnectEndpoints = true)
            }
        }

        override fun onBandwidthChanged(endpointId: String, bandwidthInfo: BandwidthInfo) {
            if (connectedEndpointId != endpointId) return
            currentBandwidthQuality = bandwidthInfo.quality
            val label = when (bandwidthInfo.quality) {
                BandwidthInfo.Quality.HIGH -> "high"
                BandwidthInfo.Quality.MEDIUM -> "medium"
                BandwidthInfo.Quality.LOW -> "low"
                else -> "unknown"
            }
            emitEvent("onBandwidthChanged", Arguments.createMap().apply {
                putString("quality", label)
            })

            if (currentRole == "send" &&
                (bandwidthInfo.quality == BandwidthInfo.Quality.HIGH ||
                    bandwidthInfo.quality == BandwidthInfo.Quality.MEDIUM) &&
                !sessionStartedSending &&
                !isCancelling
            ) {
                cancelUpgradeWait()
                startSessionTransfer(endpointId)
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (connectedEndpointId != endpointId) return
            connectedEndpointId = null
            cancelConnectionTimeout()
            cancelUpgradeWait()

            if (!isTransferCompleted && !isCancelling && (activeSessionId != null || currentRole == "receive")) {
                releaseTransferLocks()
                emitError(
                    "DISCONNECTED",
                    "Connection lost during transfer. Incomplete files were not saved."
                )
                resetInternalState(disconnectEndpoints = false)
            }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val bytes = payload.asBytes() ?: return
                    val jsonStr = String(bytes, StandardCharsets.UTF_8)
                    handleControlMessage(endpointId, jsonStr)
                }

                Payload.Type.FILE -> {
                    if (currentRole != "receive" || connectedEndpointId != endpointId) {
                        try {
                            connectionsClient.cancelPayload(payload.id)
                            connectionsClient.disconnectFromEndpoint(endpointId)
                        } catch (_: Exception) {}
                        deleteTempPayloadFile(payload)
                        return
                    }

                    activeFilePayloadId = payload.id
                    incomingPayloadById[payload.id] = payload
                    if (sessionStartTimeMs == 0L) {
                        sessionStartTimeMs = System.currentTimeMillis()
                    }
                }

                Payload.Type.STREAM -> {
                    if (currentRole != "receive" || connectedEndpointId != endpointId) {
                        try {
                            connectionsClient.cancelPayload(payload.id)
                            connectionsClient.disconnectFromEndpoint(endpointId)
                        } catch (_: Exception) {}
                        return
                    }
                    activeFilePayloadId = payload.id
                    if (sessionStartTimeMs == 0L) {
                        sessionStartTimeMs = System.currentTimeMillis()
                    }
                    handleIncomingEncryptedStream(endpointId, payload)
                }

                else -> {}
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val trackedId = activeFilePayloadId ?: return
            if (update.payloadId != trackedId) return

            if (currentRole == "send") {
                val currentFile = sendQueue.getOrNull(currentSendIndex) ?: return
                val expectedWire = currentFile.size + ((currentFile.size + 65535L) / 65536L) * 28L + 4L
                val fileTotal = when {
                    update.totalBytes > 0L -> update.totalBytes
                    expectedWire > 0L -> expectedWire
                    else -> currentFile.size
                }

                when (update.status) {
                    PayloadTransferUpdate.Status.IN_PROGRESS -> {
                        val now = System.currentTimeMillis()
                        val scaledTransferred = if (fileTotal > 0L) {
                            ((update.bytesTransferred.toDouble() / fileTotal.toDouble()) * currentFile.size).toLong().coerceIn(0L, currentFile.size)
                        } else {
                            update.bytesTransferred
                        }
                        if (now - lastProgressEmitMs >= PROGRESS_EMIT_INTERVAL_MS || scaledTransferred >= currentFile.size) {
                            lastProgressEmitMs = now
                            emitProgress(
                                role = "send",
                                fileIndex = currentSendIndex,
                                fileCount = sendQueue.size,
                                fileName = currentFile.name,
                                fileTransferred = scaledTransferred,
                                fileTotal = currentFile.size,
                                sessionCompleted = sessionCompletedBytes,
                                sessionTotal = sessionTotalBytes
                            )
                        }
                    }

                    PayloadTransferUpdate.Status.SUCCESS -> {
                        closeSenderDescriptor()
                        awaitingSaveAckPayloadId = trackedId
                        emitProgress(
                            role = "send",
                            fileIndex = currentSendIndex,
                            fileCount = sendQueue.size,
                            fileName = currentFile.name,
                            fileTransferred = currentFile.size,
                            fileTotal = currentFile.size,
                            sessionCompleted = sessionCompletedBytes,
                            sessionTotal = sessionTotalBytes
                        )
                    }

                    PayloadTransferUpdate.Status.FAILURE -> {
                        closeSenderDescriptor()
                        releaseTransferLocks()
                        if (!isCancelling) {
                            emitError(
                                "TRANSFER_FAILED",
                                "Transfer interrupted. Keep both devices close and try again."
                            )
                        }
                        resetInternalState(disconnectEndpoints = true)
                    }

                    PayloadTransferUpdate.Status.CANCELED -> {
                        closeSenderDescriptor()
                        releaseTransferLocks()
                        if (!isCancelling && !isTransferCompleted) {
                            emitError("TRANSFER_CANCELLED", "Transfer was cancelled.")
                        }
                        resetInternalState(disconnectEndpoints = true)
                    }
                }
            } else if (currentRole == "receive") {
                val meta = incomingMetaByPayloadId[trackedId]
                val plainTotal = meta?.fileSize ?: 0L
                val wireTotal = when {
                    update.totalBytes > 0L -> update.totalBytes
                    meta != null && meta.encryptedWireSize > 0L -> meta.encryptedWireSize
                    else -> plainTotal
                }
                val fileCount = max(1, meta?.fileCount ?: receiverExpectedCount)
                val fileIndex = meta?.fileIndex ?: receivedSavedFiles.size
                val fileName = meta?.fileName ?: "Incoming file"
                val totalSession = if (receiverSessionTotalBytes > 0L) receiverSessionTotalBytes else plainTotal

                when (update.status) {
                    PayloadTransferUpdate.Status.IN_PROGRESS -> {
                        val now = System.currentTimeMillis()
                        val scaledTransferred = if (wireTotal > 0L && plainTotal > 0L) {
                            ((update.bytesTransferred.toDouble() / wireTotal.toDouble()) * plainTotal).toLong().coerceIn(0L, plainTotal)
                        } else {
                            update.bytesTransferred
                        }
                        if (now - lastProgressEmitMs >= PROGRESS_EMIT_INTERVAL_MS || (plainTotal > 0L && scaledTransferred >= plainTotal)) {
                            lastProgressEmitMs = now
                            emitProgress(
                                role = "receive",
                                fileIndex = fileIndex,
                                fileCount = fileCount,
                                fileName = fileName,
                                fileTransferred = scaledTransferred,
                                fileTotal = plainTotal,
                                sessionCompleted = receiverCompletedBytes,
                                sessionTotal = totalSession
                            )
                        }
                    }

                    PayloadTransferUpdate.Status.SUCCESS -> {
                        emitProgress(
                            role = "receive",
                            fileIndex = fileIndex,
                            fileCount = fileCount,
                            fileName = fileName,
                            fileTransferred = plainTotal,
                            fileTotal = plainTotal,
                            sessionCompleted = receiverCompletedBytes,
                            sessionTotal = totalSession
                        )
                        if (incomingPayloadById.containsKey(trackedId)) {
                            finalizeReceivedFile(endpointId, trackedId)
                        } else {
                            streamSuccessSet.add(trackedId)
                            tryCompleteStreamPayload(endpointId, trackedId)
                        }
                    }

                    PayloadTransferUpdate.Status.FAILURE -> {
                        deleteTempPayloadFile(incomingPayloadById.remove(trackedId))
                        releaseTransferLocks()
                        if (!isCancelling) {
                            emitError(
                                "TRANSFER_FAILED",
                                "Incoming transfer interrupted. Incomplete files were not saved."
                            )
                        }
                        resetInternalState(disconnectEndpoints = true)
                    }

                    PayloadTransferUpdate.Status.CANCELED -> {
                        deleteTempPayloadFile(incomingPayloadById.remove(trackedId))
                        releaseTransferLocks()
                        if (!isCancelling && !isTransferCompleted) {
                            emitError("TRANSFER_CANCELLED", "Transfer was cancelled.")
                        }
                        resetInternalState(disconnectEndpoints = true)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Control Protocol & File Streaming
    // ------------------------------------------------------------------------

    private fun handleControlMessage(endpointId: String, rawJson: String) {
        val rawObj = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return
        }

        if (rawObj.optInt("e2ee", 0) == 0 && rawObj.optString("type") == "E2EE_HELLO") {
            if (connectedEndpointId != endpointId) return
            val remotePubB64 = rawObj.optString("pub", "")
            val kp = e2eeKeyPair
            if (remotePubB64.isNotBlank() && kp != null) {
                try {
                    e2eeCtx = ThrowE2eeCrypto.deriveSessionContext(
                        localPrivateKey = kp.private,
                        localPublicKey = kp.public,
                        remotePublicKey = ThrowE2eeCrypto.decodePublicKey(remotePubB64),
                        contextTag = "THROW-NEARBY-V1"
                    )
                    e2eeReadySignal.open()
                } catch (_: Exception) {}
            }
            return
        }

        val obj = try {
            val ctx = e2eeCtx ?: throw SecurityException("Encrypted control received before E2EE handshake")
            ThrowE2eeCrypto.decryptControlJson(ctx, rawJson)
        } catch (_: Exception) {
            return
        }

        when (obj.optString("type")) {
            "SESSION_START" -> {
                if (currentRole != "receive" || connectedEndpointId != endpointId) return
                val sessionId = obj.optString("sessionId")
                val senderName = obj.optString("senderName", connectedDeviceName ?: "Nearby Device")
                val fileCount = obj.optInt("fileCount", 1)
                val totalBytes = obj.optLong("totalBytes", 0L)

                if (sessionId.isBlank() || fileCount <= 0 || totalBytes <= 0L || totalBytes > MAX_SUPPORTED_BYTES * 20) {
                    emitError("INVALID_METADATA", "Rejected incoming session with invalid metadata.")
                    resetInternalState(disconnectEndpoints = true)
                    return
                }

                activeSessionId = sessionId
                receiverSenderName = senderName.take(64)
                receiverExpectedCount = fileCount
                receiverSessionTotalBytes = totalBytes
                receiverCompletedBytes = 0L
                receivedSavedFiles.clear()
                incomingMetaByPayloadId.clear()
                sessionStartTimeMs = System.currentTimeMillis()
                lastProgressEmitMs = 0L
                isTransferCompleted = false
                isCancelling = false

                emitState("transferring", Arguments.createMap().apply {
                    putString("sessionId", sessionId)
                    putString("deviceName", receiverSenderName)
                    putInt("fileCount", fileCount)
                    putDouble("totalBytes", totalBytes.toDouble())
                })
            }

            "FILE_META" -> {
                if (currentRole != "receive" || connectedEndpointId != endpointId) return
                val sessionId = obj.optString("sessionId")
                val payloadId = obj.optLong("payloadId", -1L)
                val fileIndex = obj.optInt("fileIndex", 0)
                val fileCount = obj.optInt("fileCount", max(1, receiverExpectedCount))
                val rawName = obj.optString("fileName")
                val fileSize = obj.optLong("fileSize", -1L)
                val mimeType = obj.optString("mimeType", "application/octet-stream")

                if (payloadId == -1L || rawName.isBlank() || fileSize <= 0L || fileSize > MAX_SUPPORTED_BYTES) {
                    emitError("INVALID_METADATA", "Rejected file with invalid metadata.")
                    resetInternalState(disconnectEndpoints = true)
                    return
                }

                val safeName = sanitizeFileName(rawName)
                val safeMime = mimeType.ifBlank { "application/octet-stream" }
                val encryptedWireSize = obj.optLong("encryptedWireSize", 0L)
                incomingMetaByPayloadId[payloadId] = IncomingFileMeta(
                    sessionId = sessionId.ifBlank { activeSessionId ?: "" },
                    payloadId = payloadId,
                    fileIndex = fileIndex,
                    fileCount = fileCount,
                    fileName = safeName,
                    fileSize = fileSize,
                    mimeType = safeMime,
                    encryptedWireSize = encryptedWireSize
                )
                incomingMetaSignals.getOrPut(payloadId) { ConditionVariable(false) }.open()

                emitState("transferring", Arguments.createMap().apply {
                    putString("sessionId", activeSessionId)
                    putString("deviceName", receiverSenderName)
                    putString("fileName", safeName)
                    putDouble("fileSize", fileSize.toDouble())
                    putInt("fileIndex", fileIndex)
                    putInt("fileCount", fileCount)
                })
            }

            "FILE_SAVED" -> {
                if (currentRole != "send" || connectedEndpointId != endpointId) return
                val sessionId = obj.optString("sessionId")
                val payloadId = obj.optLong("payloadId", -1L)
                if (sessionId != activeSessionId) return
                if (awaitingSaveAckPayloadId != null && payloadId != -1L && awaitingSaveAckPayloadId != payloadId) {
                    return
                }

                val finishedFile = sendQueue.getOrNull(currentSendIndex)
                if (finishedFile != null) {
                    sessionCompletedBytes += finishedFile.size
                }
                awaitingSaveAckPayloadId = null
                currentSendIndex++

                if (currentSendIndex < sendQueue.size) {
                    sendNextFileInQueue(endpointId)
                } else {
                    isTransferCompleted = true
                    val durationMs = max(1L, System.currentTimeMillis() - sessionStartTimeMs)
                    releaseTransferLocks()

                    val filesOut = Arguments.createArray()
                    for (f in sendQueue) {
                        filesOut.pushMap(Arguments.createMap().apply {
                            putString("name", f.name)
                            putDouble("size", f.size.toDouble())
                            putString("mimeType", f.mimeType)
                        })
                    }

                    val firstName = if (sendQueue.size == 1) {
                        sendQueue.first().name
                    } else {
                        "${sendQueue.size} files (${sendQueue.firstOrNull()?.name ?: "bundle"})"
                    }
                    GestureSharePrefs.appendTransferHistory(
                        context = reactContext,
                        direction = "sent",
                        title = firstName,
                        peerName = connectedDeviceName ?: "Nearby device",
                        size = sessionTotalBytes,
                        viaAir = false
                    )

                    emitState("completed", Arguments.createMap().apply {
                        putString("sessionId", activeSessionId)
                        putInt("fileCount", sendQueue.size)
                        putDouble("totalBytes", sessionTotalBytes.toDouble())
                        putDouble("durationMs", durationMs.toDouble())
                        putArray("files", filesOut)
                    })

                    try {
                        connectionsClient.disconnectFromEndpoint(endpointId)
                    } catch (_: Exception) {}
                    connectedEndpointId = null
                }
            }

            "FILE_SHA256" -> {
                if (currentRole != "receive" || connectedEndpointId != endpointId) return
                val payloadId = obj.optLong("payloadId", -1L)
                val sha = obj.optString("sha256", "")
                if (payloadId != -1L && sha.isNotBlank()) {
                    incomingShaByPayloadId[payloadId] = sha
                    incomingShaSignals.getOrPut(payloadId) { ConditionVariable(false) }.open()
                }
            }

            "FILE_CANCEL" -> {
                if (!isTransferCompleted) {
                    isCancelling = true
                    releaseTransferLocks()
                    closeSenderDescriptor()
                    cleanupAllTempPayloads()
                    emitError("PEER_CANCELLED", "The other device cancelled the transfer.")
                    resetInternalState(disconnectEndpoints = true)
                }
            }
        }
    }

    private fun scheduleConnectionTimeout(targetDeviceName: String) {
        cancelConnectionTimeout()
        val runnable = Runnable {
            if (isConnecting && !isCancelling) {
                releaseTransferLocks()
                emitError(
                    "CONNECTION_TIMEOUT",
                    "Connection to $targetDeviceName timed out. Keep both devices close, turn Location ON, and ensure Wi-Fi/Bluetooth are enabled."
                )
                resetInternalState(disconnectEndpoints = true)
            }
        }
        connectionTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, CONNECTION_TIMEOUT_MS)
    }

    private fun cancelConnectionTimeout() {
        connectionTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        connectionTimeoutRunnable = null
    }

    private fun scheduleBandwidthUpgradeAndSend(endpointId: String) {
        if (currentBandwidthQuality == BandwidthInfo.Quality.HIGH) {
            startSessionTransfer(endpointId)
            return
        }
        cancelUpgradeWait()
        val runnable = Runnable {
            if (!sessionStartedSending && !isCancelling && connectedEndpointId == endpointId) {
                startSessionTransfer(endpointId)
            }
        }
        upgradeWaitRunnable = runnable
        mainHandler.postDelayed(runnable, BANDWIDTH_UPGRADE_WAIT_MS)
    }

    private fun cancelUpgradeWait() {
        upgradeWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        upgradeWaitRunnable = null
    }

    private fun startSessionTransfer(endpointId: String) {
        if (sessionStartedSending || isCancelling) return
        sessionStartedSending = true
        sessionStartTimeMs = System.currentTimeMillis()
        lastProgressEmitMs = 0L

        ioExecutor.execute {
            if (e2eeCtx == null) {
                e2eeReadySignal.block(6000L)
            }
            if (isCancelling || connectedEndpointId != endpointId) return@execute
            if (e2eeCtx == null) {
                releaseTransferLocks()
                emitError("E2EE_FAILED", "Unable to establish E2EE encryption keys with receiver.")
                resetInternalState(disconnectEndpoints = true)
                return@execute
            }

            sendControlMessage(endpointId, JSONObject().apply {
                put("type", "SESSION_START")
                put("sessionId", activeSessionId)
                put("senderName", resolveLocalDeviceName())
                put("fileCount", sendQueue.size)
                put("totalBytes", sessionTotalBytes)
            })

            sendNextFileInQueue(endpointId)
        }
    }

    private fun sendNextFileInQueue(endpointId: String) {
        val fileIndex = currentSendIndex
        val file = sendQueue.getOrNull(fileIndex) ?: return
        val ctx = e2eeCtx ?: run {
            emitError("E2EE_FAILED", "Missing encryption context.")
            resetInternalState(disconnectEndpoints = true)
            return
        }

        ioExecutor.execute {
            try {
                val plainIn = reactContext.contentResolver.openInputStream(file.uri)
                    ?: throw IllegalStateException("Unable to open ${file.name} for reading.")
                val pipedIn = PipedInputStream(512 * 1024)
                val pipedOut = PipedOutputStream(pipedIn)
                senderStreamThreadOut = pipedOut

                val streamPayload = Payload.fromStream(pipedIn)
                val payloadId = streamPayload.id
                activeFilePayloadId = payloadId

                val encryptedWireSize = file.size + ((file.size + 65535L) / 65536L) * 28L + 4L
                sendControlMessage(endpointId, JSONObject().apply {
                    put("type", "FILE_META")
                    put("sessionId", activeSessionId)
                    put("payloadId", payloadId)
                    put("fileIndex", fileIndex)
                    put("fileCount", sendQueue.size)
                    put("fileName", file.name)
                    put("fileSize", file.size)
                    put("encryptedWireSize", encryptedWireSize)
                    put("mimeType", file.mimeType)
                })

                emitState("transferring", Arguments.createMap().apply {
                    putString("sessionId", activeSessionId)
                    putString("fileName", file.name)
                    putDouble("fileSize", file.size.toDouble())
                    putInt("fileIndex", fileIndex)
                    putInt("fileCount", sendQueue.size)
                    putDouble("totalBytes", sessionTotalBytes.toDouble())
                    putString("deviceName", connectedDeviceName)
                })

                streamTxExecutor.execute {
                    try {
                        plainIn.use { inp ->
                            BufferedOutputStream(pipedOut, 256 * 1024).use { encOut ->
                                val (_, sha256) = ThrowE2eeCrypto.writeEncryptedStream(
                                    ctx = ctx,
                                    fileIndex = fileIndex,
                                    plainInput = inp,
                                    encryptedOut = encOut,
                                    chunkSize = 64 * 1024
                                )
                                sendControlMessage(endpointId, JSONObject().apply {
                                    put("type", "FILE_SHA256")
                                    put("sessionId", activeSessionId)
                                    put("payloadId", payloadId)
                                    put("sha256", sha256)
                                })
                            }
                        }
                    } catch (_: Exception) {
                        try { plainIn.close() } catch (_: Exception) {}
                        try { pipedOut.close() } catch (_: Exception) {}
                    }
                }

                connectionsClient.sendPayload(endpointId, streamPayload)
                    .addOnFailureListener { e ->
                        closeSenderDescriptor()
                        releaseTransferLocks()
                        val msg = mapNearbyException("Failed to send ${file.name}", e)
                        emitError("SEND_FAILED", msg)
                        resetInternalState(disconnectEndpoints = true)
                    }
            } catch (e: Exception) {
                closeSenderDescriptor()
                releaseTransferLocks()
                emitError("READ_FAILED", e.message ?: "Unable to read ${file.name} for transfer.")
                resetInternalState(disconnectEndpoints = true)
            }
        }
    }

    private fun handleIncomingEncryptedStream(endpointId: String, payload: Payload) {
        val payloadId = payload.id
        streamRxExecutor.execute {
            var pending: ThrowDownloadsIO.PendingTarget? = null
            try {
                val metaSignal = incomingMetaSignals.getOrPut(payloadId) { ConditionVariable(false) }
                if (!incomingMetaByPayloadId.containsKey(payloadId)) {
                    metaSignal.block(6000L)
                }
                val meta = incomingMetaByPayloadId[payloadId]
                    ?: throw IllegalStateException("Missing encrypted file metadata.")
                val ctx = e2eeCtx
                    ?: throw IllegalStateException("Missing E2EE session context.")
                val streamIn = payload.asStream()?.asInputStream()
                    ?: throw IllegalStateException("Incoming payload stream unavailable.")

                pending = ThrowDownloadsIO.openPendingDownload(reactContext, meta.fileName, meta.mimeType)
                val (plainBytes, actualSha) = streamIn.use { inp ->
                    ThrowE2eeCrypto.readAndDecryptStream(
                        ctx = ctx,
                        fileIndex = meta.fileIndex,
                        encryptedIn = inp,
                        plainOut = pending!!.outStream
                    )
                }

                if (meta.fileSize > 0L && plainBytes != meta.fileSize) {
                    throw IllegalStateException("Decrypted size mismatch ($plainBytes / ${meta.fileSize}).")
                }

                val shaSignal = incomingShaSignals.getOrPut(payloadId) { ConditionVariable(false) }
                if (!incomingShaByPayloadId.containsKey(payloadId)) {
                    shaSignal.block(4000L)
                }
                val expectedSha = incomingShaByPayloadId[payloadId]
                if (!expectedSha.isNullOrBlank() && !actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IllegalStateException("End-to-end SHA-256 verification failed.")
                }

                val finalized = ThrowDownloadsIO.finalizePendingDownload(reactContext, pending)
                pending = null

                streamVerifiedMap[payloadId] = SavedFileResult(
                    uriString = finalized.uriString,
                    displayPath = finalized.displayPath,
                    actualName = finalized.actualName,
                    bytesWritten = plainBytes
                )
                tryCompleteStreamPayload(endpointId, payloadId)
            } catch (e: Exception) {
                ThrowDownloadsIO.abortPendingDownload(reactContext, pending)
                releaseTransferLocks()
                if (!isCancelling) {
                    emitError("DECRYPT_OR_SAVE_FAILED", e.message ?: "Encrypted transfer verification failed.")
                    resetInternalState(disconnectEndpoints = true)
                }
            }
        }
    }

    @Synchronized
    private fun tryCompleteStreamPayload(endpointId: String, payloadId: Long) {
        if (!streamSuccessSet.contains(payloadId)) return
        val saved = streamVerifiedMap[payloadId] ?: return
        if (!streamCompletedSet.add(payloadId)) return
        val meta = incomingMetaByPayloadId.remove(payloadId)
        streamVerifiedMap.remove(payloadId)
        val mimeType = meta?.mimeType ?: "application/octet-stream"
        val sessionId = meta?.sessionId ?: activeSessionId ?: ""
        val fileIndex = meta?.fileIndex ?: receivedSavedFiles.size
        val fileCount = max(1, meta?.fileCount ?: receiverExpectedCount)

        completeSavedFileRecord(endpointId, payloadId, sessionId, fileIndex, fileCount, mimeType, saved)
    }

    private fun completeSavedFileRecord(
        endpointId: String,
        payloadId: Long,
        sessionId: String,
        fileIndex: Int,
        fileCount: Int,
        mimeType: String,
        saved: SavedFileResult
    ) {
        receiverCompletedBytes += saved.bytesWritten
        receivedSavedFiles.add(
            SavedFileRecord(
                fileName = saved.actualName,
                fileSize = saved.bytesWritten,
                savedUri = saved.uriString,
                displayPath = saved.displayPath,
                mimeType = mimeType
            )
        )

        sendControlMessage(endpointId, JSONObject().apply {
            put("type", "FILE_SAVED")
            put("sessionId", sessionId)
            put("payloadId", payloadId)
            put("fileIndex", fileIndex)
            put("verifiedBytes", saved.bytesWritten)
        })

        if (receivedSavedFiles.size >= fileCount) {
            isTransferCompleted = true
            val durationMs = max(1L, System.currentTimeMillis() - sessionStartTimeMs)
            releaseTransferLocks()

            val filesOut = Arguments.createArray()
            for (rec in receivedSavedFiles) {
                filesOut.pushMap(Arguments.createMap().apply {
                    putString("fileName", rec.fileName)
                    putDouble("fileSize", rec.fileSize.toDouble())
                    putString("savedUri", rec.savedUri)
                    putString("displayPath", rec.displayPath)
                    putString("mimeType", rec.mimeType)
                })
            }

            val last = receivedSavedFiles.last()
            val first = receivedSavedFiles.first()
            GestureSharePrefs.appendTransferHistory(
                context = reactContext,
                direction = "received",
                title = if (receivedSavedFiles.size == 1) first.fileName else "${receivedSavedFiles.size} files (${first.fileName})",
                peerName = receiverSenderName,
                size = receiverCompletedBytes,
                viaAir = false,
                uri = first.savedUri,
                mimeType = first.mimeType
            )

            emitState("completed", Arguments.createMap().apply {
                putString("sessionId", sessionId)
                putInt("fileCount", receivedSavedFiles.size)
                putDouble("totalBytes", receiverCompletedBytes.toDouble())
                putDouble("durationMs", durationMs.toDouble())
                putString("fileName", last.fileName)
                putDouble("fileSize", last.fileSize.toDouble())
                putString("savedUri", last.savedUri)
                putString("displayPath", last.displayPath)
                putString("mimeType", last.mimeType)
                putArray("files", filesOut)
            })

            try {
                connectionsClient.disconnectFromEndpoint(endpointId)
            } catch (_: Exception) {}
            connectedEndpointId = null
        }
    }

    private fun finalizeReceivedFile(endpointId: String, payloadId: Long) {
        val payload = incomingPayloadById.remove(payloadId)
        val meta = incomingMetaByPayloadId.remove(payloadId)
        val fileName = meta?.fileName ?: "received_file_${System.currentTimeMillis()}"
        val mimeType = meta?.mimeType ?: "application/octet-stream"
        val expectedSize = meta?.fileSize ?: 0L
        val sessionId = meta?.sessionId ?: activeSessionId ?: ""
        val fileIndex = meta?.fileIndex ?: receivedSavedFiles.size
        val fileCount = max(1, meta?.fileCount ?: receiverExpectedCount)

        if (payload == null) {
            releaseTransferLocks()
            emitError("SAVE_FAILED", "Received payload could not be located.")
            resetInternalState(disconnectEndpoints = true)
            return
        }

        if (fileIndex + 1 >= fileCount || expectedSize >= 50L * 1024L * 1024L) {
            emitState("saving", Arguments.createMap().apply {
                putString("fileName", fileName)
                putInt("fileIndex", fileIndex)
                putInt("fileCount", fileCount)
            })
        }

        ioExecutor.execute {
            try {
                val saved = savePayloadToPublicDownloads(payload, fileName, mimeType, expectedSize)
                deleteTempPayloadFile(payload)

                receiverCompletedBytes += saved.bytesWritten
                receivedSavedFiles.add(
                    SavedFileRecord(
                        fileName = saved.actualName,
                        fileSize = saved.bytesWritten,
                        savedUri = saved.uriString,
                        displayPath = saved.displayPath,
                        mimeType = mimeType
                    )
                )

                sendControlMessage(endpointId, JSONObject().apply {
                    put("type", "FILE_SAVED")
                    put("sessionId", sessionId)
                    put("payloadId", payloadId)
                    put("fileIndex", fileIndex)
                    put("verifiedBytes", saved.bytesWritten)
                })

                if (receivedSavedFiles.size >= fileCount) {
                    isTransferCompleted = true
                    val durationMs = max(1L, System.currentTimeMillis() - sessionStartTimeMs)
                    releaseTransferLocks()

                    val filesOut = Arguments.createArray()
                    for (rec in receivedSavedFiles) {
                        filesOut.pushMap(Arguments.createMap().apply {
                            putString("fileName", rec.fileName)
                            putDouble("fileSize", rec.fileSize.toDouble())
                            putString("savedUri", rec.savedUri)
                            putString("displayPath", rec.displayPath)
                            putString("mimeType", rec.mimeType)
                        })
                    }

                    val last = receivedSavedFiles.last()
                    val first = receivedSavedFiles.first()
                    GestureSharePrefs.appendTransferHistory(
                        context = reactContext,
                        direction = "received",
                        title = if (receivedSavedFiles.size == 1) first.fileName else "${receivedSavedFiles.size} files (${first.fileName})",
                        peerName = receiverSenderName,
                        size = receiverCompletedBytes,
                        viaAir = false,
                        uri = first.savedUri,
                        mimeType = first.mimeType
                    )

                    emitState("completed", Arguments.createMap().apply {
                        putString("sessionId", sessionId)
                        putInt("fileCount", receivedSavedFiles.size)
                        putDouble("totalBytes", receiverCompletedBytes.toDouble())
                        putDouble("durationMs", durationMs.toDouble())
                        putString("fileName", last.fileName)
                        putDouble("fileSize", last.fileSize.toDouble())
                        putString("savedUri", last.savedUri)
                        putString("displayPath", last.displayPath)
                        putString("mimeType", last.mimeType)
                        putArray("files", filesOut)
                    })

                    try {
                        connectionsClient.disconnectFromEndpoint(endpointId)
                    } catch (_: Exception) {}
                    connectedEndpointId = null
                }
            } catch (e: Exception) {
                deleteTempPayloadFile(payload)
                releaseTransferLocks()
                emitError("SAVE_FAILED", e.message ?: "Failed to save $fileName to Downloads/THROW.")
                resetInternalState(disconnectEndpoints = true)
            }
        }
    }

    private data class SavedFileResult(
        val uriString: String,
        val displayPath: String,
        val actualName: String,
        val bytesWritten: Long
    )

    private fun savePayloadToPublicDownloads(
        payload: Payload,
        fileName: String,
        mimeType: String,
        expectedSize: Long
    ): SavedFileResult {
        val resolver = reactContext.contentResolver
        val payloadFile = payload.asFile()
            ?: throw IllegalStateException("Payload has no file backing")

        fun openSourceStream(): InputStream {
            val srcUri = payloadFile.asUri()
            if (srcUri != null) {
                resolver.openInputStream(srcUri)?.let { return it }
            }
            @Suppress("DEPRECATION")
            val javaFile = payloadFile.asJavaFile()
            if (javaFile != null && javaFile.exists()) {
                return FileInputStream(javaFile)
            }
            throw IllegalStateException("Cannot open received file stream")
        }

        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var bytesWritten = 0L

        fun copyFastToMediaStore(destUri: Uri): Long {
            @Suppress("DEPRECATION")
            val srcJavaFile = payloadFile.asJavaFile()
            if (srcJavaFile != null && srcJavaFile.exists()) {
                try {
                    resolver.openFileDescriptor(destUri, "w")?.use { outPfd ->
                        FileInputStream(srcJavaFile).channel.use { srcCh ->
                            FileOutputStream(outPfd.fileDescriptor).channel.use { dstCh ->
                                val total = srcCh.size()
                                var pos = 0L
                                val chunk = 8L * 1024L * 1024L
                                while (pos < total) {
                                    val copied = srcCh.transferTo(pos, minOf(chunk, total - pos), dstCh)
                                    if (copied <= 0L) break
                                    pos += copied
                                }
                                return pos
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Fall through to stream copy
                }
            }
            var copiedBytes = 0L
            openSourceStream().use { input ->
                resolver.openOutputStream(destUri)?.use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copiedBytes += read
                    }
                    output.flush()
                } ?: throw IllegalStateException("Unable to open output stream in Downloads/THROW")
            }
            return copiedBytes
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relativePath = Environment.DIRECTORY_DOWNLOADS + "/THROW"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Unable to create file in Downloads/THROW")

            try {
                bytesWritten = copyFastToMediaStore(destUri)

                if (expectedSize > 0L && bytesWritten != expectedSize) {
                    throw IllegalStateException(
                        "File verification failed ($bytesWritten of $expectedSize bytes received)."
                    )
                }

                val finalizeValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(destUri, finalizeValues, null, null)

                var actualName = fileName
                resolver.query(
                    destUri,
                    arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                        if (idx >= 0) {
                            actualName = cursor.getString(idx) ?: fileName
                        }
                    }
                }

                return SavedFileResult(
                    uriString = destUri.toString(),
                    displayPath = "Downloads/THROW/$actualName",
                    actualName = actualName,
                    bytesWritten = bytesWritten
                )
            } catch (e: Exception) {
                try {
                    resolver.delete(destUri, null, null)
                } catch (_: Exception) {}
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val throwDir = File(downloadsDir, "THROW")
            if (!throwDir.exists()) {
                throwDir.mkdirs()
            }
            val destFile = resolveUniqueFile(throwDir, fileName)
            try {
                openSourceStream().use { input ->
                    FileOutputStream(destFile).use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            bytesWritten += read
                        }
                        output.flush()
                    }
                }

                if (expectedSize > 0L && bytesWritten != expectedSize) {
                    throw IllegalStateException(
                        "File verification failed ($bytesWritten of $expectedSize bytes received)."
                    )
                }

                MediaScannerConnection.scanFile(
                    reactContext,
                    arrayOf(destFile.absolutePath),
                    arrayOf(mimeType),
                    null
                )
                val contentUri = FileProvider.getUriForFile(
                    reactContext,
                    "${reactContext.packageName}.fileprovider",
                    destFile
                )
                return SavedFileResult(
                    uriString = contentUri.toString(),
                    displayPath = "Downloads/THROW/${destFile.name}",
                    actualName = destFile.name,
                    bytesWritten = bytesWritten
                )
            } catch (e: Exception) {
                try {
                    destFile.delete()
                } catch (_: Exception) {}
                throw e
            }
        }
    }

    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------

    private data class FileMeta(val name: String, val size: Long, val mimeType: String)

    private fun resolveFileMetadata(uri: Uri): FileMeta {
        val resolver = reactContext.contentResolver
        var name = "file"
        var size = -1L

        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        name = cursor.getString(nameIdx) ?: name
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }

        if (size <= 0L) {
            try {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) {
                        size = afd.length
                    }
                }
            } catch (_: Exception) {}
        }

        val mime = resolver.getType(uri) ?: "application/octet-stream"
        return FileMeta(name = sanitizeFileName(name), size = size, mimeType = mime)
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace("..", "_")
            .replace(Regex("[\\x00-\\x1F\\x7F<>:\"|?*]"), "_")
            .trim()
        return if (base.isBlank() || base == "." || base == "..") {
            "throw_file_${System.currentTimeMillis()}"
        } else {
            base.take(180)
        }
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate
        val dotIdx = fileName.lastIndexOf('.')
        val stem = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
        val ext = if (dotIdx > 0) fileName.substring(dotIdx) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun sendRawHandshakeBytes(endpointId: String, json: JSONObject) {
        try {
            val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
            connectionsClient.sendPayload(endpointId, Payload.fromBytes(bytes))
        } catch (_: Exception) {}
    }

    private fun sendControlMessage(endpointId: String, json: JSONObject) {
        try {
            val ctx = e2eeCtx ?: return
            val encrypted = ThrowE2eeCrypto.encryptControlJson(ctx, json)
            connectionsClient.sendPayload(endpointId, Payload.fromBytes(encrypted.toByteArray(StandardCharsets.UTF_8)))
        } catch (_: Exception) {}
    }

    private fun closeSenderDescriptor() {
        try {
            senderPfd?.close()
        } catch (_: Exception) {}
        senderPfd = null
        try {
            senderStreamThreadOut?.close()
        } catch (_: Exception) {}
        senderStreamThreadOut = null
    }

    private fun deleteTempPayloadFile(payload: Payload?) {
        val pFile = payload?.asFile() ?: return
        try {
            @Suppress("DEPRECATION")
            pFile.asJavaFile()?.delete()
        } catch (_: Exception) {}
        try {
            pFile.asUri()?.let { reactContext.contentResolver.delete(it, null, null) }
        } catch (_: Exception) {}
    }

    private fun cleanupAllTempPayloads() {
        for ((_, p) in incomingPayloadById) {
            deleteTempPayloadFile(p)
        }
        incomingPayloadById.clear()
        incomingMetaByPayloadId.clear()
    }

    private fun resetInternalState(disconnectEndpoints: Boolean) {
        cancelConnectionTimeout()
        cancelUpgradeWait()

        try {
            connectionsClient.stopDiscovery()
        } catch (_: Exception) {}
        try {
            connectionsClient.stopAdvertising()
        } catch (_: Exception) {}
        if (disconnectEndpoints) {
            try {
                connectionsClient.stopAllEndpoints()
            } catch (_: Exception) {}
        }

        closeSenderDescriptor()
        cleanupAllTempPayloads()
        releaseTransferLocks()
        ThrowTransferKeepAliveService.stop(reactContext)

        currentRole = "idle"
        currentStateSnapshot = "idle"
        lastProgressFileName = ""
        lastProgressValue = 0.0
        lastProgressSpeed = 0.0
        lastProgressEta = 0.0
        lastProgressBytes = 0L
        lastProgressTotalBytes = 0L
        lastProgressFileIndex = 0
        lastProgressFileCount = 0
        lastProgressFileBytes = 0L
        lastProgressFileTotal = 0L
        isConnecting = false
        connectedEndpointId = null
        connectedDeviceName = null
        activeSessionId = null
        activeFilePayloadId = null
        sessionStartTimeMs = 0L
        lastProgressEmitMs = 0L
        isTransferCompleted = false
        isCancelling = false
        currentBandwidthQuality = BandwidthInfo.Quality.UNKNOWN
        sessionStartedSending = false

        sendQueue.clear()
        currentSendIndex = 0
        sessionTotalBytes = 0L
        sessionCompletedBytes = 0L
        awaitingSaveAckPayloadId = null

        receiverSenderName = "Nearby Device"
        receiverExpectedCount = 0
        receiverSessionTotalBytes = 0L
        receiverCompletedBytes = 0L
        receivedSavedFiles.clear()
        incomingMetaSignals.values.forEach { it.open() }
        incomingMetaSignals.clear()
        incomingShaByPayloadId.clear()
        incomingShaSignals.values.forEach { it.open() }
        incomingShaSignals.clear()
        streamVerifiedMap.clear()
        streamSuccessSet.clear()
        streamCompletedSet.clear()
        e2eeKeyPair = null
        e2eeCtx = null
        e2eeReadySignal.close()
    }

    private fun acquireTransferLocks() {
        try {
            if (wakeLock == null) {
                val pm = reactContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ThrowApp::TransferWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(60 * 60 * 1000L)
            }
        } catch (_: Exception) {}

        try {
            if (wifiLock == null) {
                val wm = reactContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "ThrowApp::TransferWifiLock")
                wifiLock?.setReferenceCounted(false)
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {}
    }

    private fun releaseTransferLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
    }

    private fun isPersonalHotspotActive(wifiManager: WifiManager?): Boolean {
        if (wifiManager == null) return false
        return try {
            val method = wifiManager.javaClass.getDeclaredMethod("isWifiApEnabled")
            method.isAccessible = true
            (method.invoke(wifiManager) as? Boolean) == true
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveLocalDeviceName(): String {
        return GestureSharePrefs.resolveEffectiveDeviceName(reactContext)
    }

    private fun getRequiredPermissionsList(): List<String> {
        val list = mutableListOf<String>()
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                list.add(Manifest.permission.BLUETOOTH_SCAN)
                list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
                list.add(Manifest.permission.BLUETOOTH_CONNECT)
                list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
                list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                list.add(Manifest.permission.BLUETOOTH_SCAN)
                list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
                list.add(Manifest.permission.BLUETOOTH_CONNECT)
                list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            else -> {
                list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        return list
    }

    private fun mapNearbyException(prefix: String, e: Exception): String {
        val raw = e.message ?: ""
        return when {
            raw.contains("8007") || raw.contains("BLUETOOTH", ignoreCase = true) ->
                "$prefix: Ensure Bluetooth & Wi-Fi are on and try again."
            raw.contains("8025") || raw.contains("LOCATION", ignoreCase = true) ->
                "$prefix: Turn Location ON in Quick Settings for Wi-Fi Direct discovery."
            raw.contains("8029") || raw.contains("8034") || raw.contains("8036") ||
                raw.contains("8037") || raw.contains("8038") || raw.contains("8039") ||
                raw.contains("MISSING_PERMISSION", ignoreCase = true) ->
                "$prefix: Missing required Nearby/Bluetooth/Location permissions."
            raw.contains("8001") || raw.contains("8002") || raw.contains("8008") ->
                "$prefix: Radio busy. Restarting session..."
            else -> "$prefix: ${raw.ifBlank { "Check Bluetooth, Wi-Fi & Location and try again." }}"
        }
    }

    private fun emitProgress(
        role: String,
        fileIndex: Int,
        fileCount: Int,
        fileName: String,
        fileTransferred: Long,
        fileTotal: Long,
        sessionCompleted: Long,
        sessionTotal: Long
    ) {
        val elapsedMs = max(1L, System.currentTimeMillis() - sessionStartTimeMs)
        val totalTransferred = sessionCompleted + fileTransferred
        val effectiveTotal = max(sessionTotal, totalTransferred)

        val speedBps = if (elapsedMs > 200L) {
            (totalTransferred.toDouble() * 1000.0) / elapsedMs.toDouble()
        } else {
            0.0
        }
        val progress = if (effectiveTotal > 0L) {
            (totalTransferred.toDouble() / effectiveTotal.toDouble()).coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val etaSeconds = if (speedBps > 1024.0 && effectiveTotal > totalTransferred) {
            (effectiveTotal - totalTransferred).toDouble() / speedBps
        } else {
            0.0
        }

        val map = Arguments.createMap().apply {
            putString("sessionId", activeSessionId)
            putString("role", role)
            putInt("fileIndex", fileIndex)
            putInt("fileCount", fileCount)
            putString("fileName", fileName)
            putDouble("fileBytesTransferred", fileTransferred.toDouble())
            putDouble("fileTotalBytes", fileTotal.toDouble())
            putDouble("bytesTransferred", totalTransferred.toDouble())
            putDouble("totalBytes", effectiveTotal.toDouble())
            putDouble("progress", progress)
            putDouble("speedBps", speedBps)
            putDouble("etaSeconds", etaSeconds)
        }
        if (currentStateSnapshot != "verifying") {
            currentStateSnapshot = "transferring"
        }
        lastProgressFileName = fileName
        lastProgressValue = progress
        lastProgressSpeed = speedBps
        lastProgressEta = etaSeconds
        lastProgressBytes = totalTransferred
        lastProgressTotalBytes = effectiveTotal
        lastProgressFileIndex = fileIndex
        lastProgressFileCount = fileCount
        lastProgressFileBytes = fileTransferred
        lastProgressFileTotal = fileTotal

        val pct = (progress * 100.0).toInt().coerceIn(0, 100)
        ThrowTransferKeepAliveService.startOrUpdate(
            context = reactContext,
            mode = "nearby",
            title = if (role == "send") "THROW Nearby · Sending ($pct%)" else "THROW Nearby · Receiving ($pct%)",
            detail = "$fileName · $pct%",
            progressPct = pct,
            openRoute = if (role == "send") "send" else "receive"
        )
        emitEvent("onTransferProgress", map)
    }

    private fun emitState(state: String, extra: WritableMap? = null) {
        currentStateSnapshot = state
        when (state) {
            "discovering", "advertising", "connecting", "incoming_request", "connected", "verifying" -> {
                val label = when (state) {
                    "discovering" -> "THROW Nearby · Discovering"
                    "advertising" -> "THROW Nearby · Waiting to Receive"
                    "connecting", "connected" -> "THROW Nearby · Connected"
                    "incoming_request" -> "THROW Nearby · Incoming Request"
                    "verifying" -> "THROW Nearby · Verifying"
                    else -> "THROW Nearby · Active"
                }
                val peer = connectedDeviceName ?: receiverSenderName
                val routeTarget = if (currentRole == "receive" || state == "advertising") "receive" else "send"
                ThrowTransferKeepAliveService.startOrUpdate(
                    context = reactContext,
                    mode = "nearby",
                    title = label,
                    detail = if (peer.isNotBlank() && (state == "connecting" || state == "connected" || state == "verifying")) {
                        "Peer: $peer (E2EE)"
                    } else {
                        "Offline encrypted local P2P session active"
                    },
                    progressPct = if (state == "verifying") 100 else -1,
                    force = true,
                    openRoute = routeTarget
                )
            }
            "idle", "completed", "error", "rejected" -> {
                ThrowTransferKeepAliveService.stop(reactContext)
            }
        }
        val map = extra ?: Arguments.createMap()
        map.putString("state", state)
        emitEvent("onStateChange", map)
    }

    private fun emitError(code: String, message: String) {
        emitState("error", Arguments.createMap().apply {
            putString("code", code)
            putString("message", message)
        })
    }

    private fun emitEvent(name: String, params: WritableMap) {
        if (!reactContext.hasActiveReactInstance()) return
        reactContext
            .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
            .emit(name, params)
    }
}
