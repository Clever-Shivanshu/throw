package com.throwapp.systemgesture

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import com.throwapp.MainActivity
import com.throwapp.R
import com.throwapp.gesture.AirTransitionEvent
import com.throwapp.gesture.FrameGestureResult
import com.throwapp.gesture.GestureType
import com.throwapp.gesture.HandGestureClassifier
import com.throwapp.gesture.TemporalGestureSmoother
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class ThrowGestureShareService : LifecycleService(), GestureShareBus.Listener {

    companion object {
        private const val TAG = "ThrowGestureService"
        private const val CHANNEL_ID = "throw_gesture_channel"
        private const val NOTIFICATION_ID = 7301
        private const val FRAME_WATCHDOG_MS = 7500L

        const val ACTION_START = "com.throwapp.action.GESTURE_START"
        const val ACTION_STOP = "com.throwapp.action.GESTURE_STOP"
        const val ACTION_TRIGGER_SEND = "com.throwapp.action.TRIGGER_SEND"
        const val ACTION_TRIGGER_RECEIVE = "com.throwapp.action.TRIGGER_RECEIVE"
        const val ACTION_SELECT_CANDIDATE = "com.throwapp.action.SELECT_CANDIDATE"
        const val EXTRA_ENDPOINT_ID = "endpoint_id"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var coordinatorRef: GestureNearbyCoordinator? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val classifier = HandGestureClassifier()
    private val smoother = TemporalGestureSmoother()

    private var analysisExecutor: ExecutorService? = null
    private val resolveExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var handLandmarker: HandLandmarker? = null
    private var coordinator: GestureNearbyCoordinator? = null
    private var overlayController: ThrowOverlayController? = null
    private var cameraManager: CameraManager? = null

    private var tightPixelBuffer: ByteArray? = null
    private var rowScratchBuffer: ByteArray? = null
    private var reusableBaseBitmap: Bitmap? = null
    private var frameWatchdogRunnable: Runnable? = null
    private var autoShareWaitRunnable: Runnable? = null

    @Volatile private var firstFrameReceived: Boolean = false
    @Volatile private var gestureCooldownUntilMs: Long = 0L
    @Volatile private var lastUiStateEmitMs: Long = 0L
    @Volatile private var lastAnalysisSubmittedMs: Long = 0L
    @Volatile private var lastHandDetected: Boolean = false
    @Volatile private var isIdentifyingSend: Boolean = false
    @Volatile private var identifyingCancelled: Boolean = false
    @Volatile private var lastNotifKey: String = ""
    @Volatile private var lastNotifTimeMs: Long = 0L

    private val cameraAvailabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            if (!firstFrameReceived && isRunning) {
                Log.w(TAG, "Camera $cameraId unavailable (in use by another app or restricted)")
            }
        }

        override fun onCameraAvailable(cameraId: String) {
            if (isRunning && !firstFrameReceived) {
                mainHandler.postDelayed({
                    if (isRunning && !firstFrameReceived) {
                        bindGestureCamera()
                    }
                }, 400L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        startAsForeground()

        coordinator = GestureNearbyCoordinator(this) {
            // Session finished -> apply cooldown and reset smoother to avoid duplicate trigger
            gestureCooldownUntilMs = SystemClock.uptimeMillis() + 1800L
            smoother.reset()
        }.also { coordinatorRef = it }

        overlayController = ThrowOverlayController(
            context = this,
            onSelectCandidate = { cand ->
                coordinator?.selectReceiverCandidate(cand)
            },
            onCancelOrClose = {
                val phase = GestureShareBus.currentState.sessionPhase
                if (phase == "identifying") {
                    identifyingCancelled = true
                    isIdentifyingSend = false
                    overlayController?.hide()
                    GestureShareBus.update {
                        it.copy(
                            sessionRole = "idle",
                            sessionPhase = "standby",
                            transferStage = "IDLE",
                            statusMessage = "Gesture ready — Open→Close = SEND, Close→Open = RECEIVE"
                        )
                    }
                } else if (phase == "completed" || phase == "error" || phase == "standby") {
                    overlayController?.hide()
                    GestureShareBus.update {
                        it.copy(
                            sessionRole = "idle",
                            sessionPhase = "standby",
                            statusMessage = "Gesture ready — Open→Close = SEND, Close→Open = RECEIVE"
                        )
                    }
                } else {
                    coordinator?.cancelSession()
                    overlayController?.hide()
                }
            }
        )

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        try {
            cameraManager?.registerAvailabilityCallback(cameraAvailabilityCallback, mainHandler)
        } catch (_: Exception) {}

        GestureShareBus.addListener(this)
        GestureSharePrefs.setGestureModeEnabled(this, true)

        GestureShareBus.update {
            it.copy(
                serviceRunning = true,
                gestureModeEnabled = true,
                cameraStatus = "starting",
                cameraDetail = "Initializing on-device hand recognition...",
                sessionRole = "idle",
                sessionPhase = "standby",
                statusMessage = "Gesture Mode active — Open→Close = SEND, Close→Open = RECEIVE",
                activeMedia = CurrentMediaRepository.getActiveMedia(),
                hasScreenCaptureConsent = CurrentMediaRepository.hasScreenCaptureConsent()
            )
        }

        mainHandler.post {
            if (!isRunning) return@post
            RadioStateManager.trySilentEnableFromService(this)
            startCameraAndModel()
        }
        // Defer MediaStore cache warmup slightly so camera + MediaPipe boot with zero CPU contention
        mainHandler.postDelayed({
            if (isRunning) {
                MediaStoreMatcher.prewarmCacheAsync(this)
            }
        }, 700L)
        // Quick camera retry in case Quick Settings shade was closing during launch
        mainHandler.postDelayed({
            if (isRunning && !firstFrameReceived) {
                bindGestureCamera()
            }
        }, 550L)
        mainHandler.postDelayed({
            if (isRunning) {
                ThrowQuickTileService.clearPendingState()
                ThrowQuickTileService.requestTileSync(this)
            }
        }, 350L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllAndShutdown()
                return START_NOT_STICKY
            }
            ACTION_TRIGGER_SEND -> handleSendGesture(fromAutoShare = true)
            ACTION_TRIGGER_RECEIVE -> handleReceiveGesture()
            ACTION_SELECT_CANDIDATE -> {
                val ep = intent.getStringExtra(EXTRA_ENDPOINT_ID)
                val cand = GestureShareBus.currentState.candidates.firstOrNull { it.endpointId == ep }
                if (cand != null) {
                    coordinator?.selectReceiverCandidate(cand)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cleanupResources()
        super.onDestroy()
    }

    override fun onStateUpdated(state: GestureShareUiState) {
        overlayController?.showOrUpdate(state)
        updateNotification(state)
    }

    private fun stopAllAndShutdown() {
        cleanupResources()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun cleanupResources() {
        isRunning = false
        RadioStateManager.restoreRadiosOnStop(this)
        GestureSharePrefs.setGestureModeEnabled(this, false)
        ThrowQuickTileService.clearPendingState()
        ThrowQuickTileService.requestTileSync(this)

        cancelFrameWatchdog()
        autoShareWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        autoShareWaitRunnable = null
        try { cameraManager?.unregisterAvailabilityCallback(cameraAvailabilityCallback) } catch (_: Exception) {}
        GestureShareBus.removeListener(this)

        try { cameraProvider?.unbindAll() } catch (_: Exception) {}
        cameraProvider = null

        val oldLandmarker = handLandmarker
        handLandmarker = null
        try { oldLandmarker?.close() } catch (_: Exception) {}

        ThrowGalleryAccessibilityService.onScreenshotCapturedCallback = null
        isIdentifyingSend = false
        identifyingCancelled = false
        reusableBaseBitmap?.let { if (!it.isRecycled) it.recycle() }
        reusableBaseBitmap = null
        tightPixelBuffer = null
        rowScratchBuffer = null

        analysisExecutor?.shutdownNow()
        analysisExecutor = null
        resolveExecutor.shutdownNow()

        coordinator?.destroy()
        coordinator = null
        coordinatorRef = null

        overlayController?.destroy()
        overlayController = null

        smoother.reset()
        GestureShareBus.update {
            it.copy(
                serviceRunning = false,
                gestureModeEnabled = false,
                cameraStatus = "stopped",
                cameraDetail = "Gesture Mode is OFF",
                currentGesture = "UNKNOWN",
                gestureConfidence = 0f,
                handDetected = false,
                sessionRole = "idle",
                sessionPhase = "standby",
                candidates = emptyList(),
                statusMessage = "Gesture Mode stopped"
            )
        }
    }

    private fun startAsForeground() {
        val notif = buildNotification("THROW Gesture Mode active", "Initializing camera...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasBtOrWifiPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
            val types = if (hasBtOrWifiPerm) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            try {
                startForeground(NOTIFICATION_ID, notif, types)
            } catch (_: SecurityException) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            }
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    private fun startCameraAndModel() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            GestureShareBus.update {
                it.copy(
                    cameraStatus = "restricted",
                    cameraDetail = "Camera permission missing — open THROW to grant Camera permission."
                )
            }
            return
        }

        if (analysisExecutor == null || analysisExecutor?.isShutdown == true) {
            analysisExecutor = Executors.newSingleThreadExecutor()
        }

        // Start CameraX and MediaPipe HandLandmarker in PARALLEL for instant startup from Quick Tile
        bindGestureCamera()
        analysisExecutor?.execute {
            initHandLandmarker()
        }
    }

    private fun initHandLandmarker() {
        if (handLandmarker != null) return
        try {
            val base = BaseOptions.builder()
                .setDelegate(Delegate.CPU)
                .setModelAssetPath("hand_landmarker.task")
                .build()
            val opts = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.55f)
                .setMinHandPresenceConfidence(0.55f)
                .setMinTrackingConfidence(0.55f)
                .setResultListener(this::onLandmarkerResult)
                .setErrorListener { e ->
                    Log.e(TAG, "MediaPipe error: ${e.message}")
                }
                .build()
            handLandmarker = HandLandmarker.createFromOptions(this, opts)
        } catch (e: Exception) {
            Log.e(TAG, "HandLandmarker load failed: ${e.message}", e)
            GestureShareBus.update {
                it.copy(cameraStatus = "error", cameraDetail = "Model load failed: ${e.message}")
            }
        }
    }

    private fun bindGestureCamera() {
        if (!isRunning || firstFrameReceived) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (!isRunning || firstFrameReceived) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val selector = when {
                    provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                    provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                    else -> {
                        GestureShareBus.update {
                            it.copy(cameraStatus = "error", cameraDetail = "No camera found on device.")
                        }
                        return@addListener
                    }
                }

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(320, 240),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                val exec = analysisExecutor ?: return@addListener
                analysis.setAnalyzer(exec) { proxy ->
                    analyzeFrame(proxy)
                }

                provider.bindToLifecycle(this, selector, analysis)
                scheduleFrameWatchdog()
            } catch (e: Exception) {
                Log.e(TAG, "bindGestureCamera failed: ${e.message}", e)
                GestureShareBus.update {
                    it.copy(
                        cameraStatus = "restricted",
                        cameraDetail = "Background camera restricted by Android (${e.javaClass.simpleName}). Keep THROW open or reopen Gesture Mode."
                    )
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun scheduleFrameWatchdog() {
        cancelFrameWatchdog()
        val r = Runnable {
            if (isRunning && !firstFrameReceived) {
                GestureShareBus.update {
                    it.copy(
                        cameraStatus = "restricted",
                        cameraDetail = "Android paused background camera frames. Keep THROW visible or use in-app triggers."
                    )
                }
            }
        }
        frameWatchdogRunnable = r
        mainHandler.postDelayed(r, FRAME_WATCHDOG_MS)
    }

    private fun cancelFrameWatchdog() {
        frameWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        frameWatchdogRunnable = null
    }

    private fun analyzeFrame(imageProxy: ImageProxy) {
        try {
            if (!isRunning) return
            if (!firstFrameReceived) {
                firstFrameReceived = true
                cancelFrameWatchdog()
                GestureShareBus.update {
                    it.copy(
                        cameraStatus = "streaming",
                        cameraDetail = "On-device camera streaming (${imageProxy.width}x${imageProxy.height})"
                    )
                }
            }

            // Skip MediaPipe inference while identifying or actively transferring to save CPU & battery
            if (isIdentifyingSend || coordinator?.isSessionBusy() == true) return
            val now = SystemClock.uptimeMillis()
            if (now - lastAnalysisSubmittedMs < 45L) return

            val lm = handLandmarker ?: return
            val bmp = imageProxyToUprightBitmap(imageProxy) ?: return
            lastAnalysisSubmittedMs = now
            val mpImage = BitmapImageBuilder(bmp).build()
            lm.detectAsync(mpImage, now)
        } catch (e: Exception) {
            Log.e(TAG, "analyzeFrame error: ${e.message}")
        } finally {
            imageProxy.close()
        }
    }

    private fun imageProxyToUprightBitmap(imageProxy: ImageProxy): Bitmap? {
        val plane = imageProxy.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        buffer.rewind()

        val width = imageProxy.width
        val height = imageProxy.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val tightRowBytes = width * 4
        val rot = imageProxy.imageInfo.rotationDegrees

        val base = if (rot == 0) {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        } else {
            reusableBaseBitmap?.takeIf { !it.isRecycled && it.width == width && it.height == height }
                ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    reusableBaseBitmap?.recycle()
                    reusableBaseBitmap = it
                }
        }

        if (pixelStride == 4 && rowStride == tightRowBytes && buffer.remaining() >= tightRowBytes * height) {
            base.copyPixelsFromBuffer(buffer)
        } else {
            val totalNeeded = tightRowBytes * height
            val tight = tightPixelBuffer?.takeIf { it.size == totalNeeded }
                ?: ByteArray(totalNeeded).also { tightPixelBuffer = it }
            val scratch = rowScratchBuffer?.takeIf { it.size == tightRowBytes }
                ?: ByteArray(tightRowBytes).also { rowScratchBuffer = it }
            val limit = buffer.limit()
            for (row in 0 until height) {
                val srcPos = row * rowStride
                val copyLen = minOf(tightRowBytes, limit - srcPos)
                if (copyLen <= 0) break
                buffer.position(srcPos)
                buffer.get(scratch, 0, copyLen)
                System.arraycopy(scratch, 0, tight, row * tightRowBytes, copyLen)
            }
            base.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
        }

        if (rot == 0) return base
        val matrix = Matrix().apply { postRotate(rot.toFloat()) }
        return Bitmap.createBitmap(base, 0, 0, base.width, base.height, matrix, false)
    }

    private fun onLandmarkerResult(result: HandLandmarkerResult, @Suppress("UNUSED_PARAMETER") input: MPImage) {
        if (!isRunning) return
        val now = SystemClock.uptimeMillis()
        val landmarksList = result.landmarks()
        val worldList = result.worldLandmarks()
        val hasHand = landmarksList.isNotEmpty() && landmarksList[0].size >= 21

        val frameResult = if (hasHand) {
            classifier.classify(landmarksList[0], worldList.firstOrNull())
        } else {
            FrameGestureResult(GestureType.UNKNOWN, 0f, "No hand detected")
        }

        val stabilized = smoother.update(hasHand, "", frameResult, now)

        if (now - lastUiStateEmitMs >= 90L || stabilized.newlyConfirmed || stabilized.handDetected != lastHandDetected) {
            lastUiStateEmitMs = now
            lastHandDetected = stabilized.handDetected
            GestureShareBus.update {
                it.copy(
                    currentGesture = stabilized.gesture.name,
                    gestureConfidence = stabilized.confidence,
                    handDetected = stabilized.handDetected,
                    transitionHint = stabilized.poseHint
                )
            }
        }

        if (stabilized.newlyConfirmed && now >= gestureCooldownUntilMs) {
            val busy = isIdentifyingSend || coordinator?.isSessionBusy() == true
            if (!busy) {
                when (stabilized.transitionEvent) {
                    AirTransitionEvent.GRAB_SEND -> mainHandler.post { handleSendGesture() }
                    AirTransitionEvent.DROP_RECEIVE -> mainHandler.post { handleReceiveGesture() }
                    else -> {}
                }
            }
        }
    }

    private fun showIdentifyingOverlay(customStatus: String = "Identifying open photo, video, PDF or link...") {
        if (!isRunning || !isIdentifyingSend || identifyingCancelled) return
        overlayController?.setCaptureSuppression(false)
        GestureShareBus.update {
            it.copy(
                sessionRole = "send",
                sessionPhase = "identifying",
                transferStage = "IDENTIFYING",
                activeMedia = null,
                statusMessage = customStatus
            )
        }
    }

    private fun handleSendGesture(fromAutoShare: Boolean = false) {
        if (!fromAutoShare && (isIdentifyingSend || coordinator?.isSessionBusy() == true)) return
        if (fromAutoShare && coordinator?.isSessionBusy() == true) return
        autoShareWaitRunnable?.let { mainHandler.removeCallbacks(it) }
        autoShareWaitRunnable = null
        isIdentifyingSend = true
        identifyingCancelled = false
        gestureCooldownUntilMs = SystemClock.uptimeMillis() + 1800L

        val a11y = ThrowGalleryAccessibilityService.instance
        val fgPkg = a11y?.resolveActiveExternalPackage(this) ?: ""
        val isMultiGallery = !fromAutoShare && a11y?.isGalleryMultiSelectVisible(this) == true
        val instantPopupNoScreenshot = fromAutoShare ||
            isMultiGallery ||
            a11y == null ||
            fgPkg.isBlank() ||
            fgPkg == packageName ||
            fgPkg == "com.spotify.music" ||
            fgPkg == "com.google.android.youtube" ||
            fgPkg == "com.google.android.apps.docs"

        if (instantPopupNoScreenshot) {
            // Zero screenshot needed -> display pass-through Identifying overlay at 0ms while Share Sheet runs behind
            showIdentifyingOverlay(
                if (isMultiGallery) "Collecting selected items via Share..." else "Identifying open photo, video, PDF or link..."
            )
        } else {
            // Brief ~60ms suppression ONLY for the takeScreenshot snapshot, then pop Identifying immediately
            overlayController?.setCaptureSuppression(true)
            ThrowGalleryAccessibilityService.onScreenshotCapturedCallback = {
                mainHandler.post { showIdentifyingOverlay() }
            }
            mainHandler.postDelayed({
                if (isIdentifyingSend && !identifyingCancelled && GestureShareBus.currentState.sessionPhase == "standby") {
                    showIdentifyingOverlay()
                }
            }, 340L)
        }

        resolveExecutor.execute {
            if (!instantPopupNoScreenshot) {
                try {
                    Thread.sleep(60L)
                } catch (_: InterruptedException) {}
            }

            CurrentMediaRepository.lastAcquisitionError = ""
            val rawList = CurrentMediaRepository.resolveMediaListForSendGesture(this)
            ThrowGalleryAccessibilityService.onScreenshotCapturedCallback = null

            if (ThrowGalleryAccessibilityService.consumedViaNativeShareRedirect) {
                ThrowGalleryAccessibilityService.consumedViaNativeShareRedirect = false
                isIdentifyingSend = false
                // Keep Kotlin Identifying overlay alive (pass-through) while ThrowShareBridgeActivity stages URIs and fires ACTION_TRIGGER_SEND
                mainHandler.post {
                    overlayController?.setCaptureSuppression(false)
                    val timeout = Runnable {
                        if (GestureShareBus.currentState.sessionPhase == "identifying") {
                            GestureShareBus.update {
                                it.copy(
                                    sessionRole = "send",
                                    sessionPhase = "error",
                                    transferStage = "FAILED",
                                    statusMessage = "Share transfer cancelled before files arrived."
                                )
                            }
                        }
                    }
                    autoShareWaitRunnable = timeout
                    mainHandler.postDelayed(timeout, 4200L)
                }
                return@execute
            }

            if (identifyingCancelled) {
                isIdentifyingSend = false
                return@execute
            }

            if (rawList.isNotEmpty()) {
                mainHandler.post { showIdentifyingOverlay() }
            }

            val enrichedList = if (rawList.isNotEmpty()) {
                val primaryEnriched = MediaPreviewHelper.extractMetadataAndPreview(this, rawList.first()).item
                listOf(primaryEnriched) + rawList.drop(1)
            } else {
                rawList
            }

            mainHandler.post {
                isIdentifyingSend = false
                overlayController?.setCaptureSuppression(false)
                if (!isRunning || identifyingCancelled) return@post
                if (enrichedList.isEmpty()) {
                    val a11yEnabled = ThrowGalleryAccessibilityService.isServiceEnabled(this)
                    val specificErr = CurrentMediaRepository.lastAcquisitionError
                    val msg = when {
                        specificErr.isNotBlank() -> specificErr
                        !a11yEnabled -> "Enable THROW Detector in Accessibility, or Share photo/video → THROW."
                        else -> "Could not match open media locally. Open a local photo/video or tap Share → THROW."
                    }
                    GestureShareBus.update {
                        it.copy(
                            sessionRole = "send",
                            sessionPhase = "error",
                            transferStage = "FAILED",
                            statusMessage = msg
                        )
                    }
                    return@post
                }
                val primary = enrichedList.first()
                GestureShareBus.update {
                    it.copy(
                        sessionRole = "send",
                        sessionPhase = "discovering",
                        transferStage = "MEDIA_SELECTED",
                        activeMedia = primary,
                        activeMediaList = enrichedList,
                        statusMessage = "Grabbed ${primary.name} · Searching receivers..."
                    )
                }
                coordinator?.startSenderSession(enrichedList)
            }
        }
    }

    private fun handleReceiveGesture() {
        if (isIdentifyingSend || coordinator?.isSessionBusy() == true) return
        gestureCooldownUntilMs = SystemClock.uptimeMillis() + 1800L
        coordinator?.startReceiverSession()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "THROW Gesture Mode",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active on-device gesture recognition & offline P2P sharing"
            }
            mgr?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, body: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                putExtra("open_gesture_share", true)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ThrowGestureShareService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_throw_tile)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop Gesture Mode", stopIntent)
            .build()
    }

    private fun updateNotification(state: GestureShareUiState) {
        if (!isRunning) return
        val title = when (state.sessionPhase) {
            "standby" -> "THROW Gesture Mode · Active"
            else -> "THROW · ${state.sessionPhase.uppercase().replace('_', ' ')}"
        }
        val body = if (state.cameraStatus == "restricted" || state.cameraStatus == "error") {
            state.cameraDetail
        } else {
            state.statusMessage
        }
        val key = "$title|$body"
        val now = SystemClock.uptimeMillis()
        if (key == lastNotifKey) return
        if (state.sessionPhase == "transferring" && now - lastNotifTimeMs < 900L) return
        lastNotifKey = key
        lastNotifTimeMs = now
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        mgr.notify(NOTIFICATION_ID, buildNotification(title, body))
    }
}
