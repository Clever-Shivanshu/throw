package com.throwapp.systemgesture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Base64
import android.util.Log
import android.util.Size
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class EnrichedPreview(
    val item: ActiveMediaItem,
    val previewBase64: String
)

object MediaPreviewHelper {
    private const val TAG = "ThrowPreviewHelper"
    private const val PREVIEW_MAX_DIM = 360
    private const val MAX_PREVIEW_BYTES = 26_000

    fun extractMetadataAndPreview(context: Context, item: ActiveMediaItem): EnrichedPreview {
        if (item.isActionLink) {
            return EnrichedPreview(item, "")
        }

        var bitmap: Bitmap? = null
        var durationMs = item.durationMs
        var pageCount = item.pageCount

        try {
            when {
                item.isPdf -> {
                    val pdfResult = renderPdfFirstPage(context, item.uri, PREVIEW_MAX_DIM)
                    if (pdfResult != null) {
                        bitmap = pdfResult.first
                        pageCount = pdfResult.second
                    }
                }
                item.isVideo -> {
                    val vidResult = extractVideoThumbAndDuration(context, item.uri, PREVIEW_MAX_DIM)
                    bitmap = vidResult.first
                    if (vidResult.second > 0L) durationMs = vidResult.second
                }
                item.isImage -> {
                    bitmap = loadOrientedImageThumbnail(context, item.uri, PREVIEW_MAX_DIM)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Preview extraction failed for ${item.name}: ${e.message}")
        }

        if (bitmap == null) {
            return EnrichedPreview(
                item = item.copy(durationMs = durationMs, pageCount = pageCount),
                previewBase64 = ""
            )
        }

        val safeBmp = bitmap
        val aspect = if (safeBmp.height > 0) {
            (safeBmp.width.toFloat() / safeBmp.height.toFloat()).coerceIn(0.45f, 2.2f)
        } else {
            1f
        }

        val jpegBytes = compressToBudget(safeBmp)
        val previewFile = savePreviewBytes(context, jpegBytes, "tx_${System.currentTimeMillis()}.jpg")
        if (!safeBmp.isRecycled) safeBmp.recycle()

        val b64 = if (jpegBytes.isNotEmpty() && jpegBytes.size <= MAX_PREVIEW_BYTES) {
            Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        } else {
            ""
        }

        val enriched = item.copy(
            durationMs = durationMs,
            pageCount = pageCount,
            aspectRatio = aspect,
            previewPath = previewFile ?: item.previewPath
        )
        return EnrichedPreview(enriched, b64)
    }

    fun decodeIncomingPreview(
        context: Context,
        previewBase64: String
    ): String {
        if (previewBase64.isBlank()) return ""
        return try {
            val bytes = Base64.decode(previewBase64, Base64.DEFAULT)
            savePreviewBytes(context, bytes, "rx_${System.currentTimeMillis()}.jpg") ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    fun loadBitmapForItem(context: Context, item: ActiveMediaItem?): Bitmap? {
        if (item == null) return null
        if (item.previewPath.isNotBlank()) {
            val f = File(item.previewPath)
            if (f.exists() && f.length() > 0L) {
                BitmapFactory.decodeFile(f.absolutePath)?.let { return it }
            }
        }
        if (item.uriString.isBlank() || item.isActionLink) return null
        return try {
            when {
                item.isPdf -> renderPdfFirstPage(context, item.uri, PREVIEW_MAX_DIM)?.first
                item.isVideo -> extractVideoThumbAndDuration(context, item.uri, PREVIEW_MAX_DIM).first
                item.isImage -> loadOrientedImageThumbnail(context, item.uri, PREVIEW_MAX_DIM)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun formatDurationShort(ms: Long): String {
        if (ms <= 0L) return ""
        val totalSec = (ms / 1000L).coerceAtLeast(1L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%d:%02d", mins, secs)
        }
    }

    private fun loadOrientedImageThumbnail(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        val resolver = context.contentResolver
        // Decode bounds first so orientation + aspect ratio are preserved without stretching
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try { resolver.loadThumbnail(uri, Size(maxDim, maxDim), null) } catch (_: Exception) { null }
            } else null
        }

        var sample = 1
        while ((rawW / sample) > maxDim * 2 || (rawH / sample) > maxDim * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            ?: return null

        val rotDegrees = readExifRotationDegrees(context, uri)
        val oriented = if (rotDegrees != 0) {
            val m = Matrix().apply { postRotate(rotDegrees.toFloat()) }
            val r = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (r !== decoded) decoded.recycle()
            r
        } else {
            decoded
        }
        return scaleKeepingAspect(oriented, maxDim)
    }

    fun readExifRotationDegrees(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val exif = ExifInterface(input)
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun extractVideoThumbAndDuration(context: Context, uri: Uri, maxDim: Int): Pair<Bitmap?, Long> {
        var bmp: Bitmap? = null
        var durMs = 0L
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = retriever.getFrameAtTime(
                if (durMs > 1500L) 1_000_000L else 0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            ) ?: retriever.frameAtTime
            if (frame != null) {
                bmp = scaleKeepingAspect(frame, maxDim)
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
        if (bmp == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                bmp = context.contentResolver.loadThumbnail(uri, Size(maxDim, maxDim), null)
            } catch (_: Exception) {}
        }
        return bmp to durMs
    }

    private fun renderPdfFirstPage(context: Context, uri: Uri, maxDim: Int): Pair<Bitmap, Int>? {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val count = renderer.pageCount
                    if (count <= 0) return@use null
                    renderer.openPage(0).use { page ->
                        val pageW = max(1, page.width)
                        val pageH = max(1, page.height)
                        val scale = maxDim.toFloat() / max(pageW, pageH).toFloat()
                        val outW = (pageW * scale).roundToInt().coerceAtLeast(80)
                        val outH = (pageH * scale).roundToInt().coerceAtLeast(80)
                        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        Canvas(out).drawColor(Color.WHITE)
                        page.render(out, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        out to count
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "PDF first-page render failed: ${e.message}")
            null
        }
    }

    private fun scaleKeepingAspect(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        val curMax = max(w, h)
        if (curMax <= maxDim) return src
        val ratio = maxDim.toFloat() / curMax.toFloat()
        val dstW = (w * ratio).roundToInt().coerceAtLeast(1)
        val dstH = (h * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, dstW, dstH, true)
        if (scaled !== src) src.recycle()
        return scaled
    }

    private fun compressToBudget(bmp: Bitmap): ByteArray {
        var quality = 78
        while (quality >= 42) {
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            val bytes = baos.toByteArray()
            if (bytes.size <= MAX_PREVIEW_BYTES || quality <= 45) return bytes
            quality -= 12
        }
        return ByteArray(0)
    }

    private fun savePreviewBytes(context: Context, bytes: ByteArray, fileName: String): String? {
        if (bytes.isEmpty()) return null
        return try {
            val dir = File(context.cacheDir, "throw_previews").apply { mkdirs() }
            // Keep cache tidy (max 20 recent thumbnails)
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(20)?.forEach { it.delete() }
            val out = File(dir, fileName)
            FileOutputStream(out).use { it.write(bytes) }
            out.absolutePath
        } catch (_: Exception) {
            null
        }
    }
}
