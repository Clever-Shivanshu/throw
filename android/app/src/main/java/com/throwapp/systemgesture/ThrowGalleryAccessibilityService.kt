package com.throwapp.systemgesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ThrowGalleryAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "ThrowA11yService"
        private const val MEDIA_LOG_TAG = "[THROW][MEDIA]"
        private const val HINT_CACHE_TTL_MS = 15_000L
        private const val SPOTIFY_PKG = "com.spotify.music"
        private const val YOUTUBE_PKG = "com.google.android.youtube"

        private val GALLERY_PACKAGES = setOf(
            "com.sec.android.gallery3d",
            "com.samsung.android.video",
            "com.samsung.android.videolist",
            "com.sec.android.app.videoplayer",
            "com.sec.android.app.myfiles",
            "com.google.android.apps.photos",
            "com.google.android.apps.photosgo",
            "com.google.android.apps.nbu.files",
            "com.coloros.gallery3d",
            "com.oneplus.gallery",
            "com.oplus.gallery",
            "com.heytap.gallery",
            "com.realme.gallery",
            "com.coloros.video",
            "com.oplus.video",
            "com.miui.gallery",
            "com.miui.videoplayer",
            "com.android.gallery3d",
            "com.android.gallery",
            "com.vivo.gallery",
            "com.motorola.MotGallery2",
            "com.nothing.gallery"
        )

        private fun isGalleryOrMediaApp(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            if (GALLERY_PACKAGES.contains(pkg)) return true
            val low = pkg.lowercase(Locale.US)
            return low.contains(".gallery") ||
                low.contains(".photos") ||
                low.contains(".videoplayer") ||
                low.contains("gallery3d")
        }

        @Volatile
        var instance: ThrowGalleryAccessibilityService? = null
            private set

        @Volatile
        var lastForegroundPackage: String = ""
            private set

        @Volatile
        var consumedViaNativeShareRedirect: Boolean = false

        @Volatile
        var onScreenshotCapturedCallback: (() -> Unit)? = null

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            return try {
                val enabled = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val target = ComponentName(context, ThrowGalleryAccessibilityService::class.java)
                    .flattenToString()
                enabled.split(':').any { it.equals(target, ignoreCase = true) }
            } catch (_: Exception) {
                false
            }
        }
    }

    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var cachedPkg: String = ""
    @Volatile private var cachedAtMs: Long = 0L
    @Volatile private var cachedHints: AccessibilityScreenHints? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "ThrowGalleryAccessibilityService connected")
        GestureShareBus.update { it }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            if (pkg != cachedPkg) {
                cachedPkg = pkg
                cachedHints = null
                cachedAtMs = 0L
            }
            lastForegroundPackage = pkg
        }

        val type = event?.eventType ?: return
        if (pkg != null && pkg != packageName &&
            (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                type == AccessibilityEvent.TYPE_VIEW_SCROLLED)
        ) {
            if (pkg == SPOTIFY_PKG) return
            val fresh = collectScreenHints()
            val hasUsefulHints = fresh.visibleFileNames.isNotEmpty() ||
                fresh.visibleDurationsMs.isNotEmpty() ||
                fresh.visibleTimestampMs != null ||
                fresh.visibleDayRangeMs != null
            if (hasUsefulHints) {
                cachedPkg = pkg
                cachedAtMs = System.currentTimeMillis()
                cachedHints = fresh
            } else if (type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                cachedHints = null
                cachedAtMs = 0L
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        captureExecutor.shutdownNow()
    }

    fun resolveActiveExternalPackage(context: Context): String {
        val (pkg, _) = findTopExternalAppWindowRoot(context)
        return pkg
    }

    private fun findTopExternalAppWindowRoot(context: Context): Pair<String, AccessibilityNodeInfo?> {
        val ownPkg = context.packageName
        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                val appWindows = winList
                    .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                    .sortedByDescending { it.layer }
                for (w in appWindows) {
                    val r = w.root ?: continue
                    val pkg = r.packageName?.toString() ?: continue
                    if (pkg != ownPkg && pkg != "com.android.systemui") {
                        return pkg to r
                    }
                }
            }
        } catch (_: Exception) {}

        val fallbackRoot = try { rootInActiveWindow } catch (_: Exception) { null }
        val fallbackPkg = fallbackRoot?.packageName?.toString()
            ?.takeIf { it != ownPkg && it != "com.android.systemui" }
            ?: lastForegroundPackage
        return fallbackPkg to fallbackRoot
    }

    fun captureCurrentTarget(context: Context): ActiveMediaItem? {
        val (activePkg, root) = findTopExternalAppWindowRoot(context)
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels

        Log.i(MEDIA_LOG_TAG, "Source detected=$activePkg")

        // 1. Spotify Track Grab (passive read, never touches playback)
        if (activePkg == SPOTIFY_PKG && root != null) {
            extractSpotifyTrack(root, screenW, screenH)?.let { song ->
                Log.i(MEDIA_LOG_TAG, "MIME resolved=${song.mimeType} source=${song.source}")
                return song
            }
        }

        // 2. YouTube / YouTube Shorts Grab: try "Copy link" (preferred on long videos) or THROW share sheet target cleanly
        if (activePkg == YOUTUBE_PKG && root != null) {
            extractYouTubeVideo(root, screenW, screenH)?.let { video ->
                if (video.youtubeVideoId.isBlank()) {
                    val copiedFromShare = tryTriggerYouTubeNativeShare(context, root, screenW, screenH, video)
                    if (copiedFromShare != null) {
                        Log.i(MEDIA_LOG_TAG, "URI acquired via YouTube Share Copy link -> ${copiedFromShare.uriString}")
                        return copiedFromShare
                    }
                    if (consumedViaNativeShareRedirect) {
                        Log.i(MEDIA_LOG_TAG, "URI acquired via authorized YouTube Share -> THROW")
                        return null
                    }
                }
                Log.i(MEDIA_LOG_TAG, "MIME resolved=${video.mimeType} source=${video.source}")
                return video
            }
        }

        // 3. Drive Viewer / PDF Viewer Grab -> resolve genuine local .pdf without interrupting viewer
        if (root != null) {
            PdfDocumentMatcher.tryMatchOpenPdf(context, activePkg, root, screenH)?.let { pdf ->
                Log.i(MEDIA_LOG_TAG, "URI acquired=${pdf.uriString} MIME resolved=${pdf.mimeType}")
                return pdf
            }
        }

        val isGallery = isGalleryOrMediaApp(activePkg)

        // 4. Multi-selected Gallery items (e.g. 10 selected photos) -> native Share -> THROW (Kotlin overlay, no app switch)
        if (isGallery && root != null && tryTriggerGalleryMultiShare(root, screenW, screenH)) {
            consumedViaNativeShareRedirect = true
            Log.i(MEDIA_LOG_TAG, "Multi-file Gallery selection triggered Share -> THROW")
            return null
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Log.w(TAG, "AccessibilityService.takeScreenshot requires Android 11+ (API 30+)")
            return null
        }

        // Never send play/pause/tap/seek commands to Google Photos, Samsung Gallery, or any media player.
        // Passively collect visible accessibility hints and take a single non-interrupting frame if needed.
        val liveHints = collectScreenHintsFromRoot(root, activePkg)
        val mergedHints = buildMergedHints(liveHints)

        val bmp = takeCleanScreenshot()
        // Immediately notify service so the "Identifying..." popup appears as soon as screen frame is captured
        try {
            onScreenshotCapturedCallback?.invoke()
        } catch (_: Exception) {}
        if (bmp == null) return null
        return try {
            if (isGallery) {
                // Match original MediaStore image/video passively while playback continues uninterrupted
                MediaStoreMatcher.matchStrict(context, bmp, mergedHints)?.also { matched ->
                    Log.i(MEDIA_LOG_TAG, "URI acquired=${matched.uriString} MIME resolved=${matched.mimeType}")
                } ?: run {
                    if (mergedHints.isVideoLikely || activePkg.contains("video", ignoreCase = true)) {
                        // Option A: do not misrepresent a PNG screenshot as an original video file
                        CurrentMediaRepository.lastAcquisitionError =
                            "Video could not be matched locally (cloud-only or protected). Tap Share → THROW for the original video."
                        Log.w(MEDIA_LOG_TAG, "Error: gallery video unmatched locally without interrupting playback")
                        null
                    } else {
                        MediaStoreMatcher.saveScreenshotFallback(context, bmp, cropGalleryBars = true)?.also {
                            Log.i(MEDIA_LOG_TAG, "Preview fallback captured source=SCREEN_CAPTURE mime=image/png")
                        }
                    }
                }
            } else {
                MediaStoreMatcher.saveScreenshotFallback(context, bmp, cropGalleryBars = false)?.also {
                    Log.i(MEDIA_LOG_TAG, "Screen capture acquired source=SCREEN_CAPTURE mime=image/png")
                }
            }
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun buildMergedHints(liveHints: AccessibilityScreenHints): AccessibilityScreenHints {
        val now = System.currentTimeMillis()
        return if (
            cachedHints != null &&
            cachedPkg == liveHints.packageName &&
            now - cachedAtMs <= HINT_CACHE_TTL_MS
        ) {
            val c = cachedHints!!
            AccessibilityScreenHints(
                packageName = liveHints.packageName,
                visibleFileNames = (liveHints.visibleFileNames + c.visibleFileNames).distinct(),
                visibleDurationsMs = (liveHints.visibleDurationsMs + c.visibleDurationsMs).distinct(),
                visibleTimestampMs = liveHints.visibleTimestampMs ?: c.visibleTimestampMs,
                visibleDayRangeMs = liveHints.visibleDayRangeMs ?: c.visibleDayRangeMs,
                isVideoLikely = liveHints.isVideoLikely || c.isVideoLikely || c.visibleDurationsMs.isNotEmpty()
            )
        } else {
            liveHints
        }
    }

    private fun takeCleanScreenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var capturedBitmap: Bitmap? = null
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                captureExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val hwBuffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            capturedBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap?.recycle()
                            hwBuffer.close()
                        } catch (e: Exception) {
                            Log.e(TAG, "Screenshot wrap error: ${e.message}")
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "takeScreenshot failed with errorCode=$errorCode")
                        latch.countDown()
                    }
                }
            )
            latch.await(2200L, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.e(TAG, "takeScreenshot exception: ${e.message}", e)
            return null
        }
        return capturedBitmap
    }

    /**
     * Extracts active YouTube video or YouTube Shorts metadata / authorized URL cleanly
     * without touching player controls or bypassing video streams.
     */
    private fun extractYouTubeVideo(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): ActiveMediaItem? {
        data class YtNode(
            val text: String,
            val desc: String,
            val viewId: String,
            val bounds: Rect
        )
        val collected = mutableListOf<YtNode>()
        val urlRegex = Regex(
            """https?://(?:www\.|m\.)?(?:youtube\.com/(?:shorts/|watch\?[^\s]*)|youtu\.be/)([A-Za-z0-9_\-]{6,20})[^\s]*""",
            RegexOption.IGNORE_CASE
        )

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 24) return
            val txt = node.text?.toString()?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            if (txt.isNotEmpty() || desc.isNotEmpty()) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 &&
                    rect.centerX() in 0..screenWidth &&
                    rect.centerY() in 0..screenHeight
                ) {
                    collected.add(YtNode(txt, desc, node.viewIdResourceName ?: "", rect))
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        try {
            walk(root, 0)
        } catch (_: Exception) {}

        if (collected.isEmpty()) return null

        // 0. Check direct shareable URL (watch or shorts) if present in accessibility tree
        var directUrlMatch: String? = null
        var directVideoId = ""
        for (n in collected) {
            val m = urlRegex.find(n.text) ?: urlRegex.find(n.desc)
            if (m != null) {
                directUrlMatch = m.value
                directVideoId = m.groupValues.getOrNull(1) ?: ""
                break
            }
        }

        val noise = setOf(
            "home", "shorts", "subscriptions", "you", "library", "subscribe", "subscribed",
            "share", "remix", "download", "save", "clip", "thanks", "comments", "live chat",
            "add a comment...", "sponsored", "visit advertiser", "skip", "skip ad", "next",
            "previous", "pause video", "play video", "enter fullscreen", "exit fullscreen",
            "captions", "settings", "more", "...more", "like", "dislike", "autoplay",
            "search", "create", "notifications", "cast", "disconnect"
        )
        val tsRegex = Regex("""^-?(\d{1,2}:)?\d{1,2}:\d{2}(\s*/\s*(\d{1,2}:)?\d{1,2}:\d{2})?$""")
        val metricsRegex = Regex(""".*(\bviews\b|\bago\b|\bsubscribers\b|\blikes\b).*""", RegexOption.IGNORE_CASE)

        fun isValidTitle(s: String): Boolean {
            if (s.length < 3 || s.length > 140) return false
            val low = s.lowercase(Locale.US)
            if (noise.contains(low)) return false
            if (tsRegex.matches(s)) return false
            if (metricsRegex.matches(s)) return false
            if (low.startsWith("play video") || low.startsWith("double tap") || low.startsWith("like this") || low.startsWith("dislike this")) return false
            return true
        }

        // 1. Explicit Watch Page view IDs
        val idTitle = collected.firstOrNull {
            val id = it.viewId.lowercase(Locale.US)
            (id.endsWith(":id/title") || id.contains("video_title") || id.contains("watch_title")) &&
                isValidTitle(it.text)
        }
        val idChannel = collected.firstOrNull {
            val id = it.viewId.lowercase(Locale.US)
            (id.contains("channel_name") || id.contains("owner_name")) &&
                it.text.isNotBlank() && !noise.contains(it.text.lowercase(Locale.US))
        }
        if (idTitle != null) {
            return buildYouTubeItem(idTitle.text, idChannel?.text ?: "", directUrlMatch, directVideoId)
        }

        // 2. YouTube Shorts detection:
        //    Works even when Creator disabled Remix (detects reel/shorts IDs OR right-rail Like+Comments+Share stack + @handle)
        val hasRightRailShortsActions = collected.any { n ->
            n.bounds.left > screenWidth * 0.62f &&
                n.bounds.top > screenHeight * 0.36f &&
                (n.desc.equals("Share", true) || n.text.equals("Share", true) ||
                    n.desc.contains("Comments", true) || n.desc.contains("like this video", true))
        }
        val isShortsScreen = collected.any {
            val id = it.viewId.lowercase(Locale.US)
            id.contains("reel_") || id.contains("shorts_")
        } || (
            hasRightRailShortsActions &&
                collected.any { n ->
                    n.bounds.top > screenHeight * 0.45f &&
                        (n.text.startsWith("@") || n.desc.contains("@") ||
                            n.desc.contains("Subscribe", true) || n.text.equals("Subscribe", true))
                }
            )

        if (isShortsScreen) {
            val handleRegex = Regex("""@[A-Za-z0-9._\-]{2,}""")
            val channelNode = collected.firstOrNull { n ->
                n.bounds.top in (screenHeight * 0.45f).toInt()..(screenHeight * 0.92f).toInt() &&
                    (n.text.startsWith("@") || handleRegex.containsMatchIn(n.desc))
            }
            val channelName = when {
                channelNode == null -> ""
                channelNode.text.startsWith("@") -> channelNode.text
                else -> handleRegex.find(channelNode.desc)?.value ?: ""
            }
            val captionNode = collected.firstOrNull { n ->
                n.bounds.top in (screenHeight * 0.50f).toInt()..(screenHeight * 0.93f).toInt() &&
                    !n.text.startsWith("@") &&
                    (isValidTitle(n.text) || (n.text.isEmpty() && isValidTitle(n.desc) && !n.desc.contains("Subscribe", true)))
            }
            val title = captionNode?.text?.ifBlank { captionNode.desc } ?: channelName.ifBlank { "YouTube Short" }
            val channel = if (title != channelName) channelName else ""
            return buildYouTubeItem(title, channel, directUrlMatch, directVideoId, isShort = true)
        }

        // 3. Watch Page layout: check action strip ("Subscribe", "Share", "views") in 28%..68% vertical band
        val watchActionAnchor = collected.firstOrNull { n ->
            val lowT = n.text.lowercase(Locale.US)
            val lowD = n.desc.lowercase(Locale.US)
            n.bounds.top in (screenHeight * 0.30f).toInt()..(screenHeight * 0.68f).toInt() &&
                (lowT == "subscribe" || lowT == "subscribed" || lowT == "share" || lowD == "share" ||
                    lowT.contains(" views") || lowT.contains("watching"))
        }
        if (watchActionAnchor != null) {
            val titleZone = collected
                .filter {
                    it.bounds.top in (screenHeight * 0.24f).toInt()..(watchActionAnchor.bounds.bottom + 10) &&
                        isValidTitle(it.text)
                }
                .sortedBy { it.bounds.top }
            if (titleZone.isNotEmpty()) {
                val title = titleZone.first().text
                val channel = titleZone.drop(1).firstOrNull {
                    !it.text.startsWith("#") && it.text.length <= 50
                }?.text ?: ""
                return buildYouTubeItem(title, channel, directUrlMatch, directVideoId)
            }
        }

        if (directUrlMatch != null) {
            return buildYouTubeItem("YouTube Video", "", directUrlMatch, directVideoId)
        }

        return null
    }

    private fun buildYouTubeItem(
        rawTitle: String,
        rawChannel: String,
        directUrl: String?,
        videoId: String,
        isShort: Boolean = false
    ): ActiveMediaItem {
        val title = rawTitle.trim()
        val channel = rawChannel.trim()
        val query = if (channel.isNotBlank() && !title.contains(channel, ignoreCase = true)) {
            "$title $channel"
        } else {
            title
        }
        val uriStr = directUrl?.takeIf { it.isNotBlank() }
            ?: if (videoId.isNotBlank()) {
                if (isShort) "https://www.youtube.com/shorts/$videoId" else "https://youtu.be/$videoId"
            } else {
                "https://www.youtube.com/results?search_query=${Uri.encode(query)}"
            }
        val thumbUrl = if (videoId.isNotBlank()) {
            "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        } else {
            ""
        }
        return ActiveMediaItem(
            uriString = uriStr,
            name = if (channel.isNotBlank()) "$title — $channel" else title,
            size = 1L,
            mimeType = "application/x-throw-youtube",
            source = "YOUTUBE_VIDEO",
            updatedAtMs = System.currentTimeMillis(),
            songTitle = title,
            artistName = channel,
            searchQuery = query,
            thumbnailUrl = thumbUrl,
            youtubeVideoId = videoId
        )
    }

    /**
     * YouTube / Shorts share sheet handler:
     * 1. Taps YouTube's Share button.
     * 2. Prefers "Copy link" (works directly on long videos too!) -> reads copied YouTube URL -> returns populated ActiveMediaItem without leaving YouTube.
     * 3. Falls back to tapping "THROW" if visible on the share sheet.
     */
    private fun tryTriggerYouTubeNativeShare(
        context: Context,
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        baseItem: ActiveMediaItem
    ): ActiveMediaItem? {
        val shareBtn = findYouTubeShareNode(root, screenW, screenH) ?: return null
        CurrentMediaRepository.markPendingAutoSendFromShare()
        if (!performClickOrTapForShare(shareBtn)) {
            CurrentMediaRepository.clearPendingAutoSendFromShare()
            return null
        }

        var copyLinkNode: AccessibilityNodeInfo? = null
        var throwNode: AccessibilityNodeInfo? = null
        var elapsed = 0L
        while (elapsed < 1400L && copyLinkNode == null && throwNode == null) {
            try { Thread.sleep(140L) } catch (_: InterruptedException) { break }
            elapsed += 140L
            copyLinkNode = findShareTargetByLabelsAcrossWindows(
                labels = listOf("copy link", "copy url"),
                screenW = screenW,
                screenH = screenH
            )
            if (copyLinkNode == null) {
                throwNode = findShareTargetByLabelsAcrossWindows(
                    labels = listOf("throw"),
                    screenW = screenW,
                    screenH = screenH
                )
            }
        }

        if (copyLinkNode != null && performClickOrTapForShare(copyLinkNode)) {
            CurrentMediaRepository.clearPendingAutoSendFromShare()
            try { Thread.sleep(240L) } catch (_: InterruptedException) {}

            // Dismiss share sheet if OEM kept it open after Copy link
            if (findShareTargetByLabelsAcrossWindows(listOf("copy link", "copy url"), screenW, screenH) != null) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                try { Thread.sleep(140L) } catch (_: InterruptedException) {}
            }

            val clipUrl = readYouTubeUrlFromClipboard(context)
            if (clipUrl != null) {
                val idRegex = Regex("""(?:youtu\.be/|youtube\.com/(?:watch\?v=|shorts/|live/))([A-Za-z0-9_-]{11})""", RegexOption.IGNORE_CASE)
                val vid = idRegex.find(clipUrl)?.groupValues?.getOrNull(1) ?: ""
                val thumb = if (vid.isNotBlank()) "https://i.ytimg.com/vi/$vid/hqdefault.jpg" else baseItem.thumbnailUrl
                return baseItem.copy(
                    uriString = clipUrl,
                    youtubeVideoId = vid,
                    thumbnailUrl = thumb,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
            return null
        }

        if (throwNode != null && performClickOrTapForShare(throwNode)) {
            consumedViaNativeShareRedirect = true
            return null
        }

        CurrentMediaRepository.clearPendingAutoSendFromShare()
        performGlobalAction(GLOBAL_ACTION_BACK)
        try { Thread.sleep(160L) } catch (_: InterruptedException) {}
        return null
    }

    private fun readYouTubeUrlFromClipboard(context: Context): String? {
        val latch = CountDownLatch(1)
        var found: String? = null
        mainHandler.post {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                if (!text.isNullOrBlank() && (text.contains("youtube.com", true) || text.contains("youtu.be", true))) {
                    val m = Regex("""https?://\S+""", RegexOption.IGNORE_CASE).find(text)
                    found = m?.value ?: text
                }
            } catch (_: Exception) {}
            latch.countDown()
        }
        try { latch.await(450L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        return found
    }

    fun isGalleryMultiSelectVisible(context: Context): Boolean {
        val (activePkg, root) = findTopExternalAppWindowRoot(context)
        if (!isGalleryOrMediaApp(activePkg) || root == null) return false
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels
        return findGalleryMultiSelectShareButton(root, screenW, screenH) != null
    }

    /**
     * Detects Gallery multi-selection state across Samsung OneUI Gallery, Google Photos,
     * OnePlus/Oppo/ColorOS Photos, Xiaomi Gallery, and Android Files, returning the visible
     * Share button node when multiple items are selected.
     */
    private fun findGalleryMultiSelectShareButton(
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int
    ): AccessibilityNodeInfo? {
        var multiSelectSignal = false
        var checkedGridItems = 0
        var hasTopBarNumberCount = false
        var hasSelectAllIndicator = false
        var shareBtn: AccessibilityNodeInfo? = null
        val multiRegex = Regex("""\b([1-9]\d*)\s*(selected|items?|photos?|videos?|files?)\b""", RegexOption.IGNORE_CASE)
        val altMultiRegex = Regex("""selected\s*[:\-]?\s*([1-9]\d*)\b""", RegexOption.IGNORE_CASE)
        val pureCountRegex = Regex("""^\d{1,4}$""")
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 22) return
            val t = node.text?.toString()?.trim() ?: ""
            val d = node.contentDescription?.toString()?.trim() ?: ""
            val id = (node.viewIdResourceName ?: "").lowercase(Locale.US)

            if (node.isCheckable && node.isChecked && node.isVisibleToUser) {
                checkedGridItems++
            }
            if (t.equals("All", ignoreCase = true) ||
                t.equals("Deselect all", ignoreCase = true) ||
                t.equals("Select all", ignoreCase = true) ||
                d.contains("Deselect", ignoreCase = true) ||
                d.contains("Select all", ignoreCase = true) ||
                id.contains("selection_count") ||
                id.contains("selected_count") ||
                id.contains("select_all") ||
                id.contains("action_mode")
            ) {
                hasSelectAllIndicator = true
            }

            if (pureCountRegex.matches(t)) {
                val n = t.toIntOrNull() ?: 0
                if (n >= 2) {
                    node.getBoundsInScreen(rect)
                    if (rect.top < (screenH * 0.22f)) {
                        hasTopBarNumberCount = true
                    }
                }
            }

            if (!multiSelectSignal) {
                if (multiRegex.containsMatchIn(t) || multiRegex.containsMatchIn(d) ||
                    altMultiRegex.containsMatchIn(t) || altMultiRegex.containsMatchIn(d)
                ) {
                    multiSelectSignal = true
                }
            }

            if (shareBtn == null && node.isVisibleToUser) {
                val isShareLabel = t.equals("share", ignoreCase = true) ||
                    d.equals("share", ignoreCase = true) ||
                    d.startsWith("share ", ignoreCase = true) ||
                    id.endsWith("share") ||
                    id.endsWith("menu_share") ||
                    id.contains("action_share")
                if (isShareLabel) {
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0 &&
                        rect.centerX() in 1 until screenW && rect.centerY() in 1 until screenH
                    ) {
                        shareBtn = node
                    }
                }
            }

            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        try { walk(root, 0) } catch (_: Exception) {}

        val isMultiActive = multiSelectSignal ||
            checkedGridItems >= 2 ||
            (hasSelectAllIndicator && (hasTopBarNumberCount || checkedGridItems >= 1))
        return if (isMultiActive) shareBtn else null
    }

    /**
     * Multi-select Gallery Grab (e.g. 10 selected photos/videos in Gallery):
     * Detects multi-selection toolbar + Share icon, marks AUTO_GESTURE_ORIGIN_CODE,
     * taps Share -> THROW so Android delivers ACTION_SEND_MULTIPLE directly to Kotlin overlay.
     */
    private fun tryTriggerGalleryMultiShare(
        root: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val targetShare = findGalleryMultiSelectShareButton(root, screenW, screenH) ?: return false

        CurrentMediaRepository.markPendingAutoSendFromShare()
        if (!performClickOrTapForShare(targetShare)) {
            CurrentMediaRepository.clearPendingAutoSendFromShare()
            return false
        }

        var throwTarget: AccessibilityNodeInfo? = null
        var tappedMore = false
        var scrolledPage = false
        var elapsed = 0L
        while (elapsed < 2200L && throwTarget == null) {
            try { Thread.sleep(150L) } catch (_: InterruptedException) { break }
            elapsed += 150L
            throwTarget = findShareTargetByLabelsAcrossWindows(
                labels = listOf("throw"),
                screenW = screenW,
                screenH = screenH
            )
            if (throwTarget == null && !tappedMore && elapsed >= 500L) {
                val moreNode = findShareTargetByLabelsAcrossWindows(
                    labels = listOf("more", "all apps"),
                    screenW = screenW,
                    screenH = screenH
                )
                if (moreNode != null && performClickOrTapForShare(moreNode)) {
                    tappedMore = true
                    try { Thread.sleep(220L) } catch (_: InterruptedException) {}
                }
            }
            if (throwTarget == null && !scrolledPage && elapsed >= 900L) {
                scrolledPage = true
                scrollShareSheetForward(screenW, screenH)
            }
        }

        if (throwTarget != null && performClickOrTapForShare(throwTarget)) {
            return true
        }

        CurrentMediaRepository.clearPendingAutoSendFromShare()
        performGlobalAction(GLOBAL_ACTION_BACK)
        try { Thread.sleep(160L) } catch (_: InterruptedException) {}
        return false
    }

    private fun scrollShareSheetForward(screenW: Int, screenH: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val y = screenH * 0.78f
        val path = Path().apply {
            moveTo(screenW * 0.82f, y)
            lineTo(screenW * 0.18f, y)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 180L))
            .build()
        mainHandler.post {
            try { dispatchGesture(gesture, null, null) } catch (_: Exception) {}
        }
    }

    private fun findYouTubeShareNode(root: AccessibilityNodeInfo, screenW: Int, screenH: Int): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        val rect = Rect()
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 22 || found != null) return
            val t = node.text?.toString()?.trim()?.lowercase(Locale.US) ?: ""
            val d = node.contentDescription?.toString()?.trim()?.lowercase(Locale.US) ?: ""
            val id = (node.viewIdResourceName ?: "").lowercase(Locale.US)
            val match = t == "share" || d == "share" || d == "share video" ||
                id.endsWith("share_button") || id.contains("reel_share")
            if (match && node.isVisibleToUser) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 &&
                    rect.centerX() in 1 until screenW && rect.centerY() in 1 until screenH
                ) {
                    found = node
                    return
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        try { walk(root, 0) } catch (_: Exception) {}
        return found
    }

    private fun findShareTargetByLabelsAcrossWindows(
        labels: List<String>,
        screenW: Int,
        screenH: Int
    ): AccessibilityNodeInfo? {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows?.forEach { w -> w.root?.let { roots.add(it) } }
        } catch (_: Exception) {}
        try {
            rootInActiveWindow?.let { roots.add(it) }
        } catch (_: Exception) {}

        val rect = Rect()
        for (r in roots) {
            var hit: AccessibilityNodeInfo? = null
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 22 || hit != null) return
                val t = node.text?.toString()?.trim()?.lowercase(Locale.US) ?: ""
                val d = node.contentDescription?.toString()?.trim()?.lowercase(Locale.US) ?: ""
                val matches = labels.any { lbl ->
                    t == lbl || d == lbl || t.contains(lbl) || d.contains(lbl)
                }
                if (matches && node.isVisibleToUser) {
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0 &&
                        rect.centerX() in 1 until screenW && rect.centerY() in 1 until screenH
                    ) {
                        hit = node
                        return
                    }
                }
                for (i in 0 until node.childCount) {
                    walk(node.getChild(i), depth + 1)
                }
            }
            try { walk(r, 0) } catch (_: Exception) {}
            if (hit != null) return hit
        }
        return null
    }

    private fun performClickOrTapForShare(node: AccessibilityNodeInfo): Boolean {
        try {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            var cur = node.parent
            var hops = 0
            while (cur != null && hops < 3) {
                if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                cur = cur.parent
                hops++
            }
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
                    .build()
                val latch = CountDownLatch(1)
                var ok = false
                mainHandler.post {
                    try {
                        val started = dispatchGesture(
                            gesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(gestureDescription: GestureDescription?) {
                                    ok = true
                                    latch.countDown()
                                }
                                override fun onCancelled(gestureDescription: GestureDescription?) {
                                    latch.countDown()
                                }
                            },
                            mainHandler
                        )
                        if (!started) latch.countDown()
                    } catch (_: Exception) {
                        latch.countDown()
                    }
                }
                try { latch.await(550L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
                return ok
            }
        } catch (_: Exception) {}
        return false
    }

    /**
     * Extracts currently playing/paused/displayed song + artist from Spotify
     * (Now Playing, Playlist/Search/Home Mini-Player, or Single/Album page).
     */
    private fun extractSpotifyTrack(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): ActiveMediaItem? {
        data class NodeText(
            val text: String,
            val desc: String,
            val viewId: String,
            val clickable: Boolean,
            val bounds: Rect
        )
        val collected = mutableListOf<NodeText>()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 22) return
            val txt = node.text?.toString()?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            if (txt.isNotEmpty() || desc.isNotEmpty()) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    collected.add(NodeText(txt, desc, node.viewIdResourceName ?: "", node.isClickable, rect))
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        try {
            walk(root, 0)
        } catch (_: Exception) {}

        if (collected.isEmpty()) return null

        // 1. Explicit Spotify view IDs first
        val idTitle = collected.firstOrNull {
            val id = it.viewId.lowercase(Locale.US)
            (id.contains("track_info_view_title") ||
                id.contains("now_playing_bar_title") ||
                id.contains("track_title") ||
                id.contains("mini_player_title")) && it.text.isNotBlank()
        }
        val idSubtitle = collected.firstOrNull {
            val id = it.viewId.lowercase(Locale.US)
            (id.contains("track_info_view_subtitle") ||
                id.contains("now_playing_bar_subtitle") ||
                id.contains("track_subtitle") ||
                id.contains("artist")) && it.text.isNotBlank()
        }
        if (idTitle != null) {
            return buildSpotifyItem(idTitle.text, idSubtitle?.text ?: "")
        }

        val noise = setOf(
            "advertisement", "listen now", "lyrics preview", "playing from playlist",
            "playing from album", "playing from artist", "home", "search",
            "your library", "premium", "create", "go to terms", "our terms of use",
            "pause", "play", "previous", "next", "shuffle", "repeat", "queue",
            "connect to a device", "devices", "save", "saved", "add to playlist",
            "added to liked songs", "more options", "share", "spotify", "lyrics"
        )
        val tsRegex = Regex("""^-?(\d{1,2}:)?\d{1,2}:\d{2}$""")

        fun isValidLabel(s: String): Boolean {
            if (s.isBlank() || s.length > 90) return false
            val low = s.lowercase(Locale.US)
            if (noise.contains(low)) return false
            if (tsRegex.matches(s)) return false
            if (low.startsWith("playing from") || low.startsWith("we're sharing our terms")) return false
            return true
        }

        // Separate clean visible labels (preferring node.text, falling back to non-button contentDescription)
        val textLabels = collected
            .filter { it.text.isNotBlank() && isValidLabel(it.text) }
            .sortedBy { it.bounds.top }

        // 2. Now Playing seekbar anchor (handles 1:21, -1:32, 0:00 whether playing or paused)
        val seekbarNode = collected.firstOrNull {
            (tsRegex.matches(it.text) || tsRegex.matches(it.desc)) &&
                it.bounds.top > screenHeight * 0.50f
        }
        if (seekbarNode != null) {
            val aboveSeek = textLabels.filter {
                it.bounds.bottom <= seekbarNode.bounds.top + 8 &&
                    it.bounds.top >= seekbarNode.bounds.top - (screenHeight * 0.25f) &&
                    it.bounds.top > screenHeight * 0.42f
            }
            if (aboveSeek.isNotEmpty()) {
                return buildSpotifyItem(aboveSeek[0].text, aboveSeek.getOrNull(1)?.text ?: "")
            }
        }

        // 3. Play / Pause button anchor (works identically whether playing OR paused!)
        val playbackBtns = collected.filter { node ->
            val lowDesc = node.desc.lowercase(Locale.US)
            val lowId = node.viewId.lowercase(Locale.US)
            node.clickable &&
                node.bounds.top > screenHeight * 0.55f &&
                (lowDesc == "play" || lowDesc == "pause" ||
                    lowDesc.startsWith("play ") || lowDesc.startsWith("pause ") ||
                    lowId.contains("play_pause") || lowId.endsWith("play") || lowId.endsWith("pause"))
        }

        // 3a. Mini-player bar: Play/Pause button on the right side of the row (e.g. Playlist / Home / Search)
        val miniBtn = playbackBtns.lastOrNull { it.bounds.left > screenWidth * 0.68f }
        if (miniBtn != null) {
            val barPad = (screenHeight * 0.035f).toInt()
            val rowLabels = textLabels.filter {
                it.bounds.centerY() in (miniBtn.bounds.top - barPad)..(miniBtn.bounds.bottom + barPad) &&
                    it.bounds.right <= miniBtn.bounds.left + 40
            }.sortedBy { it.bounds.top }
            if (rowLabels.isNotEmpty()) {
                return buildSpotifyItem(rowLabels[0].text, rowLabels.getOrNull(1)?.text ?: "")
            }
            // Some Spotify Compose mini-players put title+artist only in the row container's contentDescription
            val barContainer = collected.firstOrNull { c ->
                c.clickable &&
                    c.desc.isNotBlank() &&
                    c.desc.length > 3 &&
                    !noise.contains(c.desc.lowercase(Locale.US)) &&
                    c.bounds.centerY() in (miniBtn.bounds.top - barPad)..(miniBtn.bounds.bottom + barPad) &&
                    c.bounds.width() > screenWidth * 0.45f
            }
            if (barContainer != null) {
                val clean = barContainer.desc
                    .removePrefix("Now playing:")
                    .removePrefix("Now playing")
                    .trim()
                val parts = clean.split(" by ", " • ", " - ", limit = 2)
                return buildSpotifyItem(parts[0], parts.getOrNull(1) ?: "")
            }
        }

        // 3b. Center Play/Pause button on Now Playing screen (even if timestamps weren't parsed)
        val centerBtn = playbackBtns.firstOrNull {
            it.bounds.centerX() in (screenWidth * 0.30f).toInt()..(screenWidth * 0.70f).toInt()
        }
        if (centerBtn != null) {
            val aboveBtn = textLabels.filter {
                it.bounds.bottom <= centerBtn.bounds.top - (screenHeight * 0.03f).toInt() &&
                    it.bounds.top >= centerBtn.bounds.top - (screenHeight * 0.30f).toInt() &&
                    it.bounds.top > screenHeight * 0.40f
            }
            if (aboveBtn.isNotEmpty()) {
                return buildSpotifyItem(aboveBtn[0].text, aboveBtn.getOrNull(1)?.text ?: "")
            }
        }

        // 4. Fallback spatial mini-player band (70%..94% height, covers gesture-nav phones too)
        val miniBar = textLabels.filter {
            it.bounds.top >= screenHeight * 0.70f && it.bounds.bottom <= screenHeight * 0.94f
        }
        if (miniBar.isNotEmpty()) {
            return buildSpotifyItem(miniBar[0].text, miniBar.getOrNull(1)?.text ?: "")
        }

        // 5. Fallback for Track / Single / Album details screen (not yet played)
        val pagePlayBtn = collected.firstOrNull { node ->
            val lowDesc = node.desc.lowercase(Locale.US)
            val lowId = node.viewId.lowercase(Locale.US)
            node.clickable &&
                node.bounds.top in (screenHeight * 0.25f).toInt()..(screenHeight * 0.65f).toInt() &&
                (lowDesc == "play" || lowDesc.startsWith("play ") || lowId.contains("button_play_and_pause"))
        }
        if (pagePlayBtn != null) {
            val headerLabels = textLabels.filter {
                it.bounds.top in (screenHeight * 0.14f).toInt()..pagePlayBtn.bounds.bottom &&
                    !it.text.equals("Single", ignoreCase = true) &&
                    !it.text.equals("Album", ignoreCase = true) &&
                    !it.text.equals("Song", ignoreCase = true) &&
                    !it.text.equals("Playlist", ignoreCase = true)
            }
            if (headerLabels.isNotEmpty()) {
                val title = headerLabels[0].text
                val artist = headerLabels.getOrNull(1)?.text
                    ?.takeIf { !it.contains("•") && !it.contains("saves") && !it.contains("listeners") }
                    ?: ""
                return buildSpotifyItem(title, artist)
            }
        }

        return null
    }

    private fun buildSpotifyItem(rawTitle: String, rawArtist: String): ActiveMediaItem {
        val title = rawTitle.trim()
        val artist = rawArtist.trim()
        val query = if (artist.isNotBlank()) "$title $artist" else title
        return ActiveMediaItem(
            uriString = "spotify:search:${Uri.encode(query)}",
            name = if (artist.isNotBlank()) "$title — $artist" else title,
            size = 1L,
            mimeType = "application/x-throw-spotify",
            source = "SPOTIFY_SONG",
            updatedAtMs = System.currentTimeMillis(),
            songTitle = title,
            artistName = artist,
            searchQuery = query
        )
    }

    private fun collectScreenHints(): AccessibilityScreenHints {
        val (pkg, root) = findTopExternalAppWindowRoot(this)
        return collectScreenHintsFromRoot(root, pkg)
    }

    private fun collectScreenHintsFromRoot(
        root: AccessibilityNodeInfo?,
        pkg: String
    ): AccessibilityScreenHints {
        if (root == null) return AccessibilityScreenHints(packageName = pkg)

        val fileNames = mutableListOf<String>()
        val durations = mutableListOf<Long>()
        val negativeDurations = mutableListOf<Long>()
        val allTexts = mutableListOf<String>()
        val allViewIds = mutableListOf<String>()

        val fileRegex = Regex("""[A-Za-z0-9_\-\.]+\.(jpg|jpeg|png|webp|heic|mp4|mkv|mov|avi)""", RegexOption.IGNORE_CASE)
        val durationRegex = Regex("""(-)?\b(\d{1,2}:)?\d{1,2}:\d{2}\b""")

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 18) return
            node.viewIdResourceName?.let { if (it.isNotBlank()) allViewIds.add(it) }
            val texts = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            for (txt in texts) {
                val trimmed = txt.trim()
                if (trimmed.isEmpty()) continue
                allTexts.add(trimmed)
                fileRegex.findAll(trimmed).forEach { m -> fileNames.add(m.value) }
                durationRegex.findAll(trimmed).forEach { m ->
                    val rawTime = m.value.removePrefix("-")
                    parseDurationMs(rawTime)?.let { ms ->
                        if (ms in 1000L..3_600_000L) {
                            if (m.value.startsWith("-")) {
                                negativeDurations.add(ms)
                            } else {
                                durations.add(ms)
                            }
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }

        try {
            walk(root, 0)
        } catch (_: Exception) {}

        // If player displays elapsed + remaining (-m:ss), combine them for exact total video duration
        if (durations.isNotEmpty() && negativeDurations.isNotEmpty()) {
            val combinedTotal = durations.first() + negativeDurations.first()
            if (combinedTotal in 1000L..3_600_000L) {
                durations.add(combinedTotal)
            }
        }

        val (tsHint, dayRange) = parseDateAndTime(allTexts)
        val videoWordRegex = Regex("""\b(video|pause|play\s+video|mute|unmute|autoplay)\b""", RegexOption.IGNORE_CASE)
        val isVideoLikely = durations.isNotEmpty() ||
            negativeDurations.isNotEmpty() ||
            allViewIds.any { id ->
                val low = id.lowercase(Locale.US)
                low.contains("video_player") ||
                    low.contains("player_view") ||
                    low.contains("video_duration") ||
                    low.contains("scrubber") ||
                    low.contains("play_video") ||
                    low.contains("play_pause")
            } ||
            allTexts.any { txt ->
                val low = txt.trim().lowercase(Locale.US)
                low == "play" ||
                    low.contains("swipe to respond") ||
                    videoWordRegex.containsMatchIn(low)
            }

        return AccessibilityScreenHints(
            packageName = pkg,
            visibleFileNames = fileNames.distinct(),
            visibleDurationsMs = durations.distinct(),
            visibleTimestampMs = tsHint,
            visibleDayRangeMs = dayRange,
            isVideoLikely = isVideoLikely
        )
    }

    private fun parseDurationMs(raw: String): Long? {
        val parts = raw.split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60L + parts[1]) * 1000L
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
            else -> null
        }
    }

    private fun parseDateAndTime(texts: List<String>): Pair<Long?, Pair<Long, Long>?> {
        val combinedFormats = listOf(
            "MMM d, yyyy h:mm:ss a",
            "MMM d, yyyy h:mm a",
            "MMM d, yyyy, h:mm a",
            "d MMM yyyy, HH:mm",
            "d MMM yyyy HH:mm",
            "d MMM yyyy, h:mm a",
            "d MMMM yyyy, HH:mm",
            "MMM d, h:mm a",
            "d MMM, HH:mm",
            "d MMM, h:mm a"
        )
        val currentYear = Calendar.getInstance().get(Calendar.YEAR)

        for (raw in texts) {
            val cleaned = raw.replace(">", "").replace("•", " ").trim()
            if (cleaned.length < 8) continue
            for (pattern in combinedFormats) {
                try {
                    val sdf = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
                    val parsed = sdf.parse(cleaned) ?: continue
                    val cal = Calendar.getInstance().apply { time = parsed }
                    if (!pattern.contains("yyyy")) cal.set(Calendar.YEAR, currentYear)
                    if (cal.timeInMillis > System.currentTimeMillis() + 86_400_000L) {
                        cal.add(Calendar.YEAR, -1)
                    }
                    if (cal.get(Calendar.YEAR) in 2015..currentYear + 1) {
                        return cal.timeInMillis to dayBounds(cal)
                    }
                } catch (_: Exception) {}
            }
        }

        var parsedDateCal: Calendar? = null
        val dateFormats = listOf("d MMM yyyy", "MMM d, yyyy", "d MMMM yyyy", "d MMM", "MMM d", "d MMMM", "MMMM d")
        for (raw in texts) {
            val cleaned = raw.replace(">", "").replace("•", " ").trim()
            if (cleaned.equals("Today", ignoreCase = true)) {
                parsedDateCal = Calendar.getInstance()
                break
            }
            if (cleaned.equals("Yesterday", ignoreCase = true)) {
                parsedDateCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
                break
            }
            if (cleaned.length in 4..24) {
                for (df in dateFormats) {
                    try {
                        val sdf = SimpleDateFormat(df, Locale.US).apply { isLenient = false }
                        val d = sdf.parse(cleaned) ?: continue
                        val cal = Calendar.getInstance().apply { time = d }
                        if (!df.contains("yyyy")) cal.set(Calendar.YEAR, currentYear)
                        if (cal.timeInMillis > System.currentTimeMillis() + 86_400_000L) {
                            cal.add(Calendar.YEAR, -1)
                        }
                        parsedDateCal = cal
                        break
                    } catch (_: Exception) {}
                }
                if (parsedDateCal != null) break
            }
        }

        var timeHour: Int? = null
        var timeMin: Int? = null
        val timeFormats = listOf("h:mm a", "h:mm:ss a", "HH:mm")
        for (raw in texts) {
            val cleaned = raw.trim()
            if (cleaned.length !in 4..12) continue
            for (tf in timeFormats) {
                try {
                    val sdf = SimpleDateFormat(tf, Locale.US).apply { isLenient = false }
                    val t = sdf.parse(cleaned) ?: continue
                    val tCal = Calendar.getInstance().apply { time = t }
                    timeHour = tCal.get(Calendar.HOUR_OF_DAY)
                    timeMin = tCal.get(Calendar.MINUTE)
                    break
                } catch (_: Exception) {}
            }
            if (timeHour != null) break
        }

        if (parsedDateCal != null) {
            val dayRange = dayBounds(parsedDateCal)
            if (timeHour != null && timeMin != null) {
                val combined = (parsedDateCal.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, timeHour)
                    set(Calendar.MINUTE, timeMin)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                return combined.timeInMillis to dayRange
            }
            return null to dayRange
        }

        return null to null
    }

    private fun dayBounds(cal: Calendar): Pair<Long, Long> {
        val start = (cal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val end = (cal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis
        return start to end
    }
}
