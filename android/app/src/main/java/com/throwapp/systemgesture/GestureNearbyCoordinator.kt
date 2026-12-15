package com.throwapp.systemgesture

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.ContentValues
import androidx.core.app.NotificationCompat
import com.throwapp.R
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ConditionVariable
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionOptions
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionType
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.throwapp.crypto.ThrowDownloadsIO
import com.throwapp.crypto.ThrowE2eeCrypto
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
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.max

class GestureNearbyCoordinator(
    private val context: Context,
    private val onSessionFinished: () -> Unit
) {
    companion object {
        private const val TAG = "ThrowGestureNearby"
        private const val SERVICE_ID = "com.throwapp.THROW_GESTURE_V1"
        private const val SESSION_TTL_MS = 180_000L       // 3 minutes receive window
        private const val DISCOVERY_WINDOW_MS = 850L      // Fast candidate collect
        private const val DISCOVERY_TIMEOUT_MS = 45_000L  // 45s sender discovery timeout
        private const val CONNECTION_TIMEOUT_MS = 30_000L // 30s connection timeout
        private const val STREAM_BUFFER_SIZE = 4 * 1024 * 1024
        private const val PROGRESS_EMIT_MS = 75L
    }

    private val connectionsClient: ConnectionsClient by lazy {
        Nearby.getConnectionsClient(context)
    }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val streamTxExecutor = Executors.newCachedThreadPool()
    private val streamRxExecutor = Executors.newCachedThreadPool()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var e2eeKeyPair: KeyPair? = null
    @Volatile private var e2eeCtx: ThrowE2eeCrypto.SessionCipherContext? = null
    private val e2eeReadySignal = ConditionVariable(false)
    private var senderStreamOut: PipedOutputStream? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var activeRole: String = "idle" // idle | send | receive
    @Volatile private var sessionId: String? = null
    @Volatile private var sessionExpiresAtMs: Long = 0L
    @Volatile private var connectedEndpointId: String? = null
    @Volatile private var peerName: String = ""
    @Volatile private var isConnecting: Boolean = false
    @Volatile private var isTransferActive: Boolean = false
    @Volatile private var isCompleted: Boolean = false
    @Volatile private var isCancelling: Boolean = false

    // Multi-file sender queue
    private val sendQueue = mutableListOf<ActiveMediaItem>()
    private var currentSendIndex: Int = 0
    private var sessionTotalBytes: Long = 0L
    private var sessionCompletedBytes: Long = 0L
    private var senderPfd: ParcelFileDescriptor? = null
    private var activePayloadId: Long? = null
    private var awaitingSaveAckPayloadId: Long? = null
    private var transferStartMs: Long = 0L
    private var lastProgressMs: Long = 0L
    private val discoveredCandidates = LinkedHashMap<String, DiscoveredReceiverCandidate>()

    // Multi-file receiver state
    private data class IncomingMeta(
        val payloadId: Long,
        val fileIndex: Int,
        val fileCount: Int,
        val fileName: String,
        val fileSize: Long,
        val mimeType: String,
        val sha256: String = "",
        val encryptedWireSize: Long = 0L
    )
    private var receiverExpectedCount: Int = 1
    private var receiverSessionTotalBytes: Long = 0L
    private var receiverCompletedBytes: Long = 0L
    private var receiverSavedCount: Int = 0
    private var receiverAuthenticated: Boolean = false
    private var incomingPreviewPath: String = ""
    private var incomingAspectRatio: Float = 0f
    private var incomingDurationMs: Long = 0L
    private var incomingPageCount: Int = 0
    private val incomingMetaMap = ConcurrentHashMap<Long, IncomingMeta>()
    private val incomingMetaSignals = ConcurrentHashMap<Long, ConditionVariable>()
    private val incomingShaMap = ConcurrentHashMap<Long, String>()
    private val incomingShaSignals = ConcurrentHashMap<Long, ConditionVariable>()
    private val streamVerifiedMap = ConcurrentHashMap<Long, Pair<String, String>>()
    private val streamSuccessSet = ConcurrentHashMap.newKeySet<Long>()
    private val streamCompletedSet = ConcurrentHashMap.newKeySet<Long>()
    private val incomingPayloadMap = ConcurrentHashMap<Long, Payload>()

    private var discoveryWindowRunnable: Runnable? = null
    private var discoveryTimeoutRunnable: Runnable? = null
    private var postFoundSettleRunnable: Runnable? = null
    private var discoveryNudgeRunnable: Runnable? = null
    private var sessionExpiryRunnable: Runnable? = null
    private var connectionTimeoutRunnable: Runnable? = null
    @Volatile private var initialWindowElapsed: Boolean = false

    fun isSessionBusy(): Boolean {
        return activeRole != "idle" && !isCompleted
    }

    fun startSenderSession(mediaList: List<ActiveMediaItem>) {
        val valid = mediaList.filter { it.isImage || it.isVideo || it.isPdf || it.isActionLink }
        if (valid.isEmpty()) {
            emitError("Only images, videos, PDFs, screenshots, Spotify songs, and YouTube videos are supported.")
            return
        }
        reset(disconnect = true)
        activeRole = "send"
        sessionId = UUID.randomUUID().toString()
        sendQueue.clear()
        sendQueue.addAll(valid)
        currentSendIndex = 0
        sessionTotalBytes = valid.sumOf { it.size }
        sessionCompletedBytes = 0L
        awaitingSaveAckPayloadId = null
        isCompleted = false
        isCancelling = false
        discoveredCandidates.clear()

        val primary = valid.first()
        GestureShareBus.update {
            it.copy(
                sessionRole = "send",
                sessionPhase = "discovering",
                transferStage = "SESSION_CREATED",
                statusMessage = if (valid.size == 1) {
                    "Grabbed ${primary.name} · Searching receivers..."
                } else {
                    "Grabbed ${valid.size} items · Searching receivers..."
                },
                activeMedia = primary,
                activeMediaList = valid,
                fileCount = valid.size,
                currentFileIndex = 0,
                candidates = emptyList(),
                peerDeviceName = "",
                progress = 0f,
                bytesTransferred = 0L,
                totalBytes = sessionTotalBytes,
                speedBps = 0.0,
                savedDisplayPath = "",
                savedUri = ""
            )
        }

        val radioErr = checkNearbyEnvironmentError()
        if (radioErr != null) {
            emitError(radioErr)
            return
        }

        val options = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT)
            .setLowPower(false)
            .build()

        val capturedSid = sessionId
        mainHandler.postDelayed({
            if (activeRole != "send" || sessionId != capturedSid || isCancelling) return@postDelayed
            connectionsClient.startDiscovery(SERVICE_ID, discoveryCallback, options)
                .addOnSuccessListener {
                    scheduleDiscoveryTimers()
                }
                .addOnFailureListener { e ->
                    emitError("Discovery failed: ${e.message ?: "Enable Bluetooth, Wi-Fi & Location"}")
                    reset(disconnect = true)
                }
        }, 50L)
    }

    fun startReceiverSession() {
        reset(disconnect = true)
        val radioErr = checkNearbyEnvironmentError()
        if (radioErr != null) {
            emitError(radioErr)
            return
        }
        activeRole = "receive"
        sessionId = UUID.randomUUID().toString()
        sessionExpiresAtMs = System.currentTimeMillis() + SESSION_TTL_MS
        receiverAuthenticated = false
        receiverExpectedCount = 1
        receiverSessionTotalBytes = 0L
        receiverCompletedBytes = 0L
        receiverSavedCount = 0
        isCompleted = false
        isCancelling = false

        val localName = resolveDeviceName()
        GestureShareBus.update {
            it.copy(
                sessionRole = "receive",
                sessionPhase = "advertising",
                transferStage = "SESSION_CREATED",
                statusMessage = "Dropped · Ready to receive (3 min) as $localName",
                peerDeviceName = "",
                candidates = emptyList(),
                progress = 0f,
                bytesTransferred = 0L,
                totalBytes = 0L,
                speedBps = 0.0,
                savedDisplayPath = "",
                savedUri = ""
            )
        }

        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT)
            .setConnectionType(ConnectionType.DISRUPTIVE)
            .setLowPower(false)
            .build()

        val capturedSid = sessionId
        mainHandler.postDelayed({
            if (activeRole != "receive" || sessionId != capturedSid || isCancelling) return@postDelayed
            connectionsClient.startAdvertising(localName, SERVICE_ID, connectionCallback, options)
                .addOnSuccessListener {
                    scheduleReceiverExpiry()
                }
                .addOnFailureListener { e ->
                    emitError("Receiver advertising failed: ${e.message ?: "Check Bluetooth, Wi-Fi & Location"}")
                    reset(disconnect = true)
                }
        }, 50L)
    }

    private fun checkNearbyEnvironmentError(): String? {
        if (!RadioStateManager.isBluetoothEnabled(context)) {
            return "Bluetooth is OFF. Turn ON Bluetooth on both phones."
        }
        if (!RadioStateManager.isWifiEnabled(context) && !RadioStateManager.isHotspotActive(context)) {
            return "Wi-Fi is OFF. Turn ON Wi-Fi on both phones."
        }
        val locMgr = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (locMgr != null && !LocationManagerCompat.isLocationEnabled(locMgr)) {
            return "Location is OFF. Turn ON Location in Quick Settings so phones can discover each other."
        }
        return null
    }

    fun selectReceiverCandidate(candidate: DiscoveredReceiverCandidate) {
        if (activeRole != "send" || isConnecting || connectedEndpointId != null) return
        cancelTimers()
        connectToReceiver(candidate)
    }

    fun cancelSession() {
        isCancelling = true
        val ep = connectedEndpointId
        if (ep != null) {
            sendJson(ep, JSONObject().apply {
                put("type", "GESTURE_CANCEL")
                put("sessionId", sessionId ?: "")
            })
        }
        reset(disconnect = true)
        CurrentMediaRepository.releaseSessionMedia(context)
        GestureShareBus.update {
            it.copy(
                sessionRole = "idle",
                sessionPhase = "standby",
                statusMessage = "Share media to THROW, then Open→Close palm to Send",
                candidates = emptyList(),
                peerDeviceName = "",
                progress = 0f
            )
        }
        onSessionFinished()
    }

    fun destroy() {
        reset(disconnect = true)
        CurrentMediaRepository.releaseSessionMedia(context)
        ioExecutor.shutdownNow()
        streamTxExecutor.shutdownNow()
        streamRxExecutor.shutdownNow()
    }

    // ------------------------------------------------------------------------
    // Nearby Callbacks
    // ------------------------------------------------------------------------

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            if (info.serviceId != SERVICE_ID || activeRole != "send") return
            val candidate = DiscoveredReceiverCandidate(
                endpointId = endpointId,
                deviceName = info.endpointName,
                discoveredAtMs = System.currentTimeMillis()
            )
            discoveredCandidates[endpointId] = candidate
            val list = discoveredCandidates.values.toList()
            GestureShareBus.update {
                it.copy(
                    candidates = list,
                    statusMessage = if (list.size == 1) {
                        "Found ${candidate.deviceName} — verifying..."
                    } else {
                        "Multiple receivers nearby (${list.size}) — select recipient"
                    }
                )
            }

            // If found after the initial 1.8s window elapsed, schedule a quick 650ms settle check
            if (initialWindowElapsed && !isConnecting && connectedEndpointId == null) {
                postFoundSettleRunnable?.let { mainHandler.removeCallbacks(it) }
                val settleRun = Runnable {
                    if (activeRole != "send" || isConnecting || connectedEndpointId != null) return@Runnable
                    val cur = discoveredCandidates.values.toList()
                    if (cur.size == 1) {
                        cancelTimers()
                        connectToReceiver(cur.first())
                    } else if (cur.size > 1) {
                        cancelTimers()
                        GestureShareBus.update {
                            it.copy(
                                sessionPhase = "select_receiver",
                                candidates = cur,
                                statusMessage = "Multiple THROW receivers found — select recipient"
                            )
                        }
                    }
                }
                postFoundSettleRunnable = settleRun
                mainHandler.postDelayed(settleRun, 300L)
            }
        }

        override fun onEndpointLost(endpointId: String) {
            discoveredCandidates.remove(endpointId)
            val list = discoveredCandidates.values.toList()
            GestureShareBus.update { it.copy(candidates = list) }
        }
    }

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            if (activeRole == "idle" || (connectedEndpointId != null && connectedEndpointId != endpointId)) {
                connectionsClient.rejectConnection(endpointId)
                return
            }
            if (activeRole == "receive" && System.currentTimeMillis() > sessionExpiresAtMs) {
                connectionsClient.rejectConnection(endpointId)
                emitError("Receive session expired. Fist→Open again when ready.")
                reset(disconnect = true)
                return
            }

            connectedEndpointId = endpointId
            peerName = info.endpointName
            if (activeRole == "receive") {
                cancelTimers()
                try { connectionsClient.stopAdvertising() } catch (_: Exception) {}
            }
            connectionsClient.acceptConnection(endpointId, payloadCallback)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            cancelConnectionTimeout()
            isConnecting = false
            if (!result.status.isSuccess) {
                releaseLocks()
                emitError("Local connection failed (${result.status.statusCode}).")
                reset(disconnect = true)
                return
            }

            connectedEndpointId = endpointId
            val kp = ThrowE2eeCrypto.generateEphemeralKeyPair()
            e2eeKeyPair = kp
            e2eeCtx = null
            e2eeReadySignal.close()
            sendRawJsonBytes(endpointId, JSONObject().apply {
                put("type", "E2EE_HELLO")
                put("pub", ThrowE2eeCrypto.encodePublicKey(kp.public))
            })

            if (activeRole == "send") {
                if (sendQueue.isEmpty()) {
                    emitError("No media bound to transfer session.")
                    reset(disconnect = true)
                    return
                }
                GestureShareBus.update {
                    it.copy(
                        sessionPhase = "connecting",
                        transferStage = "CONNECTING",
                        peerDeviceName = peerName,
                        statusMessage = "Establishing E2EE with $peerName..."
                    )
                }
                val primary = sendQueue.first()
                ioExecutor.execute {
                    if (e2eeCtx == null) {
                        e2eeReadySignal.block(6000L)
                    }
                    if (connectedEndpointId != endpointId || isCancelling) return@execute
                    if (e2eeCtx == null) {
                        emitError("Unable to establish E2EE encryption keys with $peerName.")
                        reset(disconnect = true)
                        return@execute
                    }
                    val enriched = MediaPreviewHelper.extractMetadataAndPreview(context, primary)
                    if (sendQueue.isNotEmpty() && sendQueue[0].uriString == primary.uriString) {
                        sendQueue[0] = enriched.item
                    }
                    val shareKind = when {
                        enriched.item.isSpotifyLink -> "SPOTIFY_LINK"
                        enriched.item.isYouTubeLink -> "YOUTUBE_LINK"
                        else -> "MEDIA_FILES"
                    }
                    sendJson(endpointId, JSONObject().apply {
                        put("type", "GESTURE_HELLO")
                        put("role", "SEND")
                        put("sessionId", sessionId ?: "")
                        put("senderName", resolveDeviceName())
                        put("shareKind", shareKind)
                        put("fileCount", sendQueue.size)
                        put("totalBytes", sessionTotalBytes)
                        put("mediaMime", enriched.item.mimeType)
                        put("fileName", enriched.item.name)
                        put("fileSize", enriched.item.size)
                        put("durationMs", enriched.item.durationMs)
                        put("pageCount", enriched.item.pageCount)
                        put("aspectRatio", enriched.item.aspectRatio.toDouble())
                        if (enriched.previewBase64.isNotBlank()) {
                            put("previewThumbBase64", enriched.previewBase64)
                        }
                        if (enriched.item.isActionLink) {
                            put("songTitle", enriched.item.songTitle)
                            put("artistName", enriched.item.artistName)
                            put("searchQuery", enriched.item.searchQuery)
                            put("linkUri", enriched.item.uriString)
                            put("thumbnailUrl", enriched.item.thumbnailUrl)
                            put("youtubeVideoId", enriched.item.youtubeVideoId)
                        }
                    })
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (connectedEndpointId != endpointId) return
            connectedEndpointId = null
            if (!isCompleted && !isCancelling && activeRole != "idle") {
                releaseLocks()
                emitError("Connection lost before transfer verification completed.")
                reset(disconnect = false)
            }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type == Payload.Type.BYTES) {
                val json = String(payload.asBytes() ?: return, StandardCharsets.UTF_8)
                handleControlJson(endpointId, json)
                return
            }

            if (payload.type == Payload.Type.FILE) {
                if (activeRole != "receive" || !receiverAuthenticated || connectedEndpointId != endpointId) {
                    try {
                        connectionsClient.cancelPayload(payload.id)
                        connectionsClient.disconnectFromEndpoint(endpointId)
                    } catch (_: Exception) {}
                    deleteTempFile(payload)
                    return
                }
                activePayloadId = payload.id
                incomingPayloadMap[payload.id] = payload
                if (transferStartMs == 0L) {
                    transferStartMs = System.currentTimeMillis()
                }
                lastProgressMs = 0L
                isTransferActive = true
            } else if (payload.type == Payload.Type.STREAM) {
                if (activeRole != "receive" || !receiverAuthenticated || connectedEndpointId != endpointId) {
                    try {
                        connectionsClient.cancelPayload(payload.id)
                        connectionsClient.disconnectFromEndpoint(endpointId)
                    } catch (_: Exception) {}
                    return
                }
                activePayloadId = payload.id
                if (transferStartMs == 0L) {
                    transferStartMs = System.currentTimeMillis()
                }
                lastProgressMs = 0L
                isTransferActive = true
                handleIncomingEncryptedStream(endpointId, payload)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val tracked = activePayloadId ?: return
            if (update.payloadId != tracked) return

            if (activeRole == "send") {
                val currentFile = sendQueue.getOrNull(currentSendIndex) ?: return
                val expectedWire = currentFile.size + ((currentFile.size + 65535L) / 65536L) * 28L + 4L
                val fileTotal = if (update.totalBytes > 0L) update.totalBytes else expectedWire
                when (update.status) {
                    PayloadTransferUpdate.Status.IN_PROGRESS -> {
                        val now = System.currentTimeMillis()
                        val scaled = if (fileTotal > 0L) {
                            ((update.bytesTransferred.toDouble() / fileTotal.toDouble()) * currentFile.size).toLong().coerceIn(0L, currentFile.size)
                        } else {
                            update.bytesTransferred
                        }
                        if (now - lastProgressMs >= PROGRESS_EMIT_MS || scaled >= currentFile.size) {
                            lastProgressMs = now
                            emitProgress(sessionCompletedBytes + scaled, sessionTotalBytes)
                        }
                    }
                    PayloadTransferUpdate.Status.SUCCESS -> {
                        closeSenderPfd()
                        awaitingSaveAckPayloadId = tracked
                        emitProgress(sessionCompletedBytes + currentFile.size, sessionTotalBytes)
                        GestureShareBus.update {
                            it.copy(
                                transferStage = "VERIFYING",
                                statusMessage = "Verifying on $peerName..."
                            )
                        }
                    }
                    PayloadTransferUpdate.Status.FAILURE, PayloadTransferUpdate.Status.CANCELED -> {
                        closeSenderPfd()
                        releaseLocks()
                        if (!isCancelling && !isCompleted) {
                            emitError("Transfer interrupted before completion.")
                        }
                        reset(disconnect = true)
                    }
                }
            } else if (activeRole == "receive") {
                val meta = incomingMetaMap[tracked]
                val plainTotal = meta?.fileSize ?: 0L
                val wireTotal = when {
                    update.totalBytes > 0L -> update.totalBytes
                    meta != null && meta.encryptedWireSize > 0L -> meta.encryptedWireSize
                    else -> plainTotal
                }
                val totalSession = max(receiverSessionTotalBytes, receiverCompletedBytes + plainTotal)
                when (update.status) {
                    PayloadTransferUpdate.Status.IN_PROGRESS -> {
                        val now = System.currentTimeMillis()
                        val scaled = if (wireTotal > 0L && plainTotal > 0L) {
                            ((update.bytesTransferred.toDouble() / wireTotal.toDouble()) * plainTotal).toLong().coerceIn(0L, plainTotal)
                        } else {
                            update.bytesTransferred
                        }
                        if (now - lastProgressMs >= PROGRESS_EMIT_MS || (plainTotal > 0L && scaled >= plainTotal)) {
                            lastProgressMs = now
                            emitProgress(receiverCompletedBytes + scaled, totalSession)
                        }
                    }
                    PayloadTransferUpdate.Status.SUCCESS -> {
                        emitProgress(receiverCompletedBytes + plainTotal, totalSession)
                        if (incomingPayloadMap.containsKey(tracked)) {
                            finalizeReceivedMedia(endpointId, tracked)
                        } else {
                            streamSuccessSet.add(tracked)
                            tryCompleteStreamMedia(endpointId, tracked)
                        }
                    }
                    PayloadTransferUpdate.Status.FAILURE, PayloadTransferUpdate.Status.CANCELED -> {
                        deleteTempFile(incomingPayloadMap.remove(tracked))
                        releaseLocks()
                        if (!isCancelling && !isCompleted) {
                            emitError("Transfer interrupted before completion.")
                        }
                        reset(disconnect = true)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Handshake & Multi-File Streaming
    // ------------------------------------------------------------------------

    private fun handleControlJson(endpointId: String, raw: String) {
        val rawObj = try {
            JSONObject(raw)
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
                        contextTag = "THROW-GESTURE-V1"
                    )
                    e2eeReadySignal.open()
                } catch (_: Exception) {}
            }
            return
        }

        val obj = try {
            val ctx = e2eeCtx ?: throw SecurityException("Encrypted gesture control before E2EE key agreement")
            ThrowE2eeCrypto.decryptControlJson(ctx, raw)
        } catch (_: Exception) {
            return
        }

        when (obj.optString("type")) {
            "GESTURE_HELLO" -> {
                if (activeRole != "receive" || System.currentTimeMillis() > sessionExpiresAtMs) {
                    sendJson(endpointId, JSONObject().apply {
                        put("type", "GESTURE_REJECT")
                        put("reason", "Receiver is not in an active RECEIVE gesture session.")
                    })
                    connectionsClient.disconnectFromEndpoint(endpointId)
                    return
                }
                val senderRole = obj.optString("role")
                val shareKind = obj.optString("shareKind", "MEDIA_FILES")
                val fCount = obj.optInt("fileCount", 1)
                val total = obj.optLong("totalBytes", -1L)
                val sName = obj.optString("senderName", peerName)

                if (senderRole != "SEND") {
                    sendJson(endpointId, JSONObject().apply {
                        put("type", "GESTURE_REJECT")
                        put("reason", "Invalid gesture transfer session.")
                    })
                    connectionsClient.disconnectFromEndpoint(endpointId)
                    return
                }

                if (shareKind == "YOUTUBE_LINK") {
                    val title = obj.optString("songTitle", "")
                    val channel = obj.optString("artistName", "")
                    val query = obj.optString("searchQuery", if (channel.isNotBlank()) "$title $channel" else title).trim()
                    val linkUri = obj.optString("linkUri", "")
                    val thumbUrl = obj.optString("thumbnailUrl", "")
                    val videoId = obj.optString("youtubeVideoId", "")
                    if (query.isBlank() && linkUri.isBlank()) {
                        sendJson(endpointId, JSONObject().apply {
                            put("type", "GESTURE_REJECT")
                            put("reason", "Empty YouTube video query.")
                        })
                        connectionsClient.disconnectFromEndpoint(endpointId)
                        return
                    }

                    peerName = sName
                    val ytUri = if (linkUri.startsWith("http") || linkUri.startsWith("vnd.youtube:")) {
                        linkUri
                    } else {
                        "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
                    }
                    val resolvedThumb = thumbUrl.ifBlank {
                        if (videoId.isNotBlank()) "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" else ""
                    }
                    val ytItem = ActiveMediaItem(
                        uriString = ytUri,
                        name = if (channel.isNotBlank()) "$title — $channel" else title,
                        size = 1L,
                        mimeType = "application/x-throw-youtube",
                        source = "YOUTUBE_VIDEO",
                        updatedAtMs = System.currentTimeMillis(),
                        songTitle = title,
                        artistName = channel,
                        searchQuery = query,
                        thumbnailUrl = resolvedThumb,
                        youtubeVideoId = videoId
                    )

                    sendJson(endpointId, JSONObject().apply {
                        put("type", "YOUTUBE_ACK")
                        put("sessionId", sessionId ?: "")
                    })

                    launchYouTubeVideo(query, linkUri)
                    isCompleted = true
                    isTransferActive = false
                    releaseLocks()
                    Log.i("[THROW][MEDIA]", "Transfer completed kind=YOUTUBE_LINK videoId=$videoId")
                    GestureSharePrefs.appendTransferHistory(context, "received", ytItem.name, peerName, 1L, true, ytUri, "application/x-throw-youtube")

                    GestureShareBus.update {
                        it.copy(
                            sessionPhase = "completed",
                            transferStage = "COMPLETED",
                            peerDeviceName = peerName,
                            activeMedia = ytItem,
                            progress = 1f,
                            savedUri = ytUri,
                            savedDisplayPath = "YouTube: $ytUri",
                            statusMessage = "Opened YouTube: ${ytItem.name}"
                        )
                    }
                    mainHandler.postDelayed({
                        try { connectionsClient.disconnectFromEndpoint(endpointId) } catch (_: Exception) {}
                    }, 500L)
                    connectedEndpointId = null
                    activeRole = "idle"
                    onSessionFinished()
                    return
                }

                if (shareKind == "SPOTIFY_LINK") {
                    val title = obj.optString("songTitle", "")
                    val artist = obj.optString("artistName", "")
                    val query = obj.optString("searchQuery", if (artist.isNotBlank()) "$title $artist" else title).trim()
                    if (query.isBlank()) {
                        sendJson(endpointId, JSONObject().apply {
                            put("type", "GESTURE_REJECT")
                            put("reason", "Empty Spotify song query.")
                        })
                        connectionsClient.disconnectFromEndpoint(endpointId)
                        return
                    }

                    peerName = sName
                    val spotifyUri = "spotify:search:${Uri.encode(query)}"
                    val spotifyItem = ActiveMediaItem(
                        uriString = spotifyUri,
                        name = if (artist.isNotBlank()) "$title — $artist" else title,
                        size = 1L,
                        mimeType = "application/x-throw-spotify",
                        source = "SPOTIFY_SONG",
                        updatedAtMs = System.currentTimeMillis(),
                        songTitle = title,
                        artistName = artist,
                        searchQuery = query
                    )

                    sendJson(endpointId, JSONObject().apply {
                        put("type", "SPOTIFY_ACK")
                        put("sessionId", sessionId ?: "")
                    })

                    launchSpotifySearch(query)
                    isCompleted = true
                    isTransferActive = false
                    releaseLocks()
                    GestureSharePrefs.appendTransferHistory(context, "received", spotifyItem.name, peerName, 1L, true, spotifyUri, "application/x-throw-spotify")

                    GestureShareBus.update {
                        it.copy(
                            sessionPhase = "completed",
                            peerDeviceName = peerName,
                            activeMedia = spotifyItem,
                            progress = 1f,
                            savedUri = spotifyUri,
                            savedDisplayPath = "Spotify Search: $query",
                            statusMessage = "Opened Spotify: ${spotifyItem.name}"
                        )
                    }
                    mainHandler.postDelayed({
                        try { connectionsClient.disconnectFromEndpoint(endpointId) } catch (_: Exception) {}
                    }, 500L)
                    connectedEndpointId = null
                    activeRole = "idle"
                    onSessionFinished()
                    return
                }

                if (fCount <= 0 || total <= 0L) {
                    sendJson(endpointId, JSONObject().apply {
                        put("type", "GESTURE_REJECT")
                        put("reason", "Invalid gesture transfer session.")
                    })
                    connectionsClient.disconnectFromEndpoint(endpointId)
                    return
                }

                receiverAuthenticated = true
                peerName = sName
                receiverExpectedCount = fCount
                receiverSessionTotalBytes = total
                receiverCompletedBytes = 0L
                receiverSavedCount = 0
                transferStartMs = System.currentTimeMillis()
                acquireLocks()

                val helloName = sanitizeName(obj.optString("fileName", "Incoming Media"))
                val helloSize = obj.optLong("fileSize", total).coerceAtLeast(1L)
                val helloMime = obj.optString("mediaMime", "*/*")
                val helloDur = obj.optLong("durationMs", 0L)
                val helloPages = obj.optInt("pageCount", 0)
                val helloAspect = obj.optDouble("aspectRatio", 0.0).toFloat()
                val helloB64 = obj.optString("previewThumbBase64", "")
                val decodedPreview = if (helloB64.isNotBlank()) {
                    MediaPreviewHelper.decodeIncomingPreview(context, helloB64)
                } else {
                    ""
                }

                incomingPreviewPath = decodedPreview
                incomingAspectRatio = helloAspect
                incomingDurationMs = helloDur
                incomingPageCount = helloPages

                val helloItem = ActiveMediaItem(
                    uriString = "",
                    name = helloName,
                    size = helloSize,
                    mimeType = helloMime,
                    source = "INCOMING",
                    updatedAtMs = System.currentTimeMillis(),
                    durationMs = helloDur,
                    pageCount = helloPages,
                    aspectRatio = helloAspect,
                    previewPath = decodedPreview
                )

                GestureShareBus.update {
                    it.copy(
                        sessionPhase = "transferring",
                        transferStage = "TRANSFERRING",
                        peerDeviceName = peerName,
                        activeMedia = helloItem,
                        fileCount = fCount,
                        currentFileIndex = 0,
                        statusMessage = "Receiving $helloName from $peerName...",
                        totalBytes = total,
                        bytesTransferred = 0L,
                        progress = 0f
                    )
                }

                sendJson(endpointId, JSONObject().apply {
                    put("type", "GESTURE_ACK")
                    put("sessionId", sessionId ?: "")
                })
            }

            "GESTURE_ACK" -> {
                if (activeRole != "send" || connectedEndpointId != endpointId) return
                transferStartMs = System.currentTimeMillis()
                sendNextInQueue(endpointId)
            }

            "SPOTIFY_ACK" -> {
                if (activeRole != "send" || connectedEndpointId != endpointId) return
                val songName = sendQueue.firstOrNull()?.name ?: "Spotify song"
                isCompleted = true
                isTransferActive = false
                releaseLocks()
                CurrentMediaRepository.releaseSessionMedia(context)
                GestureSharePrefs.appendTransferHistory(context, "sent", songName, peerName, 1L, true)
                GestureShareBus.update {
                    it.copy(
                        sessionPhase = "completed",
                        progress = 1f,
                        statusMessage = "Opened \"$songName\" on $peerName"
                    )
                }
                try { connectionsClient.disconnectFromEndpoint(endpointId) } catch (_: Exception) {}
                connectedEndpointId = null
                activeRole = "idle"
                onSessionFinished()
            }

            "YOUTUBE_ACK" -> {
                if (activeRole != "send" || connectedEndpointId != endpointId) return
                val vidName = sendQueue.firstOrNull()?.name ?: "YouTube video"
                isCompleted = true
                isTransferActive = false
                releaseLocks()
                CurrentMediaRepository.releaseSessionMedia(context)
                GestureSharePrefs.appendTransferHistory(context, "sent", vidName, peerName, 1L, true)
                GestureShareBus.update {
                    it.copy(
                        sessionPhase = "completed",
                        progress = 1f,
                        statusMessage = "Opened \"$vidName\" on $peerName"
                    )
                }
                try { connectionsClient.disconnectFromEndpoint(endpointId) } catch (_: Exception) {}
                connectedEndpointId = null
                activeRole = "idle"
                onSessionFinished()
            }

            "FILE_META" -> {
                if (activeRole != "receive" || !receiverAuthenticated || connectedEndpointId != endpointId) return
                val payloadId = obj.optLong("payloadId", -1L)
                val fIndex = obj.optInt("fileIndex", 0)
                val fCount = obj.optInt("fileCount", receiverExpectedCount)
                val fName = sanitizeName(obj.optString("fileName", "media_${System.currentTimeMillis()}"))
                val fSize = obj.optLong("fileSize", -1L)
                val fMime = obj.optString("mimeType", "")
                val fSha = obj.optString("sha256", "")
                val fWire = obj.optLong("encryptedWireSize", 0L)
                if (payloadId == -1L || fSize <= 0L ||
                    (!fMime.startsWith("image/") && !fMime.startsWith("video/") && !fMime.equals("application/pdf", ignoreCase = true))
                ) {
                    emitError("Rejected unsupported media metadata.")
                    reset(disconnect = true)
                    return
                }
                incomingMetaMap[payloadId] = IncomingMeta(payloadId, fIndex, fCount, fName, fSize, fMime, fSha, fWire)
                incomingMetaSignals.getOrPut(payloadId) { ConditionVariable(false) }.open()
                val item = ActiveMediaItem(
                    uriString = "",
                    name = fName,
                    size = fSize,
                    mimeType = fMime,
                    source = "INCOMING",
                    updatedAtMs = System.currentTimeMillis(),
                    durationMs = if (fIndex == 0) incomingDurationMs else 0L,
                    pageCount = if (fIndex == 0) incomingPageCount else 0,
                    aspectRatio = if (fIndex == 0) incomingAspectRatio else 0f,
                    previewPath = if (fIndex == 0) incomingPreviewPath else ""
                )
                GestureShareBus.update {
                    it.copy(
                        activeMedia = item,
                        transferStage = "TRANSFERRING",
                        currentFileIndex = fIndex,
                        fileCount = fCount,
                        statusMessage = if (fCount > 1) {
                            "Receiving ${fIndex + 1}/$fCount: $fName"
                        } else {
                            "Receiving $fName from $peerName..."
                        }
                    )
                }
            }

            "FILE_SHA256" -> {
                if (activeRole != "receive" || !receiverAuthenticated || connectedEndpointId != endpointId) return
                val payloadId = obj.optLong("payloadId", -1L)
                val sha = obj.optString("sha256", "")
                if (payloadId != -1L && sha.isNotBlank()) {
                    incomingShaMap[payloadId] = sha
                    incomingShaSignals.getOrPut(payloadId) { ConditionVariable(false) }.open()
                }
            }

            "GESTURE_REJECT" -> {
                val reason = obj.optString("reason", "Receiver rejected gesture session.")
                emitError(reason)
                reset(disconnect = true)
            }

            "FILE_SAVED" -> {
                if (activeRole != "send" || connectedEndpointId != endpointId) return
                val payloadId = obj.optLong("payloadId", -1L)
                if (awaitingSaveAckPayloadId != null && payloadId != -1L && awaitingSaveAckPayloadId != payloadId) {
                    return
                }
                val finished = sendQueue.getOrNull(currentSendIndex)
                if (finished != null) {
                    sessionCompletedBytes += finished.size
                }
                awaitingSaveAckPayloadId = null
                currentSendIndex++

                if (currentSendIndex < sendQueue.size) {
                    sendNextInQueue(endpointId)
                } else {
                    isCompleted = true
                    isTransferActive = false
                    releaseLocks()
                    Log.i("[THROW][MEDIA]", "Transfer completed on sender count=${sendQueue.size} bytes=$sessionTotalBytes")
                    val sentTitle = if (sendQueue.size == 1) sendQueue.first().name else "${sendQueue.size} items (${sendQueue.firstOrNull()?.name ?: "media"})"
                    GestureSharePrefs.appendTransferHistory(context, "sent", sentTitle, peerName, sessionTotalBytes, true)
                    CurrentMediaRepository.releaseSessionMedia(context)
                    GestureShareBus.update {
                        it.copy(
                            sessionPhase = "completed",
                            transferStage = "COMPLETED",
                            progress = 1f,
                            bytesTransferred = sessionTotalBytes,
                            statusMessage = if (sendQueue.size == 1) {
                                "Sent to $peerName"
                            } else {
                                "All ${sendQueue.size} items sent to $peerName"
                            }
                        )
                    }
                    try { connectionsClient.disconnectFromEndpoint(endpointId) } catch (_: Exception) {}
                    connectedEndpointId = null
                    activeRole = "idle"
                    onSessionFinished()
                }
            }

            "GESTURE_CANCEL" -> {
                if (!isCompleted) {
                    isCancelling = true
                    closeSenderPfd()
                    cleanupIncomingPayloads()
                    releaseLocks()
                    emitError("The other device cancelled the gesture session.")
                    reset(disconnect = true)
                }
            }
        }
    }

    private fun sendNextInQueue(endpointId: String) {
        val media = sendQueue.getOrNull(currentSendIndex) ?: return
        val fileIndex = currentSendIndex
        acquireLocks()
        isTransferActive = true
        lastProgressMs = 0L

        GestureShareBus.update {
            it.copy(
                sessionPhase = "transferring",
                transferStage = "TRANSFERRING",
                activeMedia = media,
                currentFileIndex = fileIndex,
                fileCount = sendQueue.size,
                statusMessage = if (sendQueue.size > 1) {
                    "Sending ${fileIndex + 1}/${sendQueue.size}: ${media.name}"
                } else {
                    "Sending to $peerName..."
                },
                totalBytes = sessionTotalBytes
            )
        }

        ioExecutor.execute {
            try {
                if (e2eeCtx == null) {
                    e2eeReadySignal.block(6000L)
                }
                val ctx = e2eeCtx ?: throw SecurityException("Missing E2EE session context")

                val plainInput = try {
                    context.contentResolver.openInputStream(media.uri)
                } catch (_: Exception) {
                    null
                } ?: run {
                    // Fallback for virtual/streaming DocumentProvider URIs (e.g. Drive PDFs)
                    val staged = MediaResolver.prepareForTransfer(
                        context,
                        MediaResolver.resolve(context, MediaResolver.ResolveInput.ExistingItem(media)).first()
                    )
                    if (!staged.transferable || staged.contentUri == null) {
                        throw IllegalStateException("Cannot open ${media.name}")
                    }
                    context.contentResolver.openInputStream(staged.contentUri)
                        ?: throw IllegalStateException("Cannot open ${media.name}")
                }

                val pipeIn = PipedInputStream(256 * 1024)
                val pipeOut = PipedOutputStream(pipeIn)
                try { senderStreamOut?.close() } catch (_: Exception) {}
                senderStreamOut = pipeOut

                val payload = Payload.fromStream(pipeIn)
                activePayloadId = payload.id
                val wireTotal = media.size + ((media.size + 65535L) / 65536L) * 28L + 4L

                sendJson(endpointId, JSONObject().apply {
                    put("type", "FILE_META")
                    put("payloadId", payload.id)
                    put("fileIndex", fileIndex)
                    put("fileCount", sendQueue.size)
                    put("fileName", media.name)
                    put("fileSize", media.size)
                    put("mimeType", media.mimeType)
                    put("encryptedWireSize", wireTotal)
                    if (media.sha256.isNotBlank()) {
                        put("sha256", media.sha256)
                    }
                })

                streamTxExecutor.execute {
                    try {
                        BufferedOutputStream(pipeOut, 128 * 1024).use { bufOut ->
                            plainInput.use { srcIn ->
                                val (_, computedSha) = ThrowE2eeCrypto.writeEncryptedStream(
                                    ctx = ctx,
                                    fileIndex = fileIndex,
                                    plainInput = srcIn,
                                    encryptedOut = bufOut
                                )
                                sendJson(endpointId, JSONObject().apply {
                                    put("type", "FILE_SHA256")
                                    put("payloadId", payload.id)
                                    put("sha256", computedSha)
                                })
                            }
                        }
                    } catch (e: Exception) {
                        try { pipeOut.close() } catch (_: Exception) {}
                        try { plainInput.close() } catch (_: Exception) {}
                        if (!isCancelling && !isCompleted) {
                            emitError("Encrypted stream error (${media.name}): ${e.message}")
                            reset(disconnect = true)
                        }
                    }
                }

                connectionsClient.sendPayload(endpointId, payload)
                    .addOnFailureListener { e ->
                        closeSenderPfd()
                        releaseLocks()
                        emitError("Failed to send ${media.name}: ${e.message}")
                        reset(disconnect = true)
                    }
            } catch (e: Exception) {
                closeSenderPfd()
                releaseLocks()
                emitError("Unable to read media: ${e.message}")
                reset(disconnect = true)
            }
        }
    }

    private fun handleIncomingEncryptedStream(endpointId: String, payload: Payload) {
        val payloadId = payload.id
        streamRxExecutor.execute {
            var pendingTarget: ThrowDownloadsIO.PendingTarget? = null
            try {
                if (incomingMetaMap[payloadId] == null) {
                    incomingMetaSignals.getOrPut(payloadId) { ConditionVariable(false) }.block(15_000L)
                }
                val meta = incomingMetaMap[payloadId]
                    ?: throw IllegalStateException("Missing incoming encrypted media metadata")

                if (e2eeCtx == null) {
                    e2eeReadySignal.block(8_000L)
                }
                val ctx = e2eeCtx ?: throw SecurityException("Missing E2EE session context")

                val encIn = payload.asStream()?.asInputStream()
                    ?: throw IllegalStateException("Missing encrypted stream payload")

                pendingTarget = ThrowDownloadsIO.openPendingDownload(context, meta.fileName, meta.mimeType)
                val (plainBytes, actualSha) = encIn.use { input ->
                    ThrowE2eeCrypto.readAndDecryptStream(
                        ctx = ctx,
                        fileIndex = meta.fileIndex,
                        encryptedIn = input,
                        plainOut = pendingTarget.outStream
                    )
                }

                if (meta.fileSize > 0L && plainBytes != meta.fileSize) {
                    throw IllegalStateException("Byte verification mismatch ($plainBytes/${meta.fileSize})")
                }

                var expectedSha = meta.sha256
                if (expectedSha.isBlank()) {
                    if (incomingShaMap[payloadId] == null) {
                        incomingShaSignals.getOrPut(payloadId) { ConditionVariable(false) }.block(10_000L)
                    }
                    expectedSha = incomingShaMap.remove(payloadId).orEmpty()
                }
                if (expectedSha.isNotBlank() && !actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw SecurityException("Integrity SHA-256 verification failed")
                }

                val finalized = ThrowDownloadsIO.finalizePendingDownload(context, pendingTarget)
                pendingTarget = null
                streamVerifiedMap[payloadId] = finalized.displayPath to finalized.uriString
                streamCompletedSet.add(payloadId)
                tryCompleteStreamMedia(endpointId, payloadId)
            } catch (e: Exception) {
                ThrowDownloadsIO.abortPendingDownload(context, pendingTarget)
                try { connectionsClient.cancelPayload(payloadId) } catch (_: Exception) {}
                releaseLocks()
                if (!isCancelling && !isCompleted) {
                    emitError("Failed to decrypt or verify media: ${e.message}")
                }
                reset(disconnect = true)
            }
        }
    }

    @Synchronized
    private fun tryCompleteStreamMedia(endpointId: String, payloadId: Long) {
        if (!streamCompletedSet.contains(payloadId) || !streamSuccessSet.contains(payloadId)) {
            return
        }
        val saved = streamVerifiedMap.remove(payloadId) ?: return
        val meta = incomingMetaMap.remove(payloadId) ?: return
        incomingMetaSignals.remove(payloadId)
        incomingShaSignals.remove(payloadId)
        streamCompletedSet.remove(payloadId)
        streamSuccessSet.remove(payloadId)

        completeReceivedMediaRecord(endpointId, payloadId, meta, saved)
    }

    private fun finalizeReceivedMedia(endpointId: String, payloadId: Long) {
        val payload = incomingPayloadMap.remove(payloadId)
        val meta = incomingMetaMap.remove(payloadId)
        if (payload == null || meta == null) {
            emitError("Missing incoming payload metadata.")
            reset(disconnect = true)
            return
        }

        GestureShareBus.update {
            it.copy(
                sessionPhase = "saving",
                transferStage = "VERIFYING",
                statusMessage = "Verifying ${meta.fileName}...",
                progress = 1f
            )
        }

        ioExecutor.execute {
            try {
                val saved = saveToDownloads(payload, meta.fileName, meta.mimeType, meta.fileSize, meta.sha256)
                deleteTempFile(payload)
                completeReceivedMediaRecord(endpointId, payloadId, meta, saved)
            } catch (e: Exception) {
                deleteTempFile(payload)
                releaseLocks()
                emitError("Failed to save media: ${e.message}")
                reset(disconnect = true)
            }
        }
    }

    private fun completeReceivedMediaRecord(
        endpointId: String,
        payloadId: Long,
        meta: IncomingMeta,
        saved: Pair<String, String>
    ) {
        receiverCompletedBytes += meta.fileSize
        receiverSavedCount++
        Log.i("[THROW][MEDIA]", "Transfer completed saved=${meta.fileName} mime=${meta.mimeType} bytes=${meta.fileSize}")

        sendJson(endpointId, JSONObject().apply {
            put("type", "FILE_SAVED")
            put("payloadId", payloadId)
        })

        if (receiverSavedCount >= receiverExpectedCount) {
            isCompleted = true
            isTransferActive = false
            releaseLocks()

            val savedItem = ActiveMediaItem(
                uriString = saved.second,
                name = meta.fileName,
                size = meta.fileSize,
                mimeType = meta.mimeType,
                source = "INCOMING",
                updatedAtMs = System.currentTimeMillis(),
                durationMs = if (meta.fileIndex == 0) incomingDurationMs else 0L,
                pageCount = if (meta.fileIndex == 0) incomingPageCount else 0,
                aspectRatio = if (meta.fileIndex == 0) incomingAspectRatio else 0f,
                previewPath = if (meta.fileIndex == 0) incomingPreviewPath else ""
            ).let {
                if (it.previewPath.isBlank()) {
                    MediaPreviewHelper.extractMetadataAndPreview(context, it).item
                } else {
                    it
                }
            }
            val senderDisplay = peerName
            GestureSharePrefs.appendTransferHistory(
                context = context,
                direction = "received",
                title = if (receiverSavedCount > 1) "$receiverSavedCount files (${meta.fileName})" else meta.fileName,
                peerName = senderDisplay,
                size = receiverCompletedBytes,
                viaAir = true,
                uri = saved.second,
                mimeType = meta.mimeType
            )

            GestureShareBus.update {
                it.copy(
                    sessionPhase = "completed",
                    transferStage = "COMPLETED",
                    progress = 1f,
                    bytesTransferred = receiverCompletedBytes,
                    totalBytes = max(receiverSessionTotalBytes, receiverCompletedBytes),
                    activeMedia = savedItem,
                    savedDisplayPath = saved.first,
                    savedUri = saved.second,
                    statusMessage = if (receiverSavedCount > 1) {
                        "Saved $receiverSavedCount files to Downloads/THROW"
                    } else {
                        "Saved to ${saved.first}"
                    }
                )
            }

            // Smoothly open dedicated viewer after completion card expansion (~360ms)
            mainHandler.postDelayed({
                launchReceivedMediaViewer(savedItem, senderDisplay)
            }, 360L)

            try { connectionsClient.disconnectFromEndpoint(endpointId) } catch (_: Exception) {}
            connectedEndpointId = null
            activeRole = "idle"
            onSessionFinished()
        }
    }

    private fun saveToDownloads(
        payload: Payload,
        fileName: String,
        mimeType: String,
        expectedSize: Long,
        expectedSha256: String
    ): Pair<String, String> {
        val resolver = context.contentResolver
        val pFile = payload.asFile() ?: throw IllegalStateException("Missing payload file")

        fun openInput(): InputStream {
            pFile.asUri()?.let { u -> resolver.openInputStream(u)?.let { return it } }
            @Suppress("DEPRECATION")
            pFile.asJavaFile()?.let { f -> if (f.exists()) return FileInputStream(f) }
            throw IllegalStateException("Cannot open received file stream")
        }

        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        val digest = if (expectedSha256.isNotBlank()) MessageDigest.getInstance("SHA-256") else null
        var written = 0L

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/THROW")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Cannot create destination file")
            try {
                @Suppress("DEPRECATION")
                val srcJavaFile = if (digest == null) pFile.asJavaFile() else null
                var usedZeroCopy = false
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
                                    written = pos
                                    usedZeroCopy = true
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
                if (!usedZeroCopy) {
                    openInput().use { input ->
                        resolver.openOutputStream(destUri)?.use { output ->
                            while (true) {
                                val r = input.read(buffer)
                                if (r <= 0) break
                                output.write(buffer, 0, r)
                                digest?.update(buffer, 0, r)
                                written += r
                            }
                            output.flush()
                        } ?: throw IllegalStateException("Cannot open output stream")
                    }
                }
                if (expectedSize > 0L && written != expectedSize) {
                    throw IllegalStateException("Byte verification mismatch ($written/$expectedSize)")
                }
                if (digest != null) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                        throw IllegalStateException("Integrity SHA-256 mismatch")
                    }
                }
                resolver.update(destUri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                return "Downloads/THROW/$fileName" to destUri.toString()
            } catch (e: Exception) {
                try { resolver.delete(destUri, null, null) } catch (_: Exception) {}
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "THROW")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, fileName)
            openInput().use { input ->
                FileOutputStream(outFile).use { output ->
                    while (true) {
                        val r = input.read(buffer)
                        if (r <= 0) break
                        output.write(buffer, 0, r)
                        digest?.update(buffer, 0, r)
                        written += r
                    }
                    output.flush()
                }
            }
            if (expectedSize > 0L && written != expectedSize) {
                outFile.delete()
                throw IllegalStateException("Byte verification mismatch ($written/$expectedSize)")
            }
            if (digest != null) {
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                    outFile.delete()
                    throw IllegalStateException("Integrity SHA-256 mismatch")
                }
            }
            MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf(mimeType), null)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            return "Downloads/THROW/${outFile.name}" to uri.toString()
        }
    }

    // ------------------------------------------------------------------------
    // Discovery Timers & Connection Helpers
    // ------------------------------------------------------------------------

    private fun scheduleDiscoveryTimers() {
        cancelTimers()
        initialWindowElapsed = false
        val windowRun = Runnable {
            initialWindowElapsed = true
            if (activeRole != "send" || isConnecting || connectedEndpointId != null) return@Runnable
            val list = discoveredCandidates.values.toList()
            when {
                list.size == 1 -> {
                    cancelTimers()
                    connectToReceiver(list.first())
                }
                list.size > 1 -> {
                    cancelTimers()
                    GestureShareBus.update {
                        it.copy(
                            sessionPhase = "select_receiver",
                            candidates = list,
                            statusMessage = "Multiple THROW receivers found — select recipient"
                        )
                    }
                }
            }
        }
        discoveryWindowRunnable = windowRun
        mainHandler.postDelayed(windowRun, DISCOVERY_WINDOW_MS)

        // Nudge discovery at 9s, 18s, 27s if still empty (clears stale BLE/Wi-Fi Direct scan caches)
        val nudgeRun = object : Runnable {
            override fun run() {
                if (activeRole != "send" || isConnecting || connectedEndpointId != null || discoveredCandidates.isNotEmpty()) {
                    return
                }
                val sid = sessionId
                try { connectionsClient.stopDiscovery() } catch (_: Exception) {}
                mainHandler.postDelayed({
                    if (activeRole != "send" || sessionId != sid || isConnecting || connectedEndpointId != null) return@postDelayed
                    val opts = DiscoveryOptions.Builder()
                        .setStrategy(Strategy.P2P_POINT_TO_POINT)
                        .setLowPower(false)
                        .build()
                    connectionsClient.startDiscovery(SERVICE_ID, discoveryCallback, opts)
                    mainHandler.postDelayed(this, 9_000L)
                }, 220L)
            }
        }
        discoveryNudgeRunnable = nudgeRun
        mainHandler.postDelayed(nudgeRun, 9_000L)

        val timeoutRun = Runnable {
            if (activeRole == "send" && !isConnecting && connectedEndpointId == null) {
                val list = discoveredCandidates.values.toList()
                when {
                    list.size == 1 -> connectToReceiver(list.first())
                    list.size > 1 -> GestureShareBus.update {
                        it.copy(
                            sessionPhase = "select_receiver",
                            candidates = list,
                            statusMessage = "Select intended THROW receiver"
                        )
                    }
                    else -> {
                        emitError("No active THROW receiver found (45s). On the other phone, do Fist→Open to receive.")
                        reset(disconnect = true)
                    }
                }
            }
        }
        discoveryTimeoutRunnable = timeoutRun
        mainHandler.postDelayed(timeoutRun, DISCOVERY_TIMEOUT_MS)
    }

    private fun scheduleReceiverExpiry() {
        cancelTimers()
        val expRun = Runnable {
            if (activeRole == "receive" && connectedEndpointId == null && !isTransferActive) {
                emitError("Receive window expired (3 min). Do Fist→Open again when ready.")
                reset(disconnect = true)
            }
        }
        sessionExpiryRunnable = expRun
        mainHandler.postDelayed(expRun, SESSION_TTL_MS)
    }

    private fun connectToReceiver(candidate: DiscoveredReceiverCandidate) {
        isConnecting = true
        peerName = candidate.deviceName
        try { connectionsClient.stopDiscovery() } catch (_: Exception) {}

        GestureShareBus.update {
            it.copy(
                sessionPhase = "connecting",
                transferStage = "CONNECTING",
                peerDeviceName = candidate.deviceName,
                candidates = emptyList(),
                statusMessage = "Connecting to ${candidate.deviceName}..."
            )
        }

        val connTimeout = Runnable {
            if (isConnecting && !isCancelling) {
                emitError("Connection to ${candidate.deviceName} timed out.")
                reset(disconnect = true)
            }
        }
        connectionTimeoutRunnable = connTimeout
        mainHandler.postDelayed(connTimeout, CONNECTION_TIMEOUT_MS)

        val opts = ConnectionOptions.Builder()
            .setConnectionType(ConnectionType.DISRUPTIVE)
            .setLowPower(false)
            .build()

        mainHandler.postDelayed({
            if (!isConnecting || isCancelling) return@postDelayed
            connectionsClient.requestConnection(
                resolveDeviceName(),
                candidate.endpointId,
                connectionCallback,
                opts
            ).addOnFailureListener { e ->
                cancelConnectionTimeout()
                emitError("Connection failed: ${e.message}")
                reset(disconnect = true)
            }
        }, 80L)
    }

    private fun cancelConnectionTimeout() {
        connectionTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        connectionTimeoutRunnable = null
    }

    private fun cancelTimers() {
        discoveryWindowRunnable?.let { mainHandler.removeCallbacks(it) }
        discoveryWindowRunnable = null
        discoveryTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        discoveryTimeoutRunnable = null
        postFoundSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        postFoundSettleRunnable = null
        discoveryNudgeRunnable?.let { mainHandler.removeCallbacks(it) }
        discoveryNudgeRunnable = null
        sessionExpiryRunnable?.let { mainHandler.removeCallbacks(it) }
        sessionExpiryRunnable = null
        cancelConnectionTimeout()
    }

    private fun reset(disconnect: Boolean) {
        cancelTimers()
        try { connectionsClient.stopDiscovery() } catch (_: Exception) {}
        try { connectionsClient.stopAdvertising() } catch (_: Exception) {}
        if (disconnect) {
            try { connectionsClient.stopAllEndpoints() } catch (_: Exception) {}
        }
        closeSenderPfd()
        cleanupIncomingPayloads()
        releaseLocks()

        e2eeKeyPair = null
        e2eeCtx = null
        e2eeReadySignal.close()
        activeRole = "idle"
        sessionId = null
        connectedEndpointId = null
        isConnecting = false
        isTransferActive = false
        activePayloadId = null
        awaitingSaveAckPayloadId = null
        receiverAuthenticated = false
        incomingPreviewPath = ""
        incomingAspectRatio = 0f
        incomingDurationMs = 0L
        incomingPageCount = 0
        discoveredCandidates.clear()
        sendQueue.clear()
    }

    private fun cleanupIncomingPayloads() {
        for ((_, p) in incomingPayloadMap) {
            deleteTempFile(p)
        }
        incomingPayloadMap.clear()
        incomingMetaMap.clear()
        incomingMetaSignals.clear()
        incomingShaMap.clear()
        incomingShaSignals.clear()
        streamVerifiedMap.clear()
        streamSuccessSet.clear()
        streamCompletedSet.clear()
    }

    private fun emitProgress(transferred: Long, total: Long) {
        val elapsed = max(1L, System.currentTimeMillis() - transferStartMs)
        val speedBps = if (elapsed > 200L) (transferred.toDouble() * 1000.0) / elapsed.toDouble() else 0.0
        val prog = if (total > 0L) (transferred.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
        GestureShareBus.update {
            it.copy(
                progress = prog,
                bytesTransferred = transferred,
                totalBytes = total,
                speedBps = speedBps
            )
        }
    }

    private fun emitError(message: String) {
        Log.e(TAG, message)
        GestureShareBus.update {
            it.copy(
                sessionRole = "idle",
                sessionPhase = "error",
                transferStage = "FAILED",
                statusMessage = message,
                candidates = emptyList()
            )
        }
        onSessionFinished()
    }

    private fun launchReceivedMediaViewer(item: ActiveMediaItem, senderName: String) {
        val viewerIntent = Intent(context, ThrowMediaViewerActivity::class.java).apply {
            putExtra(ThrowMediaViewerActivity.EXTRA_URI, item.uriString)
            putExtra(ThrowMediaViewerActivity.EXTRA_MIME, item.mimeType)
            putExtra(ThrowMediaViewerActivity.EXTRA_NAME, item.name)
            putExtra(ThrowMediaViewerActivity.EXTRA_SENDER, senderName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        // Always post a permitted tap-to-open notification fallback in case OEM BAL blocks auto-launch
        try {
            val mgr = context.getSystemService(NotificationManager::class.java)
            if (mgr != null) {
                val chanId = "throw_received_media"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val ch = NotificationChannel(
                        chanId,
                        "Received Files",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Open received images, videos, and PDFs"
                    }
                    mgr.createNotificationChannel(ch)
                }
                val pi = PendingIntent.getActivity(
                    context,
                    7399,
                    viewerIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(context, chanId)
                    .setSmallIcon(R.drawable.ic_throw_tile)
                    .setContentTitle("Received ${item.name}")
                    .setContentText("From $senderName · Tap to open")
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pi)
                    .build()
                mgr.notify(7399, notif)
            }
        } catch (_: Exception) {}

        try {
            context.startActivity(viewerIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Auto-launch ThrowMediaViewerActivity restricted: ${e.message}")
        }
    }

    private fun sendRawJsonBytes(endpointId: String, json: JSONObject) {
        try {
            connectionsClient.sendPayload(
                endpointId,
                Payload.fromBytes(json.toString().toByteArray(StandardCharsets.UTF_8))
            )
        } catch (_: Exception) {}
    }

    private fun sendJson(endpointId: String, json: JSONObject) {
        try {
            val ctx = e2eeCtx ?: run {
                e2eeReadySignal.block(4000L)
                e2eeCtx
            } ?: return
            val wire = ThrowE2eeCrypto.encryptControlJson(ctx, json)
            connectionsClient.sendPayload(
                endpointId,
                Payload.fromBytes(wire.toByteArray(StandardCharsets.UTF_8))
            )
        } catch (_: Exception) {}
    }

    private fun closeSenderPfd() {
        try { senderPfd?.close() } catch (_: Exception) {}
        senderPfd = null
        try { senderStreamOut?.close() } catch (_: Exception) {}
        senderStreamOut = null
    }

    private fun deleteTempFile(payload: Payload?) {
        val pf = payload?.asFile() ?: return
        try {
            @Suppress("DEPRECATION")
            pf.asJavaFile()?.delete()
        } catch (_: Exception) {}
        try { pf.asUri()?.let { context.contentResolver.delete(it, null, null) } } catch (_: Exception) {}
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ThrowApp::GestureWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire(30 * 60 * 1000L)
        } catch (_: Exception) {}
        try {
            if (wifiLock == null) {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "ThrowApp::GestureWifiLock")
                wifiLock?.setReferenceCounted(false)
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun resolveDeviceName(): String {
        return GestureSharePrefs.resolveEffectiveDeviceName(context)
    }

    private fun launchSpotifySearch(query: String) {
        val encoded = Uri.encode(query)
        try {
            val appIntent = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:$encoded")).apply {
                setPackage("com.spotify.music")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(appIntent)
        } catch (_: Exception) {
            try {
                val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://open.spotify.com/search/$encoded")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(webIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Unable to launch Spotify search: ${e.message}")
            }
        }
    }

    private fun launchYouTubeVideo(query: String, directLink: String) {
        // 1. Direct YouTube video URL if present
        if (directLink.startsWith("http") || directLink.startsWith("vnd.youtube:")) {
            try {
                val directIntent = Intent(Intent.ACTION_VIEW, Uri.parse(directLink)).apply {
                    setPackage("com.google.android.youtube")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(directIntent)
                return
            } catch (_: Exception) {}
        }

        // 2. Ask YouTube app to play top matching video directly
        try {
            val playSearchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage("com.google.android.youtube")
                putExtra(SearchManager.QUERY, query)
                putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/video")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(playSearchIntent)
            return
        } catch (_: Exception) {}

        // 3. Fallback to YouTube in-app search
        try {
            val appSearch = Intent(Intent.ACTION_SEARCH).apply {
                setPackage("com.google.android.youtube")
                putExtra(SearchManager.QUERY, query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(appSearch)
            return
        } catch (_: Exception) {}

        // 4. Web fallback
        try {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(webIntent)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to launch YouTube video/search: ${e.message}")
        }
    }

    private fun sanitizeName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/')
            .replace("..", "_").replace(Regex("[\\x00-\\x1F\\x7F<>:\"|?*]"), "_").trim()
        return if (base.isBlank()) "media_${System.currentTimeMillis()}" else base.take(180)
    }
}
