package com.throwapp.anywhere

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ConditionVariable
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.throwapp.ThrowTransferKeepAliveService
import com.throwapp.crypto.ThrowE2eeCrypto
import com.throwapp.systemgesture.GestureSharePrefs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

data class AnywhereFileItem(
    val uri: String,
    val name: String,
    val size: Long,
    val mimeType: String
)

data class AnywhereSavedFile(
    val fileName: String,
    val fileSize: Long,
    val savedUri: String,
    val displayPath: String,
    val mimeType: String,
    val sha256: String
)

data class AnywhereUiState(
    val role: String = "idle", // idle | send | receive
    val phase: String = "idle", // idle | creating | waiting_for_peer | joining | awaiting_acceptance | connecting | transferring | verifying | completed | error
    val roomId: String = "",
    val code: String = "",
    val expiresAtMs: Long = 0L,
    val peerName: String = "",
    val iceState: String = "NEW",
    val statusMessage: String = "",
    val errorMessage: String = "",
    val files: List<AnywhereFileItem> = emptyList(),
    val savedFiles: List<AnywhereSavedFile> = emptyList(),
    val durationMs: Long = 0L
)

data class AnywhereProgress(
    val role: String,
    val fileIndex: Int,
    val fileCount: Int,
    val fileName: String,
    val fileBytesTransferred: Long,
    val fileTotalBytes: Long,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val progress: Double,
    val speedBps: Double,
    val etaSeconds: Double
)

