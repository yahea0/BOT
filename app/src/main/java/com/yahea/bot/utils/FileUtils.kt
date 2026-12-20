package com.yahea.bot.utils

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.yahea.bot.data.PendingAttachment
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

object FileUtils {

    private const val COPY_BUFFER_BYTES = 64 * 1024

    fun attachmentsDir(context: Context): File {
        return File(context.filesDir, "attachments").apply { mkdirs() }
    }

    fun memoryVaultDir(context: Context): File {
        return File(context.filesDir, "memory_vault").apply { mkdirs() }
    }

    fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_").trim('_')
        return cleaned.ifBlank { "file_${System.currentTimeMillis()}" }
    }

    fun copyUriToInternalAttachment(
        context: Context,
        uri: Uri,
        forcedId: String? = null,
        targetDir: File = attachmentsDir(context),
        maxImageDim: Int = 1280
    ): PendingAttachment? {
        return try {
            val resolver = context.contentResolver
            var displayName = queryDisplayName(context, uri)
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "file_${System.currentTimeMillis()}"
            val rawMime = resolver.getType(uri)?.lowercase(Locale.US)?.trim().orEmpty()
            val guessedFromName = guessMimeType(displayName)
            var detectedMime = when {
                rawMime.isBlank() || rawMime == "application/octet-stream" -> guessedFromName
                else -> rawMime
            }

            if (!displayName.contains('.') && detectedMime != "application/octet-stream") {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(detectedMime) ?: "bin"
                displayName = "$displayName.$ext"
            }

            val id = forcedId ?: UUID.randomUUID().toString()
            val safeName = sanitizeFileName(displayName)
            targetDir.mkdirs()

            if (detectedMime.startsWith("image/") && !detectedMime.contains("svg")) {
                val decoded = decodeSampledBitmapFromUri(context, uri, maxImageDim)
                if (decoded != null) {
                    val webpName = safeName.substringBeforeLast('.') + ".webp"
                    val destFile = File(targetDir, "${id}_$webpName")
                    FileOutputStream(destFile).use { out ->
                        decoded.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, out)
                    }
                    decoded.recycle()
                    return PendingAttachment(
                        id = id,
                        localPath = destFile.absolutePath,
                        displayName = displayName,
                        mimeType = "image/webp",
                        sizeBytes = destFile.length(),
                        isImage = true,
                        isPreparing = false
                    )
                }
            }

            val destFile = File(targetDir, "${id}_$safeName")
            val input = resolver.openInputStream(uri) ?: return null
            input.use { src ->
                FileOutputStream(destFile).use { out ->
                    src.copyTo(out, COPY_BUFFER_BYTES)
                }
            }

            // إعادة ضبط MIME بناءً على الاسم الفعلي إن كان النظام أعطى octet-stream
            if (detectedMime == "application/octet-stream") {
                detectedMime = guessMimeType(destFile.name)
            }

            PendingAttachment(
                id = id,
                localPath = destFile.absolutePath,
                displayName = displayName,
                mimeType = detectedMime,
                sizeBytes = destFile.length(),
                isImage = detectedMime.startsWith("image/") && !detectedMime.contains("svg"),
                isPreparing = false
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * فك تشفير صور الكاميرا الضخمة (50MP+) دون استنزاف الذاكرة أو حدوث OOM
     */
    private fun decodeSampledBitmapFromUri(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        return try {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } ?: return null

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while ((bounds.outWidth / sample) > maxDim * 2 || (bounds.outHeight / sample) > maxDim * 2) {
                sample *= 2
            }

            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            } ?: return null

            val scaled = scaleBitmapIfNeeded(decoded, maxDim)
            if (scaled !== decoded) decoded.recycle()
            scaled
        } catch (_: Exception) {
            null
        }
    }

    fun copyFileToMemoryVault(context: Context, srcFile: File, displayName: String, mimeType: String): PendingAttachment? {
        if (!srcFile.isFile) return null
        return try {
            val id = UUID.randomUUID().toString()
            val safeName = sanitizeFileName(displayName)
            val dest = File(memoryVaultDir(context), "${id}_$safeName")
            srcFile.inputStream().use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }
            val effectiveMime = if (mimeType.isBlank() || mimeType == "application/octet-stream") {
                guessMimeType(displayName)
            } else mimeType
            PendingAttachment(
                id = id,
                localPath = dest.absolutePath,
                displayName = displayName,
                mimeType = effectiveMime,
                sizeBytes = dest.length(),
                isImage = effectiveMime.startsWith("image/") && !effectiveMime.contains("svg"),
                isPreparing = false
            )
        } catch (_: Exception) {
            null
        }
    }

    fun readFileTextSafe(localPath: String, maxChars: Int = 500_000): String {
        return try {
            val f = File(localPath)
            if (!f.exists() || !f.isFile) return ""
            f.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                val sb = StringBuilder()
                while (sb.length < maxChars) {
                    val read = reader.read(buf)
                    if (read <= 0) break
                    val take = minOf(read, maxChars - sb.length)
                    sb.append(buf, 0, take)
                }
                sb.toString()
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun createCameraTempFileAndUri(context: Context): Pair<File, Uri> {
        val file = File(attachmentsDir(context), "cam_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return file to uri
    }

    fun createPdfFromText(context: Context, title: String, bodyText: String, targetFile: File): File {
        val doc = PdfDocument()
        val pageWidth = 595
        val pageHeight = 842
        val margin = 44f
        val maxLineWidth = pageWidth - margin * 2

        val titlePaint = Paint().apply {
            color = Color.BLACK
            textSize = 18f
            isFakeBoldText = true
            isAntiAlias = true
        }
        val bodyPaint = Paint().apply {
            color = Color.DKGRAY
            textSize = 12f
            isAntiAlias = true
        }

        val wrappedLines = mutableListOf<String>()
        for (rawLine in bodyText.split("\n")) {
            if (rawLine.isEmpty()) {
                wrappedLines.add("")
                continue
            }
            var current = ""
            for (word in rawLine.split(" ")) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (bodyPaint.measureText(candidate) <= maxLineWidth) {
                    current = candidate
                } else {
                    if (current.isNotEmpty()) wrappedLines.add(current)
                    current = word
                }
            }
            if (current.isNotEmpty()) wrappedLines.add(current)
        }

        var lineIdx = 0
        var pageNum = 1
        while (lineIdx < wrappedLines.size || pageNum == 1) {
            val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create()
            val page = doc.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            var y = margin + 20f
            if (pageNum == 1 && title.isNotBlank()) {
                canvas.drawText(title, margin, y, titlePaint)
                y += 28f
            }

            while (lineIdx < wrappedLines.size && y < pageHeight - margin) {
                canvas.drawText(wrappedLines[lineIdx], margin, y, bodyPaint)
                y += 18f
                lineIdx++
            }
            doc.finishPage(page)
            pageNum++
            if (lineIdx >= wrappedLines.size) break
        }

        targetFile.parentFile?.mkdirs()
        FileOutputStream(targetFile).use { doc.writeTo(it) }
        doc.close()
        return targetFile
    }

    fun saveBitmapToGallery(context: Context, bitmap: Bitmap, fileName: String): Boolean {
        return try {
            val safe = sanitizeFileName(fileName).let { if (it.endsWith(".png", true)) it else "$it.png" }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safe)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/MonolithBot")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: return false
            true
        } catch (_: Exception) {
            false
        }
    }

    fun saveToDeviceDownloadsOrGallery(context: Context, localPath: String, displayName: String, mimeType: String): Boolean {
        val file = File(localPath)
        if (!file.exists()) return false
        return try {
            val isImage = mimeType.startsWith("image/") && !mimeType.contains("svg")
            val collection = if (isImage) {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    if (isImage) "${Environment.DIRECTORY_PICTURES}/MonolithBot" else "${Environment.DIRECTORY_DOWNLOADS}/MonolithBot"
                )
            }
            val uri = context.contentResolver.insert(collection, values) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER_BYTES) }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openOrShareFile(context: Context, localPath: String, mimeType: String, shareOnly: Boolean = false) {
        val file = File(localPath)
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val safeMime = mimeType.ifBlank { guessMimeType(file.name) }
        val intent = if (shareOnly) {
            Intent(Intent.ACTION_SEND).apply {
                type = safeMime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, safeMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val chooser = Intent.createChooser(intent, if (shareOnly) "مشاركة الملف" else "فتح الملف").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun formatDateTime(timestampMs: Long): String {
        val sdf = SimpleDateFormat("hh:mm a • yyyy/MM/dd", Locale("ar"))
        return sdf.format(Date(timestampMs))
    }

    fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun guessMimeType(filename: String): String {
        val lower = filename.lowercase(Locale.US)
        val ext = lower.substringAfterLast('.', "")
        val known = when {
            lower.endsWith(".tar.gz") || ext == "tgz" -> "application/gzip"
            ext == "txt" || ext == "log" || ext == "ini" || ext == "cfg" || ext == "conf" || ext == "env" -> "text/plain"
            ext == "md" || ext == "markdown" -> "text/markdown"
            ext == "json" || ext == "jsonl" -> "application/json"
            ext == "csv" -> "text/csv"
            ext == "tsv" -> "text/tab-separated-values"
            ext == "html" || ext == "htm" -> "text/html"
            ext == "css" || ext == "scss" || ext == "sass" || ext == "less" -> "text/css"
            ext == "xml" || ext == "gradle" || ext == "pro" || ext == "toml" || ext == "yaml" || ext == "yml" || ext == "properties" -> "text/plain"
            ext == "kt" || ext == "kts" || ext == "java" || ext == "py" || ext == "js" || ext == "mjs" || ext == "cjs" ||
                ext == "ts" || ext == "tsx" || ext == "jsx" || ext == "c" || ext == "cpp" || ext == "cc" || ext == "h" ||
                ext == "hpp" || ext == "rs" || ext == "go" || ext == "php" || ext == "rb" || ext == "swift" ||
                ext == "dart" || ext == "sh" || ext == "bash" || ext == "zsh" || ext == "bat" || ext == "ps1" || ext == "sql" -> "text/plain"
            ext == "svg" -> "image/svg+xml"
            ext == "png" -> "image/png"
            ext == "jpg" || ext == "jpeg" -> "image/jpeg"
            ext == "webp" -> "image/webp"
            ext == "gif" -> "image/gif"
            ext == "heic" -> "image/heic"
            ext == "heif" -> "image/heif"
            ext == "bmp" -> "image/bmp"
            ext == "pdf" -> "application/pdf"
            ext == "zip" -> "application/zip"
            ext == "jar" -> "application/java-archive"
            ext == "apk" -> "application/vnd.android.package-archive"
            ext == "7z" -> "application/x-7z-compressed"
            ext == "rar" -> "application/vnd.rar"
            ext == "tar" -> "application/x-tar"
            ext == "gz" -> "application/gzip"
            ext == "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            ext == "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            ext == "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            ext == "db" || ext == "sqlite" || ext == "sqlite3" -> "application/x-sqlite3"
            ext == "mp3" -> "audio/mp3"
            ext == "wav" -> "audio/wav"
            ext == "m4a" || ext == "aac" -> "audio/mp4"
            ext == "ogg" || ext == "opus" -> "audio/ogg"
            ext == "flac" -> "audio/flac"
            ext == "amr" -> "audio/amr"
            ext == "mp4" -> "video/mp4"
            ext == "webm" -> "video/webm"
            ext == "mov" -> "video/quicktime"
            ext == "avi" -> "video/avi"
            ext == "mkv" -> "video/x-matroska"
            ext == "3gp" -> "video/3gpp"
            else -> null
        }
        return known
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    fun isTextOrCodeExtension(filename: String): Boolean {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.US)
        return ext in setOf(
            "txt", "log", "md", "markdown", "json", "jsonl", "csv", "tsv", "xml", "html", "htm",
            "css", "scss", "sass", "less", "js", "mjs", "cjs", "ts", "tsx", "jsx", "py", "pyw",
            "kt", "kts", "java", "gradle", "pro", "properties", "toml", "yaml", "yml", "ini",
            "cfg", "conf", "env", "sql", "sh", "bash", "zsh", "bat", "ps1", "c", "cc", "cpp",
            "h", "hpp", "cs", "go", "rs", "rb", "php", "swift", "dart", "r", "lua", "svg", "gitignore",
            "dockerfile", "makefile"
        ) || filename.equals("Dockerfile", true) || filename.equals("Makefile", true) || filename.equals("README", true)
    }

    fun isHtmlAttachment(item: AttachmentItemLike): Boolean {
        return item.name.endsWith(".html", ignoreCase = true) ||
            item.name.endsWith(".htm", ignoreCase = true) ||
            item.mime.equals("text/html", ignoreCase = true)
    }

    data class AttachmentItemLike(val name: String, val mime: String)

    private fun scaleBitmapIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= maxDim && h <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / maxOf(w, h).toFloat()
        return Bitmap.createScaledBitmap(
            bitmap,
            (w * ratio).toInt().coerceAtLeast(1),
            (h * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        }.getOrNull()
    }
}
