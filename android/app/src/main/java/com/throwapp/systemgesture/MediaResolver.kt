package com.throwapp.systemgesture

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

enum class MediaKind {
    IMAGE,
    VIDEO,
    PDF,
    YOUTUBE_LINK,
    SPOTIFY_LINK,
    SCREEN_PREVIEW,
    UNSUPPORTED
}

data class ResolvedMedia(
    val kind: MediaKind,
    val sourceApp: String,
    val acquisitionSource: String,
    val contentUri: Uri?,
    val mimeType: String,
    val displayName: String,
    val sizeBytes: Long,
    val previewPath: String = "",
    val thumbnailUrl: String = "",
    val durationMs: Long = 0L,
    val pageCount: Int = 0,
    val aspectRatio: Float = 0f,
    val transferable: Boolean = false,
    val contentReadable: Boolean = false,
    val stagedFilePath: String = "",
    val sha256: String = "",
    val acquisitionStatus: String = "",
    val title: String = "",
    val subtitle: String = "",
    val searchQuery: String = "",
    val youtubeVideoId: String = ""
) {
    fun toActiveMediaItem(): ActiveMediaItem {
        return ActiveMediaItem(
            uriString = contentUri?.toString() ?: "",
            name = displayName,
            size = sizeBytes.coerceAtLeast(1L),
            mimeType = mimeType,
            source = acquisitionSource,
            updatedAtMs = System.currentTimeMillis(),
            songTitle = title,
            artistName = subtitle,
            searchQuery = searchQuery,
            durationMs = durationMs,
            pageCount = pageCount,
            aspectRatio = aspectRatio,
            previewPath = previewPath,
            thumbnailUrl = thumbnailUrl,
            youtubeVideoId = youtubeVideoId,
            sha256 = sha256
        )
    }
}

object MediaResolver {
    private const val TAG = "[THROW][MEDIA]"
    private const val BUFFER_SIZE = 256 * 1024
    private const val FAST_HASH_LIMIT_BYTES = 64L * 1024L * 1024L

    sealed class ResolveInput {
        data class ShareIntent(val intent: Intent?) : ResolveInput()
        data class PickedUris(val uris: List<Uri>) : ResolveInput()
        data class ExistingItem(val item: ActiveMediaItem, val sourceApp: String = "") : ResolveInput()
        object AccessibilityForeground : ResolveInput()
    }

    private val YT_URL_REGEX = Regex(
        """https?://(?:www\.|m\.|music\.)?(?:youtube\.com/(?:shorts/|watch\?[^\s]*v=|embed/|live/)|youtu\.be/)([A-Za-z0-9_\-]{6,20})[^\s]*""",
        RegexOption.IGNORE_CASE
    )
    private val SPOTIFY_URL_REGEX = Regex(
        """https?://open\.spotify\.com/(track|album|playlist)/([A-Za-z0-9]+)[^\s]*""",
        RegexOption.IGNORE_CASE
    )

    fun resolve(context: Context, input: ResolveInput): List<ResolvedMedia> {
        return when (input) {
            is ResolveInput.ShareIntent -> resolveShareIntent(context, input.intent)
            is ResolveInput.PickedUris -> resolvePickedUris(context, input.uris)
            is ResolveInput.ExistingItem -> listOfNotNull(classifyActiveItem(context, input.item, input.sourceApp))
            is ResolveInput.AccessibilityForeground -> resolveAccessibilityForeground(context)
        }
    }