class ThrowAnywhereManager(
    private val context: Context,
    private val onState: (AnywhereUiState) -> Unit,
    private val onProgress: (AnywhereProgress) -> Unit
) {
    companion object {
        private const val CHUNK_SIZE = 64 * 1024 // 64 KB WebRTC SCTP safe chunk
        private const val HIGH_WATERMARK_BYTES = 4L * 1024L * 1024L
        private const val PROGRESS_EMIT_MS = 85L
        private const val ICE_CONNECT_TIMEOUT_MS = 28_000L
        private const val HEARTBEAT_INTERVAL_MS = 25_000L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var webrtcInitialized = false
    private var peerFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null

    @Volatile private var currentState = AnywhereUiState()
    @Volatile private var peerToken: String = ""
    @Volatile private var signalCursor: Long = 0L
    @Volatile private var sessionCancelled = false
    @Volatile private var receiverAccepted = false
    @Volatile private var remoteSdpSet = false
    @Volatile private var offerCreated = false
    @Volatile private var hasTurnConfigured = false
    @Volatile private var isConnected = false
    @Volatile private var transferStarted = false
    @Volatile private var sessionStartMs = 0L
    @Volatile private var lastProgressEmitMs = 0L
    @Volatile private var e2eeKeyPair: KeyPair? = null
    @Volatile private var e2eeCtx: ThrowE2eeCrypto.SessionCipherContext? = null

    private val pollInFlight = AtomicBoolean(false)
    private var pollFuture: ScheduledFuture<*>? = null
    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var iceTimeoutRunnable: Runnable? = null

    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()
    private val bufferDrainSignal = ConditionVariable(false)
    private val fileVerifySignal = ConditionVariable(false)
    @Volatile private var lastVerifiedFileIndex = -1
    @Volatile private var lastVerifyError: String? = null

    // Receiver streaming state
    private var rxExpectedCount = 0
    private var rxTotalBytes = 0L
    private var rxCompletedBytes = 0L
    private var rxCurrentFileIndex = -1
    private var rxCurrentFileName = ""
    private var rxCurrentFileSize = 0L
    private var rxCurrentMimeType = "application/octet-stream"
    private var rxExpectedSeq = 0L
    private var rxBytesWrittenCurrent = 0L
    private var rxDestUri: Uri? = null
    private var rxDestFile: File? = null
    private var rxOutStream: OutputStream? = null
    private var rxDigest: MessageDigest? = null
    private val rxSavedList = mutableListOf<AnywhereSavedFile>()

    fun getCurrentState(): AnywhereUiState = currentState

    fun checkBackendHealth(overrideUrl: String?): JSONObject {
        val base = resolveBaseUrl(overrideUrl)
        val req = Request.Builder().url("$base/health").get().build()
        httpClient.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IllegalStateException("Backend returned HTTP ${res.code}")
            }
            return JSONObject(body)
        }
    }

    fun createShare(files: List<AnywhereFileItem>) {
        if (files.isEmpty()) {
            emitError("Select at least one file to share via THROW Anywhere.")
            return
        }
        val baseUrl = resolveBaseUrl(null)
        if (baseUrl.isBlank()) {
            emitError("Set your THROW Anywhere Signaling Server URL in Settings first.")
            return
        }

        resetInternal(notifyBackendDelete = false)
        sessionCancelled = false
        val localName = GestureSharePrefs.resolveEffectiveDeviceName(context)

        updateState(
            AnywhereUiState(
                role = "send",
                phase = "creating",
                files = files,
                statusMessage = "Creating encrypted room..."
            )
        )

        ioExecutor.execute {
            try {
                val filesJson = JSONArray()
                for (f in files) {
                    filesJson.put(JSONObject().apply {
                        put("name", f.name)
                        put("size", f.size)
                        put("mimeType", f.mimeType)
                    })
                }
                val body = JSONObject().apply {
                    put("senderName", localName)
                    put("files", filesJson)
                }
                val res = postJson("$baseUrl/api/v1/rooms", body, null)
                val roomId = res.getString("roomId")
                val code = res.getString("code")
                val token = res.getString("senderToken")
                val expiresAtMs = res.getLong("expiresAtMs")

                if (sessionCancelled) return@execute

                peerToken = token
                updateState(
                    currentState.copy(
                        phase = "waiting_for_peer",
                        roomId = roomId,
                        code = code,
                        expiresAtMs = expiresAtMs,
                        statusMessage = "Share code ready — waiting for receiver..."
                    )
                )

                initWebRtcPeer(isSender = true)
                startSignalingLoop(baseUrl, roomId)
            } catch (e: Exception) {
                if (!sessionCancelled) {
                    emitError(mapHttpError("Unable to create room", e))
                    resetInternal(notifyBackendDelete = false)
                }
            }
        }
    }

    fun joinShare(rawCode: String) {
        val baseUrl = resolveBaseUrl(null)
        if (baseUrl.isBlank()) {
            emitError("Set your THROW Anywhere Signaling Server URL in Settings first.")
            return
        }

        resetInternal(notifyBackendDelete = false)
        sessionCancelled = false
        receiverAccepted = false
        val localName = GestureSharePrefs.resolveEffectiveDeviceName(context)

        updateState(
            AnywhereUiState(
                role = "receive",
                phase = "joining",
                code = rawCode.trim().uppercase(),
                statusMessage = "Verifying 8-character code..."
            )
        )

        ioExecutor.execute {
            try {
                val body = JSONObject().apply {
                    put("code", rawCode.trim())
                    put("receiverName", localName)
                }
                val res = postJson("$baseUrl/api/v1/rooms/join", body, null)
                if (sessionCancelled) return@execute

                val roomId = res.getString("roomId")
                val formattedCode = res.optString("code", rawCode.trim().uppercase())
                val token = res.getString("receiverToken")
                val senderName = res.optString("senderName", "Sender Device")
                val expiresAtMs = res.optLong("expiresAtMs", 0L)
                val filesArr = res.optJSONArray("files") ?: JSONArray()
                val incomingFiles = mutableListOf<AnywhereFileItem>()
                var total = 0L
                for (i in 0 until filesArr.length()) {
                    val f = filesArr.getJSONObject(i)
                    val sz = f.optLong("size", 0L)
                    total += sz
                    incomingFiles.add(
                        AnywhereFileItem(
                            uri = "",
                            name = f.optString("name", "file"),
                            size = sz,
                            mimeType = f.optString("mimeType", "application/octet-stream")
                        )
                    )
                }
                rxExpectedCount = incomingFiles.size
                rxTotalBytes = total

                peerToken = token
                updateState(
                    currentState.copy(
                        phase = "awaiting_acceptance",
                        roomId = roomId,
                        code = formattedCode,
                        expiresAtMs = expiresAtMs,
                        peerName = senderName,
                        files = incomingFiles,
                        statusMessage = "Paired with $senderName — confirm to connect & receive"
                    )
                )

                initWebRtcPeer(isSender = false)
                startSignalingLoop(baseUrl, roomId)
            } catch (e: Exception) {
                if (!sessionCancelled) {
                    emitError(mapHttpError("Could not join code", e))
                    resetInternal(notifyBackendDelete = false)
                }
            }
        }
    }

    fun acceptIncomingTransfer() {
        if (currentState.role != "receive" || sessionCancelled) return
        receiverAccepted = true
        updateState(
            currentState.copy(
                phase = if (isConnected) "transferring" else "connecting",
                statusMessage = if (isConnected) "Starting encrypted transfer..." else "Establishing direct P2P connection..."
            )
        )
        sendDataChannelControlIfOpen("ACCEPT")
    }

    fun rejectIncomingTransfer() {
        if (currentState.role != "receive") return
        sendDataChannelControlIfOpen("REJECT")
        cancelSession()
    }

    fun renewSession() {
        val roomId = currentState.roomId
        val token = peerToken
        val baseUrl = resolveBaseUrl(null)
        if (roomId.isBlank() || token.isBlank() || baseUrl.isBlank()) return
        ioExecutor.execute {
            try {
                val res = postJson("$baseUrl/api/v1/rooms/$roomId/heartbeat", JSONObject(), token)
                val nextExp = res.optLong("expiresAtMs", currentState.expiresAtMs)
                updateState(currentState.copy(expiresAtMs = nextExp))
            } catch (_: Exception) {}
        }
    }

    fun cancelSession() {
        sessionCancelled = true
        sendDataChannelControlIfOpen("CANCEL")
        resetInternal(notifyBackendDelete = true)
        updateState(AnywhereUiState(role = "idle", phase = "idle"))
    }

    fun destroy() {
        resetInternal(notifyBackendDelete = false)
        ioExecutor.shutdownNow()
        sendExecutor.shutdownNow()
        scheduler.shutdownNow()
        try {
            peerFactory?.dispose()
        } catch (_: Exception) {}
        peerFactory = null
    }

    // ------------------------------------------------------------------------
    // WebRTC Initialization & Signaling
    // ------------------------------------------------------------------------

    private fun ensurePeerFactory() {
        if (!webrtcInitialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            webrtcInitialized = true
        }
        if (peerFactory == null) {
            peerFactory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        }
    }

    private fun buildIceServers(): List<PeerConnection.IceServer> {
        val cfg = GestureSharePrefs.getAnywhereIceConfig(context)
        val list = mutableListOf<PeerConnection.IceServer>()
        val stunUrl = cfg["stunUrl"].orEmpty().ifBlank { "stun:stun.l.google.com:19302" }
        list.add(PeerConnection.IceServer.builder(stunUrl).createIceServer())
        if (stunUrl != "stun:stun1.l.google.com:19302") {
            list.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer())
        }
        val turnUrl = cfg["turnUrl"].orEmpty().trim()
        val turnUser = cfg["turnUsername"].orEmpty()
        val turnPass = cfg["turnCredential"].orEmpty()
        hasTurnConfigured = turnUrl.isNotBlank()
        if (hasTurnConfigured) {
            list.add(
                PeerConnection.IceServer.builder(turnUrl)
                    .setUsername(turnUser)
                    .setPassword(turnPass)
                    .createIceServer()
            )
        }
        return list
    }

    private fun initWebRtcPeer(isSender: Boolean) {
        ensurePeerFactory()
        val factory = peerFactory ?: throw IllegalStateException("WebRTC initialization failed")

        remoteSdpSet = false
        offerCreated = false
        isConnected = false
        e2eeKeyPair = ThrowE2eeCrypto.generateEphemeralKeyPair()
        e2eeCtx = null
        synchronized(pendingRemoteCandidates) { pendingRemoteCandidates.clear() }

        val rtcConfig = PeerConnection.RTCConfiguration(buildIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            iceTransportsType = PeerConnection.IceTransportsType.ALL
        }

        val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                val stateStr = newState?.name ?: "UNKNOWN"
                updateState(currentState.copy(iceState = stateStr))
                when (newState) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        cancelIceTimeout()
                        isConnected = true
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        cancelIceTimeout()
                        if (!sessionCancelled && currentState.phase != "completed") {
                            val turnHint = if (hasTurnConfigured) {
                                "WebRTC connection failed across direct P2P and TURN relay."
                            } else {
                                "Direct P2P connection blocked by network NAT/firewall. Configure a TURN server in Settings → THROW Anywhere."
                            }
                            emitError(turnHint)
                            resetInternal(notifyBackendDelete = true)
                        }
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        if (!sessionCancelled && currentState.phase == "transferring") {
                            scheduleIceTimeout(12_000L)
                        }
                    }
                    else -> {}
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null || sessionCancelled) return
                val roomId = currentState.roomId
                val token = peerToken
                val baseUrl = resolveBaseUrl(null)
                if (roomId.isBlank() || token.isBlank() || baseUrl.isBlank()) return
                ioExecutor.execute {
                    try {
                        val payload = JSONObject().apply {
                            put("sdpMid", candidate.sdpMid ?: "")
                            put("sdpMLineIndex", candidate.sdpMLineIndex)
                            put("candidate", candidate.sdp)
                        }
                        postJson(
                            "$baseUrl/api/v1/rooms/$roomId/signals",
                            JSONObject().apply {
                                put("type", "candidate")
                                put("payload", payload)
                            },
                            token
                        )
                    } catch (_: Exception) {}
                }
            }

            override fun onDataChannel(dc: DataChannel?) {
                if (dc != null && !isSender) {
                    attachDataChannel(dc)
                }
            }
        }) ?: throw IllegalStateException("Failed to create RTCPeerConnection")

        peerConnection = pc

        if (isSender) {
            val init = DataChannel.Init().apply {
                ordered = true
            }
            val dc = pc.createDataChannel("throw-file-channel", init)
            attachDataChannel(dc)
        }
    }

    private fun startSenderOffer() {
        val pc = peerConnection ?: return
        if (offerCreated || sessionCancelled) return
        offerCreated = true
        scheduleIceTimeout(ICE_CONNECT_TIMEOUT_MS)

        updateState(
            currentState.copy(
                phase = "connecting",
                statusMessage = "Negotiating WebRTC direct link with ${currentState.peerName}..."
            )
        )

        val constraints = MediaConstraints()
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null || sessionCancelled) return
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        val baseUrl = resolveBaseUrl(null)
                        val roomId = currentState.roomId
                        val token = peerToken
                        ioExecutor.execute {
                            try {
                                postJson(
                                    "$baseUrl/api/v1/rooms/$roomId/signals",
                                    JSONObject().apply {
                                        put("type", "offer")
                                        put("payload", JSONObject().apply {
                                            put("type", sdp.type.canonicalForm())
                                            put("sdp", sdp.description)
                                            e2eeKeyPair?.let { kp ->
                                                put("e2eePub", ThrowE2eeCrypto.encodePublicKey(kp.public))
                                            }
                                        })
                                    },
                                    token
                                )
                            } catch (e: Exception) {
                                if (!sessionCancelled) {
                                    emitError(mapHttpError("Failed sending WebRTC offer", e))
                                }
                            }
                        }
                    }
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(err: String?) {
                        if (!sessionCancelled) emitError("WebRTC offer error: $err")
                    }
                }, sdp)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) {
                if (!sessionCancelled) emitError("Unable to create WebRTC offer: $err")
            }
            override fun onSetFailure(p0: String?) {}
        }, constraints)
    }

    private fun handleRemoteOffer(payload: JSONObject) {
        val pc = peerConnection ?: return
        val sdpStr = payload.optString("sdp", "")
        if (sdpStr.isBlank()) return
        val remotePubB64 = payload.optString("e2eePub", "")
        if (remotePubB64.isNotBlank()) {
            val kp = e2eeKeyPair
            if (kp != null) {
                e2eeCtx = ThrowE2eeCrypto.deriveSessionContext(
                    localPrivateKey = kp.private,
                    localPublicKey = kp.public,
                    remotePublicKey = ThrowE2eeCrypto.decodePublicKey(remotePubB64),
                    contextTag = currentState.roomId
                )
            }
        }
        scheduleIceTimeout(ICE_CONNECT_TIMEOUT_MS)

        val offerDesc = SessionDescription(SessionDescription.Type.OFFER, sdpStr)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                remoteSdpSet = true
                flushPendingRemoteCandidates(pc)

                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(ans: SessionDescription?) {
                        if (ans == null || sessionCancelled) return
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onSetSuccess() {
                                val baseUrl = resolveBaseUrl(null)
                                val roomId = currentState.roomId
                                val token = peerToken
                                ioExecutor.execute {
                                    try {
                                        postJson(
                                            "$baseUrl/api/v1/rooms/$roomId/signals",
                                            JSONObject().apply {
                                                put("type", "answer")
                                                put("payload", JSONObject().apply {
                                                    put("type", ans.type.canonicalForm())
                                                    put("sdp", ans.description)
                                                    e2eeKeyPair?.let { kp ->
                                                        put("e2eePub", ThrowE2eeCrypto.encodePublicKey(kp.public))
                                                    }
                                                })
                                            },
                                            token
                                        )
                                    } catch (_: Exception) {}
                                }
                            }
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onCreateFailure(p0: String?) {}
                            override fun onSetFailure(err: String?) {
                                if (!sessionCancelled) emitError("WebRTC answer error: $err")
                            }
                        }, ans)
                    }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(err: String?) {
                        if (!sessionCancelled) emitError("Failed to create WebRTC answer: $err")
                    }
                    override fun onSetFailure(p0: String?) {}
                }, MediaConstraints())
            }
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(err: String?) {
                if (!sessionCancelled) emitError("Invalid remote offer: $err")
            }
        }, offerDesc)
    }

    private fun handleRemoteAnswer(payload: JSONObject) {
        val pc = peerConnection ?: return
        val sdpStr = payload.optString("sdp", "")
        if (sdpStr.isBlank()) return
        val remotePubB64 = payload.optString("e2eePub", "")
        if (remotePubB64.isNotBlank()) {
            val kp = e2eeKeyPair
            if (kp != null) {
                e2eeCtx = ThrowE2eeCrypto.deriveSessionContext(
                    localPrivateKey = kp.private,
                    localPublicKey = kp.public,
                    remotePublicKey = ThrowE2eeCrypto.decodePublicKey(remotePubB64),
                    contextTag = currentState.roomId
                )
            }
        }
        val ansDesc = SessionDescription(SessionDescription.Type.ANSWER, sdpStr)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                remoteSdpSet = true
                flushPendingRemoteCandidates(pc)
            }
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(err: String?) {
                if (!sessionCancelled) emitError("Invalid remote answer: $err")
            }
        }, ansDesc)
    }

    private fun handleRemoteCandidate(payload: JSONObject) {
        val pc = peerConnection ?: return
        val sdpMid = payload.optString("sdpMid", "")
        val idx = payload.optInt("sdpMLineIndex", 0)
        val cand = payload.optString("candidate", "")
        if (cand.isBlank()) return
        val ice = IceCandidate(sdpMid, idx, cand)
        synchronized(pendingRemoteCandidates) {
            if (remoteSdpSet) {
                pc.addIceCandidate(ice)
            } else {
                pendingRemoteCandidates.add(ice)
            }
        }
    }

    private fun flushPendingRemoteCandidates(pc: PeerConnection) {
        synchronized(pendingRemoteCandidates) {
            for (c in pendingRemoteCandidates) {
                pc.addIceCandidate(c)
            }
            pendingRemoteCandidates.clear()
        }
    }

    // ------------------------------------------------------------------------
    // Adaptive Short-Request HTTPS Polling & Heartbeat
    // ------------------------------------------------------------------------

    private fun startSignalingLoop(baseUrl: String, roomId: String) {
        stopSignalingLoop()
        signalCursor = 0L

        val pollTask = Runnable {
            if (sessionCancelled || currentState.roomId != roomId) return@Runnable
            if (currentState.phase == "completed" || currentState.phase == "error") return@Runnable
            if (!pollInFlight.compareAndSet(false, true)) return@Runnable
            try {
                val res = getJson("$baseUrl/api/v1/rooms/$roomId/signals?cursor=$signalCursor", peerToken)
                signalCursor = res.optLong("nextCursor", signalCursor)
                val peerJoined = res.optBoolean("peerJoined", false)
                val remotePeerName = res.optString("peerName", "").takeIf { it != "null" }.orEmpty()

                if (currentState.role == "send" && peerJoined && !offerCreated) {
                    updateState(currentState.copy(peerName = remotePeerName.ifBlank { "Receiver" }))
                    startSenderOffer()
                }

                val msgs = res.optJSONArray("messages")
                if (msgs != null) {
                    for (i in 0 until msgs.length()) {
                        val m = msgs.getJSONObject(i)
                        val type = m.optString("type", "")
                        val payload = m.optJSONObject("payload") ?: JSONObject()
                        when (type) {
                            "offer" -> if (currentState.role == "receive") handleRemoteOffer(payload)
                            "answer" -> if (currentState.role == "send") handleRemoteAnswer(payload)
                            "candidate" -> handleRemoteCandidate(payload)
                            "bye", "reject" -> {
                                if (!sessionCancelled && currentState.phase != "completed") {
                                    emitError("The other device cancelled the transfer.")
                                    resetInternal(notifyBackendDelete = false)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                val msg = e.message ?: ""
                if (msg.contains("410") || msg.contains("EXPIRED")) {
                    if (!sessionCancelled && currentState.phase != "completed") {
                        emitError("Share session expired before connecting.")
                        resetInternal(notifyBackendDelete = false)
                    }
                }
            } finally {
                pollInFlight.set(false)
            }
        }

        pollFuture = scheduler.scheduleWithFixedDelay(pollTask, 150L, 1250L, TimeUnit.MILLISECONDS)

        heartbeatFuture = scheduler.scheduleWithFixedDelay({
            if (sessionCancelled || currentState.roomId != roomId) return@scheduleWithFixedDelay
            if (currentState.phase == "completed" || currentState.phase == "error") return@scheduleWithFixedDelay
            try {
                postJson("$baseUrl/api/v1/rooms/$roomId/heartbeat", JSONObject(), peerToken)
            } catch (_: Exception) {}
        }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopSignalingLoop() {
        pollFuture?.cancel(false)
        pollFuture = null
    }

    private fun stopHeartbeatLoop() {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
    }

    // ------------------------------------------------------------------------
    // RTCDataChannel Streaming & Integrity Engine
    // ------------------------------------------------------------------------

    private fun attachDataChannel(dc: DataChannel) {
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {
                if ((dataChannel?.bufferedAmount() ?: 0L) < HIGH_WATERMARK_BYTES / 2) {
                    bufferDrainSignal.open()
                }
            }

            override fun onStateChange() {
                when (dc.state()) {
                    DataChannel.State.OPEN -> {
                        cancelIceTimeout()
                        isConnected = true
                        // Stop signaling HTTP poll once P2P DataChannel is open
                        stopSignalingLoop()
                        if (currentState.role == "send") {
                            updateState(
                                currentState.copy(
                                    phase = "connecting",
                                    statusMessage = "Encrypted P2P channel open — waiting for ${currentState.peerName} to accept..."
                                )
                            )
                        } else if (currentState.role == "receive" && receiverAccepted) {
                            sendDataChannelControlIfOpen("ACCEPT")
                            updateState(
                                currentState.copy(
                                    phase = "transferring",
                                    statusMessage = "Connected to ${currentState.peerName} — receiving..."
                                )
                            )
                        }
                    }
                    DataChannel.State.CLOSED, DataChannel.State.CLOSING -> {
                        bufferDrainSignal.open()
                        fileVerifySignal.open()
                        if (!sessionCancelled && currentState.phase == "transferring") {
                            cleanupIncompleteRxFile()
                            emitError("Peer disconnected before transfer finished.")
                            resetInternal(notifyBackendDelete = false)
                        }
                    }
                    else -> {}
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || sessionCancelled) return
                val data = buffer.data
                if (!buffer.binary) {
                    val bytes = ByteArray(data.remaining())
                    data.get(bytes)
                    handleChannelControl(String(bytes, StandardCharsets.UTF_8))
                } else {
                    handleIncomingBinaryChunk(data)
                }
            }
        })
    }

    private fun handleChannelControl(rawJson: String) {
        val obj = try {
            val ctx = e2eeCtx ?: throw SecurityException("Missing E2EE session context")
            ThrowE2eeCrypto.decryptControlJson(ctx, rawJson)
        } catch (_: Exception) {
            return
        }
        when (obj.optString("type")) {
            "ACCEPT" -> {
                if (currentState.role == "send" && !transferStarted) {
                    transferStarted = true
                    startStreamingFilesOverChannel()
                }
            }
            "REJECT" -> {
                if (currentState.role == "send") {
                    emitError("${currentState.peerName} declined the incoming transfer.")
                    resetInternal(notifyBackendDelete = true)
                }
            }
            "CANCEL" -> {
                if (!sessionCancelled && currentState.phase != "completed") {
                    cleanupIncompleteRxFile()
                    emitError("The other device cancelled the transfer.")
                    resetInternal(notifyBackendDelete = false)
                }
            }
            "FILE_START" -> handleRxFileStart(obj)
            "FILE_END" -> handleRxFileEnd(obj)
            "FILE_VERIFIED" -> {
                if (currentState.role == "send") {
                    lastVerifiedFileIndex = obj.optInt("fileIndex", -1)
                    lastVerifyError = null
                    fileVerifySignal.open()
                }
            }
            "FILE_VERIFY_FAILED" -> {
                if (currentState.role == "send") {
                    lastVerifyError = obj.optString("reason", "SHA-256 verification failed on receiver.")
                    fileVerifySignal.open()
                }
            }
            "SESSION_COMPLETE" -> {
                if (currentState.role == "receive") {
                    finishReceiverSession()
                }
            }
        }
    }

    private fun startStreamingFilesOverChannel() {
        val files = currentState.files
        if (files.isEmpty()) return
        acquireLocks()
        sessionStartMs = System.currentTimeMillis()
        lastProgressEmitMs = 0L

        updateState(
            currentState.copy(
                phase = "transferring",
                statusMessage = "Streaming encrypted P2P..."
            )
        )

        sendExecutor.execute {
            val totalSessionBytes = files.sumOf { max(1L, it.size) }
            var completedBytes = 0L
            try {
                for (index in files.indices) {
                    if (sessionCancelled) return@execute
                    val f = files[index]
                    val uri = Uri.parse(f.uri)

                    sendChannelJson(JSONObject().apply {
                        put("type", "FILE_START")
                        put("fileIndex", index)
                        put("fileCount", files.size)
                        put("fileName", f.name)
                        put("fileSize", f.size)
                        put("mimeType", f.mimeType)
                    })

                    val digest = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(CHUNK_SIZE)
                    var fileSentBytes = 0L
                    var seq = 0L

                    val ctx = e2eeCtx ?: throw IllegalStateException("E2EE key agreement incomplete.")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        while (!sessionCancelled) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            digest.update(buf, 0, read)

                            waitForChannelBackpressure()
                            val dc = dataChannel
                            if (dc == null || dc.state() != DataChannel.State.OPEN || sessionCancelled) {
                                throw IllegalStateException("DataChannel closed during transfer.")
                            }

                            val chunkSeq = seq++
                            val encrypted = ThrowE2eeCrypto.encryptChunk(ctx, index, chunkSeq, buf, 0, read)
                            val packet = ByteBuffer.allocateDirect(8 + encrypted.size)
                            packet.putLong(chunkSeq)
                            packet.put(encrypted)
                            packet.flip()

                            if (!dc.send(DataChannel.Buffer(packet, true))) {
                                throw IllegalStateException("Failed to enqueue encrypted WebRTC chunk.")
                            }

                            fileSentBytes += read
                            val now = System.currentTimeMillis()
                            if (now - lastProgressEmitMs >= PROGRESS_EMIT_MS || fileSentBytes >= f.size) {
                                lastProgressEmitMs = now
                                emitProgressEvent("send", index, files.size, f.name, fileSentBytes, f.size, completedBytes + fileSentBytes, totalSessionBytes)
                            }
                        }
                    } ?: throw IllegalStateException("Unable to read ${f.name} for streaming.")

                    if (sessionCancelled) return@execute
                    val expectedSha = digest.digest().joinToString("") { "%02x".format(it) }

                    fileVerifySignal.close()
                    lastVerifiedFileIndex = -1
                    lastVerifyError = null

                    sendChannelJson(JSONObject().apply {
                        put("type", "FILE_END")
                        put("fileIndex", index)
                        put("fileSize", fileSentBytes)
                        put("sha256", expectedSha)
                    })

                    // Wait for receiver SHA-256 verification before advancing
                    updateState(currentState.copy(phase = "verifying", statusMessage = "Verifying ${f.name} integrity..."))
                    if (!fileVerifySignal.block(45_000L)) {
                        throw IllegalStateException("Timed out waiting for receiver integrity verification.")
                    }
                    lastVerifyError?.let { throw IllegalStateException(it) }
                    if (lastVerifiedFileIndex != index) {
                        throw IllegalStateException("Receiver verification out of sync.")
                    }

                    completedBytes += f.size
                }

                sendChannelJson(JSONObject().apply {
                    put("type", "SESSION_COMPLETE")
                    put("totalBytes", totalSessionBytes)
                })

                val durationMs = max(1L, System.currentTimeMillis() - sessionStartMs)
                val firstTitle = if (files.size == 1) files.first().name else "${files.size} files (${files.first().name})"
                GestureSharePrefs.appendTransferHistory(
                    context = context,
                    direction = "sent",
                    title = firstTitle,
                    peerName = currentState.peerName.ifBlank { "Anywhere Peer" },
                    size = totalSessionBytes,
                    viaAir = false,
                    viaAnywhere = true
                )

                markRoomCompletedOnBackend()
                releaseLocks()
                stopHeartbeatLoop()
                updateState(
                    currentState.copy(
                        phase = "completed",
                        durationMs = durationMs,
                        statusMessage = "Sent directly to ${currentState.peerName}"
                    )
                )
            } catch (e: Exception) {
                releaseLocks()
                if (!sessionCancelled) {
                    emitError(e.message ?: "Transfer interrupted.")
                    resetInternal(notifyBackendDelete = true)
                }
            }
        }
    }

    private fun waitForChannelBackpressure() {
        while (!sessionCancelled) {
            val dc = dataChannel ?: return
            if (dc.state() != DataChannel.State.OPEN) return
            if (dc.bufferedAmount() < HIGH_WATERMARK_BYTES) return
            bufferDrainSignal.close()
            bufferDrainSignal.block(35L)
        }
    }

    private fun handleRxFileStart(obj: JSONObject) {
        if (currentState.role != "receive") return
        if (rxCurrentFileIndex == 0 && rxSavedList.isEmpty()) {
            sessionStartMs = System.currentTimeMillis()
            acquireLocks()
        }
        rxCurrentFileIndex = obj.optInt("fileIndex", 0)
        rxExpectedCount = max(1, obj.optInt("fileCount", rxExpectedCount))
        rxCurrentFileName = obj.optString("fileName", "received_${System.currentTimeMillis()}")
            .replace('\\', '/').substringAfterLast('/').take(180)
        rxCurrentFileSize = obj.optLong("fileSize", 0L)
        rxCurrentMimeType = obj.optString("mimeType", "application/octet-stream")
        rxExpectedSeq = 0L
        rxBytesWrittenCurrent = 0L
        rxDigest = MessageDigest.getInstance("SHA-256")
        lastProgressEmitMs = 0L

        updateState(
            currentState.copy(
                phase = "transferring",
                statusMessage = "Receiving $rxCurrentFileName from ${currentState.peerName}..."
            )
        )

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, rxCurrentFileName)
                    put(MediaStore.Downloads.MIME_TYPE, rxCurrentMimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/THROW")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val destUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Cannot create destination file in Downloads/THROW")
                rxDestUri = destUri
                rxDestFile = null
                val rawOut = context.contentResolver.openOutputStream(destUri)
                    ?: throw IllegalStateException("Cannot write destination file")
                rxOutStream = BufferedOutputStream(rawOut, 512 * 1024)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "THROW")
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, rxCurrentFileName)
                rxDestFile = outFile
                rxDestUri = null
                rxOutStream = BufferedOutputStream(FileOutputStream(outFile), 512 * 1024)
            }
        } catch (e: Exception) {
            cleanupIncompleteRxFile()
            sendDataChannelControlIfOpen("CANCEL")
            emitError(e.message ?: "Unable to prepare destination file.")
            resetInternal(notifyBackendDelete = true)
        }
    }

    private fun handleIncomingBinaryChunk(data: ByteBuffer) {
        if (currentState.role != "receive" || data.remaining() < 8) return
        val out = rxOutStream ?: return
        val seq = data.long
        if (seq != rxExpectedSeq) {
            cleanupIncompleteRxFile()
            sendChannelJson(JSONObject().apply {
                put("type", "FILE_VERIFY_FAILED")
                put("reason", "Out-of-order chunk sequence ($seq != $rxExpectedSeq).")
            })
            emitError("Data integrity sequence mismatch detected.")
            resetInternal(notifyBackendDelete = true)
            return
        }
        rxExpectedSeq++
        val len = data.remaining()
        val cipherBytes = ByteArray(len)
        data.get(cipherBytes)
        try {
            val ctx = e2eeCtx ?: throw SecurityException("Missing E2EE session context.")
            val plainBytes = ThrowE2eeCrypto.decryptChunk(ctx, rxCurrentFileIndex, seq, cipherBytes)
            out.write(plainBytes)
            rxDigest?.update(plainBytes)
            rxBytesWrittenCurrent += plainBytes.size
            val now = System.currentTimeMillis()
            if (now - lastProgressEmitMs >= PROGRESS_EMIT_MS || (rxCurrentFileSize > 0 && rxBytesWrittenCurrent >= rxCurrentFileSize)) {
                lastProgressEmitMs = now
                emitProgressEvent(
                    "receive",
                    rxCurrentFileIndex,
                    rxExpectedCount,
                    rxCurrentFileName,
                    rxBytesWrittenCurrent,
                    rxCurrentFileSize,
                    rxCompletedBytes + rxBytesWrittenCurrent,
                    max(rxTotalBytes, rxCompletedBytes + rxBytesWrittenCurrent)
                )
            }
        } catch (e: Exception) {
            cleanupIncompleteRxFile()
            emitError("Failed writing incoming chunk: ${e.message}")
            resetInternal(notifyBackendDelete = true)
        }
    }

    private fun handleRxFileEnd(obj: JSONObject) {
        if (currentState.role != "receive") return
        val idx = obj.optInt("fileIndex", rxCurrentFileIndex)
        val expectedSize = obj.optLong("fileSize", rxCurrentFileSize)
        val expectedSha = obj.optString("sha256", "")

        updateState(currentState.copy(phase = "verifying", statusMessage = "Verifying SHA-256 for $rxCurrentFileName..."))

        try {
            rxOutStream?.flush()
            rxOutStream?.close()
            rxOutStream = null

            val actualSha = rxDigest?.digest()?.joinToString("") { "%02x".format(it) }.orEmpty()
            if (expectedSize > 0L && rxBytesWrittenCurrent != expectedSize) {
                throw IllegalStateException("File size mismatch ($rxBytesWrittenCurrent / $expectedSize bytes).")
            }
            if (expectedSha.isNotBlank() && !actualSha.equals(expectedSha, ignoreCase = true)) {
                throw IllegalStateException("SHA-256 verification failed.")
            }

            val savedUriStr: String
            val displayPath: String
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val destUri = rxDestUri ?: throw IllegalStateException("Missing destination URI")
                context.contentResolver.update(
                    destUri,
                    ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                    null,
                    null
                )
                savedUriStr = destUri.toString()
                displayPath = "Downloads/THROW/$rxCurrentFileName"
            } else {
                val destFile = rxDestFile ?: throw IllegalStateException("Missing destination file")
                MediaScannerConnection.scanFile(context, arrayOf(destFile.absolutePath), arrayOf(rxCurrentMimeType), null)
                savedUriStr = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", destFile).toString()
                displayPath = "Downloads/THROW/${destFile.name}"
            }

            rxSavedList.add(
                AnywhereSavedFile(
                    fileName = rxCurrentFileName,
                    fileSize = rxBytesWrittenCurrent,
                    savedUri = savedUriStr,
                    displayPath = displayPath,
                    mimeType = rxCurrentMimeType,
                    sha256 = actualSha
                )
            )
            rxCompletedBytes += rxBytesWrittenCurrent
            rxDestUri = null
            rxDestFile = null

            sendChannelJson(JSONObject().apply {
                put("type", "FILE_VERIFIED")
                put("fileIndex", idx)
                put("verifiedBytes", rxBytesWrittenCurrent)
                put("sha256", actualSha)
            })
        } catch (e: Exception) {
            cleanupIncompleteRxFile()
            val reason = e.message ?: "File integrity verification failed."
            sendChannelJson(JSONObject().apply {
                put("type", "FILE_VERIFY_FAILED")
                put("reason", reason)
            })
            emitError(reason)
            resetInternal(notifyBackendDelete = true)
        }
    }

    private fun finishReceiverSession() {
        releaseLocks()
        stopHeartbeatLoop()
        val durationMs = max(1L, System.currentTimeMillis() - sessionStartMs)
        val savedCopy = rxSavedList.toList()
        if (savedCopy.isNotEmpty()) {
            val first = savedCopy.first()
            val title = if (savedCopy.size == 1) first.fileName else "${savedCopy.size} files (${first.fileName})"
            GestureSharePrefs.appendTransferHistory(
                context = context,
                direction = "received",
                title = title,
                peerName = currentState.peerName.ifBlank { "Anywhere Peer" },
                size = rxCompletedBytes,
                viaAir = false,
                uri = first.savedUri,
                mimeType = first.mimeType,
                viaAnywhere = true
            )
        }
        markRoomCompletedOnBackend()
        updateState(
            currentState.copy(
                phase = "completed",
                savedFiles = savedCopy,
                durationMs = durationMs,
                statusMessage = "Received & SHA-256 verified"
            )
        )
    }

    private fun cleanupIncompleteRxFile() {
        try { rxOutStream?.close() } catch (_: Exception) {}
        rxOutStream = null
        try { rxDestUri?.let { context.contentResolver.delete(it, null, null) } } catch (_: Exception) {}
        rxDestUri = null
        try { rxDestFile?.delete() } catch (_: Exception) {}
        rxDestFile = null
    }

    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------

    private fun sendChannelJson(json: JSONObject) {
        val dc = dataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val ctx = e2eeCtx ?: return
        val encrypted = ThrowE2eeCrypto.encryptControlJson(ctx, json)
        val buf = ByteBuffer.wrap(encrypted.toByteArray(StandardCharsets.UTF_8))
        dc.send(DataChannel.Buffer(buf, false))
    }

    private fun sendDataChannelControlIfOpen(type: String) {
        try {
            sendChannelJson(JSONObject().apply { put("type", type) })
        } catch (_: Exception) {}
    }

    private fun resolveBaseUrl(overrideUrl: String?): String {
        val raw = (overrideUrl ?: GestureSharePrefs.getAnywhereServerUrl(context)).trim().trimEnd('/')
        return raw
    }

    private fun postJson(url: String, body: JSONObject, token: String?): JSONObject {
        val builder = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(JSON_MEDIA))
        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        httpClient.newCall(builder.build()).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            val parsed = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
            if (!res.isSuccessful) {
                val msg = parsed.optString("message").ifBlank { "HTTP ${res.code}" }
                throw IllegalStateException("${res.code}:$msg")
            }
            return parsed
        }
    }

    private fun getJson(url: String, token: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        httpClient.newCall(req).execute().use { res ->
            val raw = res.body?.string().orEmpty()
            val parsed = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
            if (!res.isSuccessful) {
                val msg = parsed.optString("message").ifBlank { "HTTP ${res.code}" }
                throw IllegalStateException("${res.code}:$msg")
            }
            return parsed
        }
    }

    private fun markRoomCompletedOnBackend() {
        val roomId = currentState.roomId
        val token = peerToken
        val baseUrl = resolveBaseUrl(null)
        if (roomId.isBlank() || token.isBlank() || baseUrl.isBlank()) return
        ioExecutor.execute {
            try {
                postJson("$baseUrl/api/v1/rooms/$roomId/complete", JSONObject(), token)
            } catch (_: Exception) {}
        }
    }

    private fun scheduleIceTimeout(delayMs: Long) {
        cancelIceTimeout()
        val r = Runnable {
            if (!sessionCancelled && !isConnected && currentState.phase != "completed" && currentState.phase != "error") {
                val msg = if (hasTurnConfigured) {
                    "Connection timed out across direct P2P and TURN relay."
                } else {
                    "Could not establish direct P2P connection (strict NAT/firewall). Add a TURN relay in Settings → THROW Anywhere."
                }
                emitError(msg)
                resetInternal(notifyBackendDelete = true)
            }
        }
        iceTimeoutRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cancelIceTimeout() {
        iceTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        iceTimeoutRunnable = null
    }

    private fun resetInternal(notifyBackendDelete: Boolean) {
        cancelIceTimeout()
        stopSignalingLoop()
        stopHeartbeatLoop()
        bufferDrainSignal.open()
        fileVerifySignal.open()

        val roomId = currentState.roomId
        val token = peerToken
        val baseUrl = resolveBaseUrl(null)
        if (notifyBackendDelete && roomId.isNotBlank() && token.isNotBlank() && baseUrl.isNotBlank()) {
            ioExecutor.execute {
                try {
                    val req = Request.Builder()
                        .url("$baseUrl/api/v1/rooms/$roomId")
                        .header("Authorization", "Bearer $token")
                        .delete()
                        .build()
                    httpClient.newCall(req).execute().close()
                } catch (_: Exception) {}
            }
        }

        cleanupIncompleteRxFile()
        releaseLocks()
        ThrowTransferKeepAliveService.stop(context)

        try { dataChannel?.unregisterObserver(); dataChannel?.close(); dataChannel?.dispose() } catch (_: Exception) {}
        dataChannel = null
        try { peerConnection?.close(); peerConnection?.dispose() } catch (_: Exception) {}
        peerConnection = null

        peerToken = ""
        signalCursor = 0L
        remoteSdpSet = false
        offerCreated = false
        isConnected = false
        transferStarted = false
        receiverAccepted = false
        rxSavedList.clear()
        rxCompletedBytes = 0L
        rxTotalBytes = 0L
        rxExpectedCount = 0
        rxCurrentFileIndex = -1
        e2eeKeyPair = null
        e2eeCtx = null
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ThrowApp::AnywhereWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire(60 * 60 * 1000L)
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
                wifiLock = wm?.createWifiLock(mode, "ThrowApp::AnywhereWifiLock")
                wifiLock?.setReferenceCounted(false)
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }

    private fun mapHttpError(prefix: String, e: Exception): String {
        val raw = e.message ?: ""
        val afterColon = raw.substringAfter(":", raw)
        return when {
            raw.contains("Unable to resolve host", ignoreCase = true) ||
                raw.contains("Failed to connect", ignoreCase = true) ->
                "$prefix: Signaling server is unreachable. Check your internet connection and Server URL in Settings."
            afterColon.isNotBlank() && raw.contains(":") -> afterColon
            else -> "$prefix: $raw"
        }
    }

    private fun emitProgressEvent(
        role: String,
        fileIndex: Int,
        fileCount: Int,
        fileName: String,
        fileTransferred: Long,
        fileTotal: Long,
        bytesTransferred: Long,
        totalBytes: Long
    ) {
        val elapsedMs = max(1L, System.currentTimeMillis() - sessionStartMs)
        val speedBps = if (elapsedMs > 200L) (bytesTransferred.toDouble() * 1000.0) / elapsedMs.toDouble() else 0.0
        val progress = if (totalBytes > 0L) (bytesTransferred.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0) else 0.0
        val etaSeconds = if (speedBps > 1024.0 && totalBytes > bytesTransferred) {
            (totalBytes - bytesTransferred).toDouble() / speedBps
        } else {
            0.0
        }
        val pct = (progress * 100.0).toInt().coerceIn(0, 100)
        ThrowTransferKeepAliveService.startOrUpdate(
            context = context,
            mode = "anywhere",
            title = if (role == "send") "THROW Anywhere · Sending ($pct%)" else "THROW Anywhere · Receiving ($pct%)",
            detail = "$fileName · ${pct}%",
            progressPct = pct,
            openRoute = if (role == "send") "anywhere_send" else "anywhere_receive"
        )
        onProgress(
            AnywhereProgress(
                role = role,
                fileIndex = fileIndex,
                fileCount = fileCount,
                fileName = fileName,
                fileBytesTransferred = fileTransferred,
                fileTotalBytes = fileTotal,
                bytesTransferred = bytesTransferred,
                totalBytes = totalBytes,
                progress = progress,
                speedBps = speedBps,
                etaSeconds = etaSeconds
            )
        )
    }

    private fun updateState(next: AnywhereUiState) {
        currentState = next
        when (next.phase) {
            "creating", "waiting_for_peer", "joining", "awaiting_acceptance", "connecting", "verifying" -> {
                val title = when (next.phase) {
                    "waiting_for_peer" -> "THROW Anywhere · Code ${next.code}"
                    "verifying" -> "THROW Anywhere · Verifying"
                    else -> "THROW Anywhere · Active"
                }
                ThrowTransferKeepAliveService.startOrUpdate(
                    context = context,
                    mode = "anywhere",
                    title = title,
                    detail = next.statusMessage.ifBlank { "WebRTC encrypted session running" },
                    progressPct = if (next.phase == "verifying") 100 else -1,
                    force = true,
                    openRoute = if (next.role == "send") "anywhere_send" else "anywhere_receive"
                )
            }
            "completed", "error", "idle" -> {
                ThrowTransferKeepAliveService.stop(context)
            }
        }
        onState(next)
    }

    private fun emitError(msg: String) {
        updateState(
            currentState.copy(
                phase = "error",
                errorMessage = msg,
                statusMessage = msg
            )
        )
    }
}
