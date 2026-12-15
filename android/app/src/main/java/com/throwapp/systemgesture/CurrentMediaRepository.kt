package com.throwapp.systemgesture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object CurrentMediaRepository {
    private const val TAG = "ThrowMediaRepo"
    const val AUTO_GESTURE_ORIGIN_CODE = "THROW_GESTURE_AUTO_ORIGIN_8F3A"
    const val EXTRA_AUTO_GESTURE_CODE = "throw_auto_gesture_origin_code"

    private val repoExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var resolvedSessionItems: List<ResolvedMedia> = emptyList()

    @Volatile
    private var activeMediaItems: List<ActiveMediaItem> = emptyList()

    @Volatile
    private var projectionResultCode: Int? = null

    @Volatile
    private var projectionDataIntent: Intent? = null

    @Volatile
    private var pendingAutoSendUntilMs: Long = 0L

    @Volatile
    private var readyAutoShareItemsUntilMs: Long = 0L

    @Volatile
    var lastAcquisitionError: String = ""

    fun markPendingAutoSendFromShare() {
        pendingAutoSendUntilMs = System.currentTimeMillis() + 8_000L
    }

    fun clearPendingAutoSendFromShare() {
        pendingAutoSendUntilMs = 0L
    }

    /**
     * Synchronous check called in MainActivity BEFORE rendering UI so system-triggered
     * shares ("not sent by human manually") stamp the intent with AUTO_GESTURE_ORIGIN_CODE
     * and run strictly in the native Kotlin floating popup without opening the React Native UI.
     */
    @Synchronized
    fun consumePendingAutoSendSync(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.getStringExtra(EXTRA_AUTO_GESTURE_CODE) == AUTO_GESTURE_ORIGIN_CODE) {
            return true
        }
        val until = pendingAutoSendUntilMs
        val armed = until > 0L && System.currentTimeMillis() <= until && ThrowGestureShareService.isRunning
        if (armed) {
            pendingAutoSendUntilMs = 0L
            intent.putExtra(EXTRA_AUTO_GESTURE_CODE, AUTO_GESTURE_ORIGIN_CODE)
            return true
        }
        return false
    }

    fun getActiveMediaList(): List<ActiveMediaItem> = activeMediaItems

    fun getActiveMedia(): ActiveMediaItem? = activeMediaItems.firstOrNull()

    fun releaseSessionMedia(context: Context) {
        val resolved = resolvedSessionItems
        val items = activeMediaItems
        resolvedSessionItems = emptyList()
        activeMediaItems = emptyList()

        for (r in resolved) {
            MediaResolver.release(context, r)
        }
        for (item in items) {
            if (item.source == "SHARE_SHEET" || item.source == "THROW_PICKER") {
                try {
                    context.contentResolver.releasePersistableUriPermission(
                        item.uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}
            }
            if (item.source == "SCREEN_CAPTURE") {
                try {
                    context.contentResolver.delete(item.uri, null, null)
                } catch (_: Exception) {}
            }
        }
        GestureShareBus.update {
            it.copy(
                activeMedia = null,
                activeMediaList = emptyList(),
                fileCount = 0
            )
        }
    }

    fun hasScreenCaptureConsent(): Boolean {
        return projectionResultCode == Activity.RESULT_OK && projectionDataIntent != null
    }

    fun setMediaProjectionConsent(resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK && data != null) {
            projectionResultCode = resultCode
            projectionDataIntent = data.clone() as Intent
            GestureShareBus.update { it.copy(hasScreenCaptureConsent = true) }
        }
    }

    fun clearMediaProjectionConsent() {
        projectionResultCode = null
        projectionDataIntent = null
        GestureShareBus.update { it.copy(hasScreenCaptureConsent = false) }
    }

    /**
     * Handles ACTION_SEND and ACTION_SEND_MULTIPLE (images, videos, PDFs, YouTube Shorts/URLs)
     * asynchronously via MediaResolver so temporary DocumentProvider / Drive grants are copied
     * into app-private storage while valid without blocking the UI thread.
     */
    fun handleIncomingShareIntent(
        context: Context,
        intent: Intent?,
        onPrepared: (() -> Unit)? = null
    ): List<ActiveMediaItem> {
        if (intent == null) {
            onPrepared?.invoke()
            return emptyList()
        }
        val action = intent.action ?: run {
            onPrepared?.invoke()
            return emptyList()
        }
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            onPrepared?.invoke()
            return emptyList()
        }

        val cloneIntent = Intent(intent)
        val isAutoGesture = cloneIntent.getStringExtra(EXTRA_AUTO_GESTURE_CODE) == AUTO_GESTURE_ORIGIN_CODE
        repoExecutor.execute {
            try {
                val resolved = MediaResolver.resolve(context, MediaResolver.ResolveInput.ShareIntent(cloneIntent))
                    .map { MediaResolver.prepareForTransfer(context, it) }
                    .filter { it.transferable }

                if (resolved.isNotEmpty()) {
                    val items = resolved.map { it.toActiveMediaItem() }
                    resolvedSessionItems = resolved
                    activeMediaItems = items
                    val autoTrigger = isAutoGesture && ThrowGestureShareService.isRunning
                    val summary = if (items.size == 1) {
                        "Ready to Grab & Throw: ${items.first().name}"
                    } else {
                        "Ready to Grab & Throw: ${items.size} shared items"
                    }
                    GestureShareBus.update {
                        it.copy(
                            transferStage = "MEDIA_SELECTED",
                            activeMedia = items.first(),
                            activeMediaList = items,
                            fileCount = items.size,
                            pendingOpenGestureShare = !autoTrigger,
                            statusMessage = summary
                        )
                    }
                    if (autoTrigger) {
                        readyAutoShareItemsUntilMs = System.currentTimeMillis() + 8_000L
                        Handler(Looper.getMainLooper()).post {
                            try {
                                ContextCompat.startForegroundService(
                                    context.applicationContext,
                                    Intent(context.applicationContext, ThrowGestureShareService::class.java).apply {
                                        setAction(ThrowGestureShareService.ACTION_TRIGGER_SEND)
                                    }
                                )
                            } catch (_: Exception) {}
                        }
                    }
                }
            } finally {
                onPrepared?.invoke()
            }
        }
        return activeMediaItems
    }

    fun setFromPickerUris(context: Context, uris: List<Uri>): List<ActiveMediaItem> {
        val resolved = MediaResolver.resolve(context, MediaResolver.ResolveInput.PickedUris(uris))
            .map { MediaResolver.prepareForTransfer(context, it) }
            .filter { it.transferable }
        val items = resolved.map { it.toActiveMediaItem() }
        if (items.isNotEmpty()) {
            resolvedSessionItems = resolved
            activeMediaItems = items
            val summary = if (items.size == 1) {
                "Ready to Grab & Throw: ${items.first().name}"
            } else {
                "Ready to Grab & Throw: ${items.size} items selected"
            }
            GestureShareBus.update {
                it.copy(
                    transferStage = "MEDIA_SELECTED",
                    activeMedia = items.first(),
                    activeMediaList = items,
                    fileCount = items.size,
                    statusMessage = summary
                )
            }
        }
        return items
    }

    /**
     * Resolves media for a SEND gesture using the central MediaResolver:
     * 1. Checks foreground app passively (NEVER pauses playback or clicks controls).
     * 2. Uses explicitly shared (ACTION_SEND / ACTION_SEND_MULTIPLE) or picked URIs.
     * 3. Legacy Android <11 optional MediaProjection fallback.
     */
    fun resolveMediaListForSendGesture(context: Context): List<ActiveMediaItem> {
        if (readyAutoShareItemsUntilMs > System.currentTimeMillis() && activeMediaItems.isNotEmpty()) {
            readyAutoShareItemsUntilMs = 0L
            val autoReady = activeMediaItems.filter { it.isActionLink || isUriReadable(context, it.uri) }
            if (autoReady.isNotEmpty()) {
                return autoReady
            }
        }

        val a11y = ThrowGalleryAccessibilityService.instance
        val fgPkg = a11y?.resolveActiveExternalPackage(context)
            ?.takeIf { it.isNotBlank() }
            ?: ThrowGalleryAccessibilityService.lastForegroundPackage
        val inExternalApp = fgPkg.isNotBlank() && fgPkg != context.packageName

        if (a11y != null && inExternalApp) {
            val resolved = MediaResolver.resolve(context, MediaResolver.ResolveInput.AccessibilityForeground)
            if (resolved.isNotEmpty()) {
                val items = resolved.map { it.toActiveMediaItem() }
                resolvedSessionItems = resolved
                activeMediaItems = items
                GestureShareBus.update {
                    it.copy(
                        activeMedia = items.first(),
                        activeMediaList = items,
                        fileCount = items.size
                    )
                }
                return items
            }
        }

        val existing = activeMediaItems.filter { item ->
            item.isActionLink ||
                ((item.source == "SHARE_SHEET" || item.source == "THROW_PICKER") &&
                    isUriReadable(context, item.uri))
        }
        if (existing.isNotEmpty()) {
            return existing
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && hasScreenCaptureConsent()) {
            val captured = captureSingleScreenFrame(context)
            if (captured != null) return listOf(captured)
        }

        return emptyList()
    }

    private fun resolveUriMetadata(
        context: Context,
        uri: Uri,
        fallbackIntentMime: String?,
        source: String
    ): ActiveMediaItem? {
        return try {
            val resolver = context.contentResolver
            val detectedMime = resolver.getType(uri)
                ?: fallbackIntentMime?.takeIf { it != "*/*" && !it.endsWith("/*") }
                ?: intentGuessMime(uri)

            if (!isSupportedMediaMime(detectedMime)) {
                Log.w(TAG, "Unsupported mime $detectedMime for $uri")
                return null
            }

            var name = "media_${System.currentTimeMillis()}"
            var size = -1L
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nIdx >= 0) name = cursor.getString(nIdx) ?: name
                        if (sIdx >= 0 && !cursor.isNull(sIdx)) size = cursor.getLong(sIdx)
                    }
                }

            if (size <= 0L) {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            }
            if (size <= 0L) {
                // Last-resort readable size probe via InputStream length if provider omitted SIZE
                resolver.openInputStream(uri)?.use { stream ->
                    size = stream.available().toLong().coerceAtLeast(1L)
                }
            }
            if (size <= 0L) return null

            ActiveMediaItem(
                uriString = uri.toString(),
                name = sanitizeFileName(name),
                size = size,
                mimeType = detectedMime,
                source = source,
                updatedAtMs = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            Log.e(TAG, "resolveUriMetadata failed for $uri: ${e.message}", e)
            null
        }
    }

    fun captureSingleScreenFrame(context: Context): ActiveMediaItem? {
        val code = projectionResultCode
        val data = projectionDataIntent
        if (code != Activity.RESULT_OK || data == null) return null

        var projection: MediaProjection? = null
        var virtualDisplay: VirtualDisplay? = null
        var imageReader: ImageReader? = null

        return try {
            val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mgr.getMediaProjection(code, data) ?: return null

            val metrics = context.resources.displayMetrics
            val width = metrics.widthPixels.coerceAtMost(1080)
            val height = (width.toFloat() * metrics.heightPixels / metrics.widthPixels.toFloat()).toInt()
                .coerceAtLeast(100)
            val dpi = metrics.densityDpi

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            val latch = CountDownLatch(1)
            var capturedBitmap: Bitmap? = null

            imageReader.setOnImageAvailableListener({ reader ->
                val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (capturedBitmap == null) {
                        val plane = img.planes[0]
                        val buffer = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * width
                        val bmp = Bitmap.createBitmap(
                            width + rowPadding / pixelStride,
                            height,
                            Bitmap.Config.ARGB_8888
                        )
                        bmp.copyPixelsFromBuffer(buffer)
                        capturedBitmap = Bitmap.createBitmap(bmp, 0, 0, width, height)
                        bmp.recycle()
                        latch.countDown()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Screen image decode error: ${e.message}")
                } finally {
                    img.close()
                }
            }, Handler(Looper.getMainLooper()))

            virtualDisplay = projection.createVirtualDisplay(
                "ThrowScreenSnap",
                width,
                height,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.surface,
                null,
                null
            )

            latch.await(1500L, TimeUnit.MILLISECONDS)
            val bmp = capturedBitmap ?: return null

            val outDir = File(context.filesDir, "gesture_captures").apply { mkdirs() }
            val outFile = File(outDir, "throw_screen_${System.currentTimeMillis()}.png")
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
                fos.flush()
            }
            bmp.recycle()

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val item = ActiveMediaItem(
                uriString = uri.toString(),
                name = outFile.name,
                size = outFile.length(),
                mimeType = "image/png",
                source = "SCREEN_CAPTURE",
                updatedAtMs = System.currentTimeMillis()
            )
            activeMediaItems = listOf(item)
            GestureShareBus.update {
                it.copy(
                    activeMedia = item,
                    activeMediaList = activeMediaItems,
                    fileCount = 1
                )
            }
            item
        } catch (e: Exception) {
            Log.e(TAG, "captureSingleScreenFrame failed: ${e.message}", e)
            clearMediaProjectionConsent()
            null
        } finally {
            try { virtualDisplay?.release() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
            try { projection?.stop() } catch (_: Exception) {}
        }
    }

    fun loadThumbnailBitmap(context: Context, item: ActiveMediaItem): Bitmap? {
        if (item.uriString.isBlank()) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(item.uri, Size(160, 160), null)
            } else if (item.isImage) {
                context.contentResolver.openInputStream(item.uri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isUriReadable(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true }
                ?: context.contentResolver.openInputStream(uri)?.use { true }
                ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun isSupportedMediaMime(mime: String): Boolean {
        return mime.startsWith("image/", ignoreCase = true) ||
            mime.startsWith("video/", ignoreCase = true) ||
            mime.equals("application/pdf", ignoreCase = true)
    }

    private fun intentGuessMime(uri: Uri): String {
        val lower = uri.toString().lowercase()
        return when {
            lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".mov") || lower.endsWith(".webm") -> "video/mp4"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".heic") || lower.endsWith(".heif") -> "image/heic"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            else -> "application/octet-stream"
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace("..", "_")
            .replace(Regex("[\\x00-\\x1F\\x7F<>:\"|?*]"), "_")
            .trim()
        return if (base.isBlank()) "media_${System.currentTimeMillis()}" else base.take(180)
    }
}