    fun generatePreview(context: Context, media: ResolvedMedia): ResolvedMedia {
        if (media.kind == MediaKind.UNSUPPORTED) return media
        if (media.kind == MediaKind.YOUTUBE_LINK || media.kind == MediaKind.SPOTIFY_LINK) {
            val thumb = if (media.kind == MediaKind.YOUTUBE_LINK && media.youtubeVideoId.isNotBlank() && media.thumbnailUrl.isBlank()) {
                "https://i.ytimg.com/vi/${media.youtubeVideoId}/hqdefault.jpg"
            } else {
                media.thumbnailUrl
            }
            Log.i(TAG, "Preview generated kind=${media.kind} hasThumbUrl=${thumb.isNotBlank()}")
            return media.copy(thumbnailUrl = thumb)
        }

        val enriched = MediaPreviewHelper.extractMetadataAndPreview(context, media.toActiveMediaItem()).item
        Log.i(
            TAG,
            "Preview generated kind=${media.kind} durMs=${enriched.durationMs} pages=${enriched.pageCount} ratio=${enriched.aspectRatio}"
        )
        return media.copy(
            previewPath = enriched.previewPath,
            durationMs = enriched.durationMs,
            pageCount = enriched.pageCount,
            aspectRatio = enriched.aspectRatio
        )
    }

