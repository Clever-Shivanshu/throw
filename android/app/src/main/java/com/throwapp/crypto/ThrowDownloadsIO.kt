package com.throwapp.crypto

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Shared MediaStore/Downloads writer for decrypted incoming THROW streams.
 * Ensures files remain hidden/pending until AES-256-GCM tags, byte counts, and SHA-256 verify cleanly.
 */
object ThrowDownloadsIO {
    data class PendingTarget(
        val destUri: Uri?,
        val destFile: File?,
        val actualName: String,
        val mimeType: String,
        val outStream: OutputStream
    )

    data class FinalizedTarget(
        val uriString: String,
        val displayPath: String,
        val actualName: String
    )

    fun openPendingDownload(
        context: Context,
        fileName: String,
        mimeType: String
    ): PendingTarget {
        val safeMime = mimeType.ifBlank { "application/octet-stream" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, safeMime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/THROW")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Unable to create file in Downloads/THROW")
            val rawOut = resolver.openOutputStream(destUri)
                ?: run {
                    try { resolver.delete(destUri, null, null) } catch (_: Exception) {}
                    throw IllegalStateException("Unable to write to Downloads/THROW")
                }
            PendingTarget(
                destUri = destUri,
                destFile = null,
                actualName = fileName,
                mimeType = safeMime,
                outStream = BufferedOutputStream(rawOut, 512 * 1024)
            )
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "THROW")
            if (!dir.exists()) dir.mkdirs()
            val destFile = resolveUniqueFile(dir, fileName)
            PendingTarget(
                destUri = null,
                destFile = destFile,
                actualName = destFile.name,
                mimeType = safeMime,
                outStream = BufferedOutputStream(FileOutputStream(destFile), 512 * 1024)
            )
        }
    }

    fun finalizePendingDownload(context: Context, target: PendingTarget): FinalizedTarget {
        try {
            target.outStream.flush()
            target.outStream.close()
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val uri = target.destUri ?: throw IllegalStateException("Missing destination URI")
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null
            )
            var finalName = target.actualName
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                    if (idx >= 0) finalName = c.getString(idx) ?: finalName
                }
            }
            return FinalizedTarget(
                uriString = uri.toString(),
                displayPath = "Downloads/THROW/$finalName",
                actualName = finalName
            )
        } else {
            val file = target.destFile ?: throw IllegalStateException("Missing destination file")
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(target.mimeType), null)
            val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            return FinalizedTarget(
                uriString = contentUri.toString(),
                displayPath = "Downloads/THROW/${file.name}",
                actualName = file.name
            )
        }
    }

    fun abortPendingDownload(context: Context, target: PendingTarget?) {
        if (target == null) return
        try { target.outStream.close() } catch (_: Exception) {}
        try { target.destUri?.let { context.contentResolver.delete(it, null, null) } } catch (_: Exception) {}
        try { target.destFile?.delete() } catch (_: Exception) {}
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
}
