package com.throwapp.systemgesture

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class AccessibilityScreenHints(
    val packageName: String = "",
    val visibleFileNames: List<String> = emptyList(),
    val visibleDurationsMs: List<Long> = emptyList(),
    val visibleTimestampMs: Long? = null,
    val visibleDayRangeMs: Pair<Long, Long>? = null,
    val isVideoLikely: Boolean = false
)

object MediaStoreMatcher {
    private const val TAG = "ThrowMediaMatcher"
    private const val MAX_IMAGES_TO_SCAN = 320
    private const val MAX_VIDEOS_TO_SCAN = 120
    private const val MAX_VIDEO_MULTI_KEYFRAME_SCAN = 28

    // 128-bit gradient fingerprint (64-bit horizontal dHash + 64-bit vertical vHash)
    private const val MAX_HAMMING_128 = 40
    private const val MAX_SPATIAL_RGB_MAE = 40f

    private data class SigSample(
        val dHash: Long,
        val vHash: Long,
        val grid: FloatArray
    )

    private data class CachedMediaSig(
        val item: ActiveMediaItem,
        val durationMs: Long,
        val dateTakenMs: Long,
        val samples: List<SigSample>
    )

    private val sigCache = ConcurrentHashMap<String, CachedMediaSig>()
    private val prewarmExecutor = Executors.newSingleThreadExecutor()

    fun hasMediaReadPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasFullMediaPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun prewarmCacheAsync(context: Context) {
        if (!hasMediaReadPermission(context)) return
        prewarmExecutor.execute {
            try {
                loadRecentEntries(context, isVideo = false, limit = 80, multiKeyframe = false)
                loadRecentEntries(context, isVideo = true, limit = 30, multiKeyframe = true)
            } catch (_: Exception) {}
        }
    }

    fun matchStrict(
        context: Context,
        screenshot: Bitmap,
        hints: AccessibilityScreenHints
    ): ActiveMediaItem? {
        if (!hasMediaReadPermission(context)) {
            Log.w(TAG, "Media permission not granted; cannot query MediaStore.")
            return null
        }

        // 1. Exact filename match
        if (hints.visibleFileNames.isNotEmpty()) {
            findByVisibleFileName(context, hints.visibleFileNames)?.let { exact ->
                Log.d(TAG, "Matched by filename: ${exact.name} (${exact.size} B)")
                return exact
            }
        }

        // 2. Exact timestamp match (Google Photos header e.g. "14 Nov" + "2:16 pm")
        if (hints.visibleTimestampMs != null) {
            findByTimestamp(context, hints.visibleTimestampMs, hints.isVideoLikely)?.let { tsMatch ->
                Log.d(TAG, "Matched by DATE_TAKEN: ${tsMatch.name}")
                return tsMatch
            }
        }

        // 3. Video duration match (Samsung Gallery "0:14 / 0:29" cached even after player bar fades)
        if (hints.isVideoLikely || hints.visibleDurationsMs.isNotEmpty()) {
            findVideoByDurationAndVisuals(context, screenshot, hints)?.let { vidMatch ->
                Log.d(TAG, "Matched video: ${vidMatch.name} (${vidMatch.size} B)")
                return vidMatch
            }
        }

        // 4. Multi-crop visual signature match
        val screenCrops = extractMultiCrops(screenshot)
        val screenSigs = screenCrops.map { crop ->
            Triple(computeDHash64(crop), computeVHash64(crop), computeSpatialRgb4x4(crop))
        }
        screenCrops.forEach { if (it !== screenshot) it.recycle() }

        if (hints.visibleDayRangeMs != null) {
            val dayEntries = loadEntriesForDateRange(context, hints.visibleDayRangeMs)
            findBestVisualAmong(screenSigs, dayEntries, relaxed = true)?.let { dayMatch ->
                Log.d(TAG, "Matched within visible day range: ${dayMatch.name}")
                return dayMatch
            }
        }

        // Tier 1 Fast Pass: scan prewarmed recent items (80 images + 30 videos -> ~100ms)
        val fastImages = loadRecentEntries(context, isVideo = false, limit = 80, multiKeyframe = false)
        val fastVideos = loadRecentEntries(context, isVideo = true, limit = 30, multiKeyframe = true)
        if (hints.isVideoLikely) {
            findBestVisualAmong(screenSigs, fastVideos, relaxed = true)?.let { vidBest ->
                Log.d(TAG, "Fast-matched video visually: ${vidBest.name} (${vidBest.size} B)")
                return vidBest
            }
        } else {
            findBestVisualAmong(screenSigs, fastImages + fastVideos, relaxed = false)?.let { best ->
                Log.d(TAG, "Fast-matched visual: ${best.name} (${best.size} B)")
                return best
            }
        }

        // Tier 2 Deep Pass: only run if Tier 1 missed
        val images = loadRecentEntries(context, isVideo = false, limit = MAX_IMAGES_TO_SCAN, multiKeyframe = false)
        val videos = loadRecentEntries(context, isVideo = true, limit = MAX_VIDEOS_TO_SCAN, multiKeyframe = true)
        if (hints.isVideoLikely) {
            findBestVisualAmong(screenSigs, videos, relaxed = true)?.let { vidBest ->
                Log.d(TAG, "Matched video visually (videoLikely): ${vidBest.name} (${vidBest.size} B)")
                return vidBest
            }
        }
        val candidates = if (hints.isVideoLikely) videos + images else images + videos

        findBestVisualAmong(screenSigs, candidates, relaxed = false)?.let { best ->
            Log.d(TAG, "Matched visual: ${best.name} (${best.size} B)")
            return best
        }

        Log.w(TAG, "No confident MediaStore match found.")
        return null
    }