    /**
     * Verifies actual content readability via ContentResolver.openInputStream(uri), stages
     * non-seekable or temporary document-provider streams (e.g. Google Drive PDFs) into
     * app-private staging storage if needed, calculates real byte size and SHA-256 checksum.
     */
    fun prepareForTransfer(context: Context, media: ResolvedMedia): ResolvedMedia {
        if (media.kind == MediaKind.UNSUPPORTED) {
            Log.e(TAG, "Error: cannot prepare UNSUPPORTED media")
            return media.copy(transferable = false, contentReadable = false)
        }

        if (media.kind == MediaKind.YOUTUBE_LINK || media.kind == MediaKind.SPOTIFY_LINK) {
            val valid = media.contentUri != null || media.searchQuery.isNotBlank()
            Log.i(TAG, "Transfer preparation complete kind=${media.kind} linkValid=$valid")
            return media.copy(transferable = valid, contentReadable = valid, acquisitionStatus = "READY_LINK")
        }

        val uri = media.contentUri
        if (uri == null) {
            Log.e(TAG, "Error: missing URI for ${media.kind}")
            return media.copy(transferable = false, contentReadable = false, acquisitionStatus = "MISSING_URI")
        }

        val resolver = context.contentResolver
        // Verify we can read bytes via InputStream (never assume URI.toString() is a file path)
        var verifiedSize = media.sizeBytes
        var stagedPath = media.stagedFilePath
        var activeUri = uri

        val afdSize = try {
            resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (_: Exception) {
            -1L
        }
        val needsPfdFallback = afdSize <= 0L

        val streamResult = try {
            if (needsPfdFallback || (media.acquisitionSource == "SHARE_SHEET" && media.stagedFilePath.isBlank())) {
                stageStreamToPrivateStorage(context, uri, media.displayName, media.mimeType)
            } else if (afdSize <= FAST_HASH_LIMIT_BYTES) {
                computeStreamSizeAndSha256(context, uri)
            } else {
                // Large (>64MB) seekable video/file: verify readable via openInputStream without stalling 1GB upfront hash
                resolver.openInputStream(uri)?.use { input ->
                    val probe = ByteArray(4096)
                    val r = input.read(probe)
                    if (r >= 0) Triple(afdSize, "", null) else null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error: original content unreadable for mime=${media.mimeType}: ${e.message}")
            null
        }

        if (streamResult == null) {
            return media.copy(
                contentReadable = false,
                transferable = false,
                acquisitionStatus = "UNREADABLE"
            )
        }

        val (actualBytes, sha256Hex, stagedFile) = streamResult
        if (actualBytes <= 0L) {
            Log.e(TAG, "Error: zero-byte content for mime=${media.mimeType}")
            stagedFile?.delete()
            return media.copy(contentReadable = false, transferable = false, acquisitionStatus = "EMPTY_CONTENT")
        }

        verifiedSize = actualBytes
        if (stagedFile != null) {
            stagedPath = stagedFile.absolutePath
            activeUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", stagedFile)
        }

        Log.i(TAG, "Original content readable=true mime=${media.mimeType} bytes=$verifiedSize")
        Log.i(TAG, "Transfer preparation complete kind=${media.kind} sha256=${sha256Hex.take(12)}...")

        return media.copy(
            contentUri = activeUri,
            sizeBytes = verifiedSize,
            stagedFilePath = stagedPath,
            sha256 = sha256Hex,
            contentReadable = true,
            transferable = true,
            acquisitionStatus = "READY_TRANSFER"
        )
    }

    fun release(context: Context, media: ResolvedMedia) {
        if (media.stagedFilePath.isNotBlank()) {
            try { File(media.stagedFilePath).delete() } catch (_: Exception) {}
        }
        if (media.acquisitionSource == "SCREEN_CAPTURE" && media.contentUri != null) {
            try { context.contentResolver.delete(media.contentUri, null, null) } catch (_: Exception) {}
        }
        if (media.contentUri != null &&
            (media.acquisitionSource == "SHARE_SHEET" || media.acquisitionSource == "THROW_PICKER")
        ) {
            try {
                context.contentResolver.releasePersistableUriPermission(
                    media.contentUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------------
    // Internal Resolvers
    // ------------------------------------------------------------------------

    private fun resolveShareIntent(context: Context, intent: Intent?): List<ResolvedMedia> {
        if (intent == null) return emptyList()
        val action = intent.action ?: return emptyList()
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return emptyList()

        val sourceApp = intent.`package` ?: "android.share_sheet"
        Log.i(TAG, "Source detected=$sourceApp action=$action mime=${intent.type}")

        // 1. Check text/plain URLs first (YouTube Shorts, YouTube Watch, Spotify links)
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: ""
        val sharedSubject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim() ?: ""
        if (sharedText.isNotEmpty() && (intent.type == "text/plain" || YT_URL_REGEX.containsMatchIn(sharedText) || SPOTIFY_URL_REGEX.containsMatchIn(sharedText))) {
            resolveSharedTextLink(sharedText, sharedSubject, sourceApp)?.let {
                Log.i(TAG, "URI acquired=${it.contentUri} kind=${it.kind}")
                return listOf(generatePreview(context, it))
            }
        }

        // 2. Collect all shared content:// URIs (EXTRA_STREAM + ClipData)
        val uris = LinkedHashSet<Uri>()
        if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val single: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (single != null) uris.add(single)
        } else {
            @Suppress("DEPRECATION")
            val multi: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (multi != null) uris.addAll(multi)
        }

        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
                val clipTxt = clip.getItemAt(i).text?.toString()?.trim()
                if (!clipTxt.isNullOrEmpty() && uris.isEmpty()) {
                    resolveSharedTextLink(clipTxt, sharedSubject, sourceApp)?.let {
                        return listOf(generatePreview(context, it))
                    }
                }
            }
        }

        if (uris.isEmpty()) return emptyList()

        val takeFlags = intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
        val out = mutableListOf<ResolvedMedia>()
        for (uri in uris) {
            var persistable = false
            if (takeFlags != 0) {
                try {
                    context.contentResolver.takePersistableUriPermission(uri, takeFlags)
                    persistable = true
                } catch (_: Exception) {
                    persistable = false
                }
            }
            val resolved = resolveContentUri(
                context = context,
                uri = uri,
                fallbackMime = intent.type,
                sourceApp = sourceApp,
                acquisitionSource = "SHARE_SHEET",
                mustStageTemporaryGrant = !persistable
            )
            if (resolved != null && resolved.transferable) {
                out.add(generatePreview(context, resolved))
            }
        }
        return out
    }

    private fun resolvePickedUris(context: Context, uris: List<Uri>): List<ResolvedMedia> {
        Log.i(TAG, "Source detected=THROW_PICKER count=${uris.size}")
        val out = mutableListOf<ResolvedMedia>()
        for (uri in uris) {
            var persistable = false
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                persistable = true
            } catch (_: Exception) {}
            val resolved = resolveContentUri(
                context = context,
                uri = uri,
                fallbackMime = null,
                sourceApp = context.packageName,
                acquisitionSource = "THROW_PICKER",
                mustStageTemporaryGrant = !persistable
            )
            if (resolved != null && resolved.transferable) {
                out.add(generatePreview(context, resolved))
            }
        }
        return out
    }

    private fun resolveAccessibilityForeground(context: Context): List<ResolvedMedia> {
        val a11y = ThrowGalleryAccessibilityService.instance ?: return emptyList()
        val fgPkg = a11y.resolveActiveExternalPackage(context)
        Log.i(TAG, "Source detected=$fgPkg via AccessibilityForeground")
        val item = a11y.captureCurrentTarget(context) ?: return emptyList()
        val classified = classifyActiveItem(context, item, fgPkg) ?: return emptyList()
        val withPreview = generatePreview(context, classified)
        val prepared = prepareForTransfer(context, withPreview)
        return if (prepared.transferable) listOf(prepared) else emptyList()
    }

    private fun resolveSharedTextLink(text: String, subject: String, sourceApp: String): ResolvedMedia? {
        val ytMatch = YT_URL_REGEX.find(text)
        if (ytMatch != null) {
            val rawUrl = ytMatch.value.trim()
            val videoId = ytMatch.groupValues.getOrNull(1)?.trim() ?: ""
            val isShort = rawUrl.contains("/shorts/", ignoreCase = true)
            val canonicalUrl = when {
                isShort && videoId.isNotBlank() -> "https://www.youtube.com/shorts/$videoId"
                videoId.isNotBlank() -> "https://youtu.be/$videoId"
                else -> rawUrl
            }
            val cleanTitle = subject.ifBlank {
                if (isShort) "YouTube Short" else "YouTube Video"
            }
            val thumbUrl = if (videoId.isNotBlank()) {
                "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            } else {
                ""
            }
            return ResolvedMedia(
                kind = MediaKind.YOUTUBE_LINK,
                sourceApp = sourceApp,
                acquisitionSource = "YOUTUBE_VIDEO",
                contentUri = Uri.parse(canonicalUrl),
                mimeType = "application/x-throw-youtube",
                displayName = cleanTitle,
                sizeBytes = 1L,
                thumbnailUrl = thumbUrl,
                transferable = true,
                contentReadable = true,
                acquisitionStatus = "LINK_ACQUIRED",
                title = cleanTitle,
                subtitle = if (isShort) "YouTube Shorts" else "YouTube",
                searchQuery = cleanTitle,
                youtubeVideoId = videoId
            )
        }

        val spMatch = SPOTIFY_URL_REGEX.find(text)
        if (spMatch != null) {
            val rawUrl = spMatch.value.trim()
            val title = subject.ifBlank { "Spotify Track" }
            return ResolvedMedia(
                kind = MediaKind.SPOTIFY_LINK,
                sourceApp = sourceApp,
                acquisitionSource = "SPOTIFY_SONG",
                contentUri = Uri.parse(rawUrl),
                mimeType = "application/x-throw-spotify",
                displayName = title,
                sizeBytes = 1L,
                transferable = true,
                contentReadable = true,
                acquisitionStatus = "LINK_ACQUIRED",
                title = title,
                subtitle = "Spotify",
                searchQuery = title
            )
        }
        return null
    }

    private fun resolveContentUri(
        context: Context,
        uri: Uri,
        fallbackMime: String?,
        sourceApp: String,
        acquisitionSource: String,
        mustStageTemporaryGrant: Boolean
    ): ResolvedMedia? {
        Log.i(TAG, "URI acquired scheme=${uri.scheme} authority=${uri.authority}")
        val resolver = context.contentResolver

        var displayName = ""
        var reportedSize = -1L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nIdx >= 0 && !cursor.isNull(nIdx)) displayName = cursor.getString(nIdx) ?: ""
                        if (sIdx >= 0 && !cursor.isNull(sIdx)) reportedSize = cursor.getLong(sIdx)
                    }
                }
        } catch (_: Exception) {}

