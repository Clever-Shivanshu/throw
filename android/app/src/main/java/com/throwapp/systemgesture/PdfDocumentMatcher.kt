package com.throwapp.systemgesture

import android.content.ContentUris
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

object PdfDocumentMatcher {
    private const val TAG = "ThrowPdfMatcher"

    private val DEDICATED_PDF_VIEWERS = setOf(
        "com.google.android.apps.docs",      // Google Drive / Drive PDF Viewer
        "com.google.android.apps.pdfviewer", // Google PDF Viewer
        "com.adobe.reader",
        "cn.wps.moffice_eng",
        "com.microsoft.office.officehubrow",
        "com.foxit.mobile.pdf.lite"
    )

    private val GENERIC_FILE_VIEWERS = setOf(
        "com.google.android.apps.nbu.files",
        "com.sec.android.app.myfiles",
        "com.coloros.filemanager",
        "com.oneplus.filemanager",
        "com.mi.android.globalFileexplorer",
        "com.android.chrome",
        "com.sec.android.app.sbrowser"
    )

    fun hasAllFilesAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            MediaStoreMatcher.hasMediaReadPermission(context)
        }
    }

    fun tryMatchOpenPdf(
        context: Context,
        activePkg: String,
        root: AccessibilityNodeInfo?,
        screenHeight: Int
    ): ActiveMediaItem? {
        if (root == null) return null
        val isDedicated = DEDICATED_PDF_VIEWERS.contains(activePkg)
        val isGeneric = GENERIC_FILE_VIEWERS.contains(activePkg) ||
            activePkg.contains("pdf", ignoreCase = true) ||
            activePkg.contains("docs", ignoreCase = true)
        if (!isDedicated && !isGeneric) return null

        val candidateNames = extractVisiblePdfTitles(root, screenHeight, requirePdfExtension = !isDedicated)
        if (candidateNames.isEmpty()) return null

        Log.d(TAG, "Trying local PDF match in $activePkg for candidates=$candidateNames")

        for (raw in candidateNames) {
            findInMediaStoreFiles(context, raw)?.let { return it }
            findInCommonFolders(context, raw)?.let { return it }
        }
        return null
    }

    private fun extractVisiblePdfTitles(
        root: AccessibilityNodeInfo,
        screenHeight: Int,
        requirePdfExtension: Boolean
    ): List<String> {
        data class LabelItem(val text: String, val top: Int)
        val found = mutableListOf<LabelItem>()
        val pdfRegex = Regex("""[A-Za-z0-9_\-\.\s\(\)\[\]]+\.pdf\b""", RegexOption.IGNORE_CASE)
        val pageRegex = Regex("""^\d+\s*(/|of)\s*\d+$""", RegexOption.IGNORE_CASE)
        var sawPdfIndicator = false

        val uiNoise = setOf(
            "drive pdf viewer", "pdf viewer", "google drive", "drive", "search",
            "more options", "navigate up", "open with", "download", "print",
            "share", "find in page", "sign in", "edit", "annotate", "comment",
            "back", "close", "menu", "details"
        )

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 20) return
            val texts = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            val rect = Rect()
            node.getBoundsInScreen(rect)
            for (t in texts) {
                val trimmed = t.trim()
                if (trimmed.isEmpty()) continue
                val low = trimmed.lowercase(Locale.US)
                if (low.endsWith(".pdf") || pageRegex.matches(trimmed) || low.contains("pdf viewer")) {
                    sawPdfIndicator = true
                }
                pdfRegex.findAll(trimmed).forEach { m ->
                    val match = m.value.trim()
                    if (match.length >= 5) found.add(LabelItem(match, rect.top))
                }
                if (rect.top in 0..(screenHeight * 0.16f).toInt() &&
                    trimmed.length in 2..120 &&
                    !uiNoise.contains(low) &&
                    !pageRegex.matches(trimmed)
                ) {
                    found.add(LabelItem(trimmed, rect.top))
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }
        try {
            walk(root, 0)
        } catch (_: Exception) {}

        if (requirePdfExtension && !sawPdfIndicator) {
            return found.filter { it.text.lowercase(Locale.US).endsWith(".pdf") }
                .map { it.text }
                .distinct()
        }

        // Prioritize explicit *.pdf names first, then top toolbar titles
        return found
            .sortedWith(compareByDescending<LabelItem> { it.text.lowercase(Locale.US).endsWith(".pdf") }.thenBy { it.top })
            .map { it.text }
            .distinct()
    }

    private fun findInMediaStoreFiles(context: Context, titleOrFile: String): ActiveMediaItem? {
        val resolver = context.contentResolver
        val uri = MediaStore.Files.getContentUri("external")
        val proj = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        val targetNorm = normalizeName(titleOrFile)
        val sel = "${MediaStore.Files.FileColumns.MIME_TYPE} = ? OR ${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("application/pdf", "%.pdf")

        try {
            resolver.query(uri, proj, sel, args, "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC")
                ?.use { c ->
                    var fuzzyCandidate: ActiveMediaItem? = null
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: continue
                        val size = c.getLong(2)
                        val mime = c.getString(3) ?: "application/pdf"
                        if (size <= 0L) continue

                        val itemUri = ContentUris.withAppendedId(uri, id)
                        if (!isUriReadable(context, itemUri)) continue

                        val nameNorm = normalizeName(name)
                        if (name.equals(titleOrFile, ignoreCase = true) ||
                            nameNorm == targetNorm ||
                            (targetNorm.length >= 4 && nameNorm == targetNorm)
                        ) {
                            return ActiveMediaItem(
                                uriString = itemUri.toString(),
                                name = name,
                                size = size,
                                mimeType = if (mime.contains("pdf", true)) mime else "application/pdf",
                                source = "PDF_MATCH",
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                        if (fuzzyCandidate == null && targetNorm.length >= 4 &&
                            (nameNorm.contains(targetNorm) || targetNorm.contains(nameNorm))
                        ) {
                            fuzzyCandidate = ActiveMediaItem(
                                uriString = itemUri.toString(),
                                name = name,
                                size = size,
                                mimeType = "application/pdf",
                                source = "PDF_MATCH",
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                    }
                    if (fuzzyCandidate != null) return fuzzyCandidate
                }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore.Files PDF query error: ${e.message}")
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun findInCommonFolders(context: Context, titleOrFile: String): ActiveMediaItem? {
        if (!hasAllFilesAccess(context)) return null
        val targetNorm = normalizeName(titleOrFile)
        if (targetNorm.length < 3) return null

        val dirs = mutableListOf<File>()
        try {
            dirs.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
            dirs.add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS))
            val ext = Environment.getExternalStorageDirectory()
            dirs.add(File(ext, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"))
            dirs.add(File(ext, "WhatsApp/Media/WhatsApp Documents"))
            dirs.add(File(ext, "Telegram/Telegram Documents"))
        } catch (_: Exception) {}

        var fuzzyMatch: File? = null
        val stack = ArrayDeque<Pair<File, Int>>()
        dirs.filter { it.exists() && it.isDirectory }.forEach { stack.add(it to 0) }

        var visited = 0
        while (stack.isNotEmpty() && visited < 400) {
            val (dir, depth) = stack.removeFirst()
            val children = dir.listFiles() ?: continue
            for (f in children) {
                visited++
                if (f.isDirectory) {
                    if (depth < 2) stack.add(f to (depth + 1))
                    continue
                }
                if (!f.name.lowercase(Locale.US).endsWith(".pdf") || f.length() <= 0L || !f.canRead()) {
                    continue
                }
                val fileNorm = normalizeName(f.name)
                if (f.name.equals(titleOrFile, ignoreCase = true) || fileNorm == targetNorm) {
                    return fileToActiveItem(context, f)
                }
                if (fuzzyMatch == null && (fileNorm.contains(targetNorm) || targetNorm.contains(fileNorm))) {
                    fuzzyMatch = f
                }
            }
        }
        return fuzzyMatch?.let { fileToActiveItem(context, it) }
    }

    private fun fileToActiveItem(context: Context, file: File): ActiveMediaItem? {
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            ActiveMediaItem(
                uriString = uri.toString(),
                name = file.name,
                size = file.length(),
                mimeType = "application/pdf",
                source = "PDF_MATCH",
                updatedAtMs = System.currentTimeMillis()
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun isUriReadable(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun normalizeName(raw: String): String {
        return raw.lowercase(Locale.US)
            .removeSuffix(".pdf")
            .replace(Regex("[^a-z0-9]+"), "")
    }
}