    fun saveScreenshotFallback(
        context: Context,
        screenshot: Bitmap,
        cropGalleryBars: Boolean
    ): ActiveMediaItem? {
        val toSave = if (cropGalleryBars) cropNonUniformRegion(screenshot) else screenshot
        return try {
            val outDir = File(context.filesDir, "gesture_captures").apply { mkdirs() }
            val outFile = File(outDir, "throw_screen_${System.currentTimeMillis()}.png")
            FileOutputStream(outFile).use { fos ->
                toSave.compress(Bitmap.CompressFormat.PNG, 95, fos)
                fos.flush()
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            ActiveMediaItem(
                uriString = uri.toString(),
                name = outFile.name,
                size = outFile.length(),
                mimeType = "image/png",
                source = "SCREEN_CAPTURE",
                updatedAtMs = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            Log.e(TAG, "saveScreenshotFallback failed: ${e.message}")
            null
        } finally {
            if (toSave !== screenshot && !toSave.isRecycled) {
                toSave.recycle()
            }
        }
    }

    private fun cropNonUniformRegion(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 80 || h < 80) return src

        fun rowHasVariance(y: Int): Boolean {
            var minL = 255
            var maxL = 0
            val step = max(1, w / 24)
            var x = (w * 0.08f).toInt()
            val maxX = (w * 0.92f).toInt()
            while (x < maxX) {
                val p = src.getPixel(x, y)
                val l = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                if (l < minL) minL = l
                if (l > maxL) maxL = l
                x += step
            }
            return (maxL - minL) > 8
        }

        // Find the TALLEST contiguous band of textured rows so separated UI pills
        // (e.g. Samsung "Play video" at y=85% or Google Photos "14 Nov" header) never pollute the crop.
        val yStart = (h * 0.06f).toInt()
        val yEnd = (h * 0.90f).toInt()
        var bestTop = yStart
        var bestBottom = yEnd
        var bestLen = 0

        var curTop = -1
        var gapRows = 0
        val maxDarkRowsInsideMedia = max(12, (h * 0.015f).toInt())

        var y = yStart
        while (y < yEnd) {
            val active = rowHasVariance(y)
            if (active) {
                if (curTop == -1) curTop = y
                gapRows = 0
            } else if (curTop != -1) {
                gapRows += 4
                if (gapRows > maxDarkRowsInsideMedia) {
                    val segBottom = y - gapRows + 4
                    val segLen = segBottom - curTop
                    if (segLen > bestLen) {
                        bestLen = segLen
                        bestTop = curTop
                        bestBottom = segBottom
                    }
                    curTop = -1
                    gapRows = 0
                }
            }
            y += 4
        }
        if (curTop != -1) {
            val segBottom = yEnd - gapRows
            val segLen = segBottom - curTop
            if (segLen > bestLen) {
                bestLen = segLen
                bestTop = curTop
                bestBottom = segBottom
            }
        }

        val top = bestTop.coerceIn(0, h - 64)
        val bottom = bestBottom.coerceIn(top + 64, h)

        var left = 0
        var right = w - 1
        fun colHasVariance(x: Int): Boolean {
            var minL = 255
            var maxL = 0
            val step = max(1, (bottom - top) / 20)
            var cy = top
            while (cy < bottom) {
                val p = src.getPixel(x, cy)
                val l = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                if (l < minL) minL = l
                if (l > maxL) maxL = l
                cy += step
            }
            return (maxL - minL) > 8
        }

        while (left < right - 64 && !colHasVariance(left)) left += 4
        while (right > left + 64 && !colHasVariance(right)) right -= 4

        val cropW = (right - left + 1).coerceAtLeast(64)
        val cropH = (bottom - top).coerceAtLeast(64)
        return Bitmap.createBitmap(src, left, top, cropW, cropH)
    }

    private fun findBestVisualAmong(
        screenSigs: List<Triple<Long, Long, FloatArray>>,
        candidates: List<CachedMediaSig>,
        relaxed: Boolean
    ): ActiveMediaItem? {
        if (candidates.isEmpty()) return null
        val maxHamming = if (relaxed) 46 else MAX_HAMMING_128
        val maxMae = if (relaxed) 46f else MAX_SPATIAL_RGB_MAE

        var bestItem: ActiveMediaItem? = null
        var bestScore = Float.MAX_VALUE

        for (entry in candidates) {
            var entryBestScore = Float.MAX_VALUE
            for (sample in entry.samples) {
                for ((sH, sV, sGrid) in screenSigs) {
                    val hamTotal = java.lang.Long.bitCount(sH xor sample.dHash) +
                        java.lang.Long.bitCount(sV xor sample.vHash)
                    val rgbMae = spatialRgbMae(sGrid, sample.grid)
                    if (hamTotal <= maxHamming && rgbMae <= maxMae) {
                        val score = hamTotal.toFloat() + rgbMae * 0.6f
                        if (score < entryBestScore) entryBestScore = score
                    }
                }
            }
            if (entryBestScore < bestScore) {
                bestScore = entryBestScore
                bestItem = entry.item
            }
        }
        return bestItem?.copy(updatedAtMs = System.currentTimeMillis())
    }

    private fun findByVisibleFileName(
        context: Context,
        names: List<String>
    ): ActiveMediaItem? {
        val resolver = context.contentResolver
        val collections = listOf(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/mp4",
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/jpeg"
        )
        for (rawName in names) {
            val clean = rawName.trim()
            if (clean.length < 4) continue
            for ((uri, defaultMime) in collections) {
                val proj = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.MIME_TYPE
                )
                try {
                    resolver.query(
                        uri,
                        proj,
                        "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                        arrayOf(clean),
                        "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val id = c.getLong(0)
                            val name = c.getString(1) ?: clean
                            val size = c.getLong(2)
                            val mime = c.getString(3) ?: defaultMime
                            if (size > 0L) {
                                return ActiveMediaItem(
                                    uriString = ContentUris.withAppendedId(uri, id).toString(),
                                    name = name,
                                    size = size,
                                    mimeType = mime,
                                    source = "GALLERY_MATCH",
                                    updatedAtMs = System.currentTimeMillis()
                                )
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun findByTimestamp(
        context: Context,
        targetMs: Long,
        preferVideo: Boolean
    ): ActiveMediaItem? {
        val resolver = context.contentResolver
        val collections = if (preferVideo) {
            listOf(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/mp4",
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/jpeg"
            )
        } else {
            listOf(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/jpeg",
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/mp4"
            )
        }
        val windowMs = 90_000L
        val matches = mutableListOf<Pair<Long, ActiveMediaItem>>()

        for ((uri, defaultMime) in collections) {
            val proj = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_TAKEN
            )
            try {
                resolver.query(
                    uri,
                    proj,
                    "${MediaStore.MediaColumns.DATE_TAKEN} BETWEEN ? AND ?",
                    arrayOf((targetMs - windowMs).toString(), (targetMs + windowMs).toString()),
                    "${MediaStore.MediaColumns.DATE_TAKEN} DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: continue
                        val size = c.getLong(2)
                        val mime = c.getString(3) ?: defaultMime
                        val taken = c.getLong(4)
                        if (size > 0L) {
                            matches.add(
                                abs(taken - targetMs) to ActiveMediaItem(
                                    uriString = ContentUris.withAppendedId(uri, id).toString(),
                                    name = name,
                                    size = size,
                                    mimeType = mime,
                                    source = "GALLERY_MATCH",
                                    updatedAtMs = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        matches.sortBy { it.first }
        val first = matches.firstOrNull() ?: return null
        if (matches.size == 1 || first.first <= 60_000L) {
            return first.second
        }
        return null
    }

    private fun findVideoByDurationAndVisuals(
        context: Context,
        screenshot: Bitmap,
        hints: AccessibilityScreenHints
    ): ActiveMediaItem? {
        if (hints.visibleDurationsMs.isEmpty()) return null
        val videos = loadRecentEntries(context, isVideo = true, limit = 150, multiKeyframe = false)
        if (videos.isEmpty()) return null

        // In "0:14 / 0:29" player bars, the larger duration is the total length and smaller is position
        val sortedDesc = hints.visibleDurationsMs.distinct().sortedDescending()
        val positionHintMs = if (sortedDesc.size >= 2) sortedDesc.last() else null

        for (targetDurationMs in sortedDesc) {
            val durationMatches = videos.filter { v ->
                v.durationMs > 0L && abs(v.durationMs - targetDurationMs) <= 2800L
            }
            if (durationMatches.isEmpty()) continue

            if (durationMatches.size == 1) {
                return durationMatches.first().item.copy(updatedAtMs = System.currentTimeMillis())
            }

            val screenCrops = extractMultiCrops(screenshot)
            val screenSigs = screenCrops.map { crop ->
                Triple(computeDHash64(crop), computeVHash64(crop), computeSpatialRgb4x4(crop))
            }
            screenCrops.forEach { if (it !== screenshot) it.recycle() }

            // Enrich candidates with the exact frame at positionHintMs if available
            val enriched = if (positionHintMs != null && positionHintMs in 500L until targetDurationMs) {
                durationMatches.map { entry ->
                    val posSamples = extractVideoFrameSamplesAt(context, entry.item.uri, positionHintMs)
                    if (posSamples.isNotEmpty()) entry.copy(samples = posSamples + entry.samples) else entry
                }
            } else {
                durationMatches
            }

            findBestVisualAmong(screenSigs, enriched, relaxed = true)?.let {
                return it
            }
            return durationMatches.first().item.copy(updatedAtMs = System.currentTimeMillis())
        }

        return null
    }

    private fun loadEntriesForDateRange(
        context: Context,
        dayRange: Pair<Long, Long>
    ): List<CachedMediaSig> {
        val resolver = context.contentResolver
        val out = mutableListOf<CachedMediaSig>()
        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to false,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to true
        )
        for ((collection, isVideo) in collections) {
            val defaultMime = if (isVideo) "video/mp4" else "image/jpeg"
            val proj = if (isVideo) {
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.DATE_TAKEN,
                    MediaStore.Video.VideoColumns.DURATION
                )
            } else {
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.DATE_TAKEN
                )
            }
            try {
                resolver.query(
                    collection,
                    proj,
                    "${MediaStore.MediaColumns.DATE_TAKEN} BETWEEN ? AND ?",
                    arrayOf(dayRange.first.toString(), dayRange.second.toString()),
                    "${MediaStore.MediaColumns.DATE_TAKEN} DESC"
                )?.use { cursor ->
                    var count = 0
                    while (cursor.moveToNext() && count < 40) {
                        val id = cursor.getLong(0)
                        val name = cursor.getString(1) ?: continue
                        val size = cursor.getLong(2)
                        val mime = cursor.getString(3) ?: defaultMime
                        val taken = cursor.getLong(4)
                        val dur = if (isVideo) cursor.getLong(5) else 0L
                        if (size <= 0L) continue
                        val uri = ContentUris.withAppendedId(collection, id)
                        buildOrGetCachedSig(context, uri, id, name, size, mime, taken, dur, isVideo, multiKeyframe = isVideo)
                            ?.let {
                                out.add(it)
                                count++
                            }
                    }
                }
            } catch (_: Exception) {}
        }
        return out
    }

    private fun loadRecentEntries(
        context: Context,
        isVideo: Boolean,
        limit: Int,
        multiKeyframe: Boolean
    ): List<CachedMediaSig> {
        val resolver = context.contentResolver
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val defaultMime = if (isVideo) "video/mp4" else "image/jpeg"

        val proj = if (isVideo) {
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.Video.VideoColumns.DURATION
            )
        } else {
            arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.DATE_TAKEN
            )
        }

        val results = mutableListOf<CachedMediaSig>()
        try {
            resolver.query(
                collection,
                proj,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    val id = cursor.getLong(0)
                    val name = cursor.getString(1) ?: continue
                    val size = cursor.getLong(2)
                    val mime = cursor.getString(3) ?: defaultMime
                    val dateTaken = cursor.getLong(4)
                    val durationMs = if (isVideo) cursor.getLong(5) else 0L
                    if (size <= 0L) continue

                    val contentUri = ContentUris.withAppendedId(collection, id)
                    val useMf = isVideo && multiKeyframe && count < MAX_VIDEO_MULTI_KEYFRAME_SCAN
                    buildOrGetCachedSig(context, contentUri, id, name, size, mime, dateTaken, durationMs, isVideo, useMf)
                        ?.let {
                            results.add(it)
                            count++
                        }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "loadRecentEntries($isVideo) error: ${e.message}")
        }
        return results
    }

    private fun buildOrGetCachedSig(
        context: Context,
        contentUri: Uri,
        id: Long,
        name: String,
        size: Long,
        mime: String,
        dateTaken: Long,
        durationMs: Long,
        isVideo: Boolean,
        multiKeyframe: Boolean
    ): CachedMediaSig? {
        val cacheKey = "$id:$size:${if (multiKeyframe) "mf20" else "1"}_v4"
        sigCache[cacheKey]?.let { return it }

        val frames = mutableListOf<Bitmap>()
        loadSquareThumbnail(context, contentUri, id, isVideo)?.let { frames.add(it) }

        if (isVideo && multiKeyframe) {
            extractVideoKeyframes(context, contentUri, durationMs).forEach { frames.add(it) }
        }
        if (frames.isEmpty()) return null

        val samples = ArrayList<SigSample>(frames.size * 2)
        for (bmp in frames) {
            // 1. Center-square signature (matches cropped viewer & 1:1 tiles)
            val sq = centerSquare(bmp)
            samples.add(SigSample(computeDHash64(sq), computeVHash64(sq), computeSpatialRgb4x4(sq)))
            // 2. Full aspect-preserved signature (matches full photo/video inside letterbox rect)
            if (sq !== bmp) {
                samples.add(SigSample(computeDHash64(bmp), computeVHash64(bmp), computeSpatialRgb4x4(bmp)))
                sq.recycle()
            }
            bmp.recycle()
        }

        val entry = CachedMediaSig(
            item = ActiveMediaItem(
                uriString = contentUri.toString(),
                name = name,
                size = size,
                mimeType = mime,
                source = "GALLERY_MATCH",
                updatedAtMs = System.currentTimeMillis()
            ),
            durationMs = durationMs,
            dateTakenMs = dateTaken,
            samples = samples
        )
        if (sigCache.size > 700) sigCache.clear()
        sigCache[cacheKey] = entry
        return entry
    }

    private fun extractVideoFrameSamplesAt(context: Context, uri: Uri, positionMs: Long): List<SigSample> {
        val out = mutableListOf<SigSample>()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val frame = retriever.getFrameAtTime(positionMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
            if (frame != null) {
                val sq = centerSquare(frame)
                out.add(SigSample(computeDHash64(sq), computeVHash64(sq), computeSpatialRgb4x4(sq)))
                if (sq !== frame) {
                    out.add(SigSample(computeDHash64(frame), computeVHash64(frame), computeSpatialRgb4x4(frame)))
                    sq.recycle()
                }
                frame.recycle()
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
        return out
    }

    private fun extractVideoKeyframes(context: Context, uri: Uri, durationMs: Long): List<Bitmap> {
        val out = mutableListOf<Bitmap>()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val resolvedDurationMs = durationMs.takeIf { it > 0L }
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?: 0L

            val timestampsUs = LinkedHashSet<Long>()
            // Early frames (0.15s, 0.7s, 1.4s) for Samsung/Google Photos autoplay loops
            timestampsUs.add(150_000L)
            if (resolvedDurationMs > 900L) timestampsUs.add(700_000L)
            if (resolvedDurationMs > 1800L) timestampsUs.add(1_400_000L)

            if (resolvedDurationMs > 2000L) {
                val slices = 17
                for (i in 0 until slices) {
                    val frac = 0.05f + (i.toFloat() / (slices - 1).toFloat()) * 0.90f
                    timestampsUs.add((resolvedDurationMs * frac * 1000f).toLong())
                }
            }

            for (us in timestampsUs) {
                val frame = retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (frame != null) {
                    // Preserve original aspect ratio (max 128px) so full-frame AND center-square both hash accurately
                    val maxDim = max(frame.width, frame.height).coerceAtLeast(1)
                    val scale = 128f / maxDim.toFloat()
                    val tw = (frame.width * scale).toInt().coerceAtLeast(24)
                    val th = (frame.height * scale).toInt().coerceAtLeast(24)
                    val small = Bitmap.createScaledBitmap(frame, tw, th, true)
                    if (small !== frame) frame.recycle()
                    out.add(small)
                }
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
        return out
    }

    private fun loadSquareThumbnail(
        context: Context,
        uri: Uri,
        id: Long,
        isVideo: Boolean
    ): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(uri, Size(128, 128), null)
            } else {
                @Suppress("DEPRECATION")
                if (isVideo) {
                    MediaStore.Video.Thumbnails.getThumbnail(
                        context.contentResolver,
                        id,
                        MediaStore.Video.Thumbnails.MINI_KIND,
                        null
                    )
                } else {
                    MediaStore.Images.Thumbnails.getThumbnail(
                        context.contentResolver,
                        id,
                        MediaStore.Images.Thumbnails.MINI_KIND,
                        null
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractMultiCrops(src: Bitmap): List<Bitmap> {
        val w = src.width
        val h = src.height
        if (w < 80 || h < 80) return listOf(src)

        val crops = mutableListOf<Bitmap>()
        // 1. Exact detected media box (strips solid top/bottom/side letterbox bars)
        val contentBox = cropNonUniformRegion(src)
        crops.add(contentBox)
        if (contentBox.width != contentBox.height) {
            crops.add(centerSquare(contentBox))
        }
        // 1b. UI-free 74% interior box (ignores edge overlay pills like Play/Mute/Date)
        if (contentBox.width >= 100 && contentBox.height >= 100) {
            val ix = (contentBox.width * 0.13f).toInt()
            val iy = (contentBox.height * 0.13f).toInt()
            val iw = (contentBox.width * 0.74f).toInt().coerceAtLeast(48)
            val ih = (contentBox.height * 0.74f).toInt().coerceAtLeast(48)
            crops.add(Bitmap.createBitmap(contentBox, ix, iy, iw, ih))
        }

        // 2. Classic center-square sweep across screen heights
        val side = min(w, (h * 0.56f).toInt()).coerceAtLeast(64)
        val x = ((w - side) / 2).coerceIn(0, max(0, w - side))
        val yPositions = listOf(
            (h * 0.14f).toInt(),
            (h * 0.22f).toInt(),
            ((h - side) / 2),
            (h * 0.30f).toInt()
        )
        for (rawY in yPositions) {
            val y = rawY.coerceIn(0, max(0, h - side))
            crops.add(Bitmap.createBitmap(src, x, y, side, side))
        }
        return crops
    }

    private fun centerSquare(src: Bitmap): Bitmap {
        val side = min(src.width, src.height)
        if (src.width == src.height) return src
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        return Bitmap.createBitmap(src, x, y, side, side)
    }

    private fun computeDHash64(src: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(src, 9, 8, true)
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val p1 = scaled.getPixel(x, y)
                val p2 = scaled.getPixel(x + 1, y)
                val l1 = Color.red(p1) * 30 + Color.green(p1) * 59 + Color.blue(p1) * 11
                val l2 = Color.red(p2) * 30 + Color.green(p2) * 59 + Color.blue(p2) * 11
                if (l1 > l2) hash = hash or (1L shl bit)
                bit++
            }
        }
        if (scaled !== src) scaled.recycle()
        return hash
    }

    private fun computeVHash64(src: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(src, 8, 9, true)
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val p1 = scaled.getPixel(x, y)
                val p2 = scaled.getPixel(x, y + 1)
                val l1 = Color.red(p1) * 30 + Color.green(p1) * 59 + Color.blue(p1) * 11
                val l2 = Color.red(p2) * 30 + Color.green(p2) * 59 + Color.blue(p2) * 11
                if (l1 > l2) hash = hash or (1L shl bit)
                bit++
            }
        }
        if (scaled !== src) scaled.recycle()
        return hash
    }

    private fun computeSpatialRgb4x4(src: Bitmap): FloatArray {
        val scaled = Bitmap.createScaledBitmap(src, 4, 4, true)
        val out = FloatArray(48)
        var idx = 0
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val p = scaled.getPixel(x, y)
                out[idx++] = Color.red(p).toFloat()
                out[idx++] = Color.green(p).toFloat()
                out[idx++] = Color.blue(p).toFloat()
            }
        }
        if (scaled !== src) scaled.recycle()
        return out
    }

    private fun spatialRgbMae(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) {
            sum += abs(a[i] - b[i])
        }
        return sum / a.size.toFloat()
    }
}