        val detectedMime = resolveMimeType(context, uri, fallbackMime, displayName)
        Log.i(TAG, "MIME resolved=$detectedMime")

        val kind = when {
            detectedMime.equals("application/pdf", ignoreCase = true) ||
                displayName.lowercase(Locale.US).endsWith(".pdf") -> MediaKind.PDF
            detectedMime.startsWith("image/", ignoreCase = true) -> MediaKind.IMAGE
            detectedMime.startsWith("video/", ignoreCase = true) -> MediaKind.VIDEO
            else -> MediaKind.UNSUPPORTED
        }

        if (kind == MediaKind.UNSUPPORTED) {
            Log.w(TAG, "Error: unsupported MIME=$detectedMime")
            return null
        }

        val safeName = sanitizeName(
            displayName.ifBlank {
                val ext = when (kind) {
                    MediaKind.PDF -> ".pdf"
                    MediaKind.VIDEO -> ".mp4"
                    MediaKind.IMAGE -> ".jpg"
                    else -> ""
                }
                val ts = System.currentTimeMillis()
                when (kind) {
                    MediaKind.PDF -> "document_$ts$ext"
                    MediaKind.VIDEO -> "video_$ts$ext"
                    else -> "image_$ts$ext"
                }
            },
            ensurePdfExt = kind == MediaKind.PDF
        )

        // Stage immediately while Intent read grant is alive if temporary OR non-seekable (e.g. Drive PDFs)
        val afdSize = try {
            resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (_: Exception) {
            -1L
        }
        val hasSeekableFd = afdSize > 0L

        val shouldStageNow = mustStageTemporaryGrant || !hasSeekableFd || reportedSize <= 0L
        var stagedPath = ""
        var activeUri = uri
        var finalSize = reportedSize
        var sha256 = ""

        if (shouldStageNow) {
            val staged = try {
                stageStreamToPrivateStorage(context, uri, safeName, detectedMime)
            } catch (e: Exception) {
                Log.e(TAG, "Error: staging ContentResolver stream failed: ${e.message}")
                null
            } ?: return null

            finalSize = staged.first
            sha256 = staged.second
            val file = staged.third ?: return null
            stagedPath = file.absolutePath
            activeUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } else if (afdSize <= FAST_HASH_LIMIT_BYTES) {
            val probed = try {
                computeStreamSizeAndSha256(context, uri)
            } catch (e: Exception) {
                Log.e(TAG, "Error: reading ContentResolver stream failed: ${e.message}")
                null
            } ?: return null
            finalSize = probed.first
            sha256 = probed.second
        } else {
            val readable = try {
                resolver.openInputStream(uri)?.use { it.read() >= 0 } == true
            } catch (_: Exception) {
                false
            }
            if (!readable) {
                Log.e(TAG, "Error: reading large ContentResolver stream failed")
                return null
            }
            finalSize = afdSize
        }

        if (finalSize <= 0L) {
            Log.e(TAG, "Error: resolved size is 0 for $safeName")
            return null
        }

        Log.i(TAG, "Original content readable=true kind=$kind size=$finalSize staged=${stagedPath.isNotBlank()}")

        return ResolvedMedia(
            kind = kind,
            sourceApp = sourceApp,
            acquisitionSource = acquisitionSource,
            contentUri = activeUri,
            mimeType = if (kind == MediaKind.PDF) "application/pdf" else detectedMime,
            displayName = safeName,
            sizeBytes = finalSize,
            transferable = true,
            contentReadable = true,
            stagedFilePath = stagedPath,
            sha256 = sha256,
            acquisitionStatus = "RESOLVED"
        )
    }

    private fun classifyActiveItem(
        context: Context,
        item: ActiveMediaItem,
        sourceApp: String
    ): ResolvedMedia? {
        val kind = when {
            item.isSpotifyLink -> MediaKind.SPOTIFY_LINK
            item.isYouTubeLink -> MediaKind.YOUTUBE_LINK
            item.isScreenPreview -> MediaKind.SCREEN_PREVIEW
            item.isPdf -> MediaKind.PDF
            item.isVideo -> MediaKind.VIDEO
            item.isImage -> MediaKind.IMAGE
            else -> MediaKind.UNSUPPORTED
        }
        if (kind == MediaKind.UNSUPPORTED) return null

        val readable = item.isActionLink || try {
            context.contentResolver.openInputStream(item.uri)?.use { true } == true
        } catch (_: Exception) {
            false
        }
        return ResolvedMedia(
            kind = kind,
            sourceApp = sourceApp,
            acquisitionSource = item.source,
            contentUri = if (item.uriString.isNotBlank()) item.uri else null,
            mimeType = item.mimeType,
            displayName = item.name,
            sizeBytes = item.size,
            previewPath = item.previewPath,
            thumbnailUrl = item.thumbnailUrl,
            durationMs = item.durationMs,
            pageCount = item.pageCount,
            aspectRatio = item.aspectRatio,
            transferable = readable,
            contentReadable = readable,
            sha256 = item.sha256,
            title = item.songTitle,
            subtitle = item.artistName,
            searchQuery = item.searchQuery,
            youtubeVideoId = item.youtubeVideoId
        )
    }

    private fun resolveMimeType(
        context: Context,
        uri: Uri,
        fallbackMime: String?,
        displayName: String
    ): String {
        val resolverMime = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        val cleanFallback = fallbackMime?.takeIf { it != "*/*" && !it.endsWith("/*") }
        val guessed = guessMimeFromName(displayName.ifBlank { uri.toString() })

        val candidate = resolverMime ?: cleanFallback ?: guessed
        if (candidate == "application/octet-stream" && guessed != "application/octet-stream") {
            return guessed
        }
        return candidate
    }

    private fun guessMimeFromName(raw: String): String {
        val low = raw.lowercase(Locale.US)
        return when {
            low.endsWith(".pdf") -> "application/pdf"
            low.endsWith(".mp4") || low.endsWith(".mkv") || low.endsWith(".mov") || low.endsWith(".webm") -> "video/mp4"
            low.endsWith(".png") -> "image/png"
            low.endsWith(".webp") -> "image/webp"
            low.endsWith(".heic") || low.endsWith(".heif") -> "image/heic"
            low.endsWith(".jpg") || low.endsWith(".jpeg") -> "image/jpeg"
            else -> "application/octet-stream"
        }
    }

    private fun stageStreamToPrivateStorage(
        context: Context,
        uri: Uri,
        displayName: String,
        @Suppress("UNUSED_PARAMETER") mimeType: String
    ): Triple<Long, String, File?>? {
        val stageDir = File(context.filesDir, "throw_staged").apply { mkdirs() }
        // Prune stale staged files older than 2 hours
        val cutoff = System.currentTimeMillis() - 2 * 3600_000L
        stageDir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }

        val outFile = File(stageDir, "${System.currentTimeMillis()}_${sanitizeName(displayName, false)}")
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L

        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(outFile).use { output ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                    digest.update(buf, 0, read)
                    total += read
                }
                output.flush()
            }
        } ?: return null

        if (total <= 0L) {
            outFile.delete()
            return null
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return Triple(total, sha, outFile)
    }

    private fun computeStreamSizeAndSha256(context: Context, uri: Uri): Triple<Long, String, File?>? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        var total = 0L
        context.contentResolver.openInputStream(uri)?.use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
                total += read
            }
        } ?: return null
        if (total <= 0L) return null
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        return Triple(total, sha, null)
    }

    private fun sanitizeName(raw: String, ensurePdfExt: Boolean): String {
        val clean = raw
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace("..", "_")
            .replace(Regex("[\\x00-\\x1F\\x7F<>:\"|?*]"), "_")
            .trim()
            .ifBlank { "media_${System.currentTimeMillis()}" }
            .take(160)
        return if (ensurePdfExt && !clean.lowercase(Locale.US).endsWith(".pdf")) {
            "$clean.pdf"
        } else {
            clean
        }
    }
}
