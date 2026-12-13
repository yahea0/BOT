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

    fun attachmentsDir(context: Context): File {
        return File(context.filesDir, "attachments").apply { mkdirs() }
    }

    fun copyUriToInternalAttachment(
        context: Context,
        uri: Uri,
        forcedId: String? = null
    ): PendingAttachment? {
        return try {
            val resolver = context.contentResolver
            val detectedMime = resolver.getType(uri) ?: "application/octet-stream"
            var displayName = queryDisplayName(context, uri) ?: "file_${System.currentTimeMillis()}"
            if (!displayName.contains('.')) {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(detectedMime) ?: "bin"
                displayName = "$displayName.$ext"
            }

            val id = forcedId ?: UUID.randomUUID().toString()
            val safeName = displayName.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")

            if (detectedMime.startsWith("image/")) {
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (decoded != null) {
                    // ضغط WEBP_LOSSY يقلل حجم الصورة بنسبة ~35-50% للرفع السريع على الإنترنت الضعيف مع وضوح عالٍ
                    val scaled = scaleBitmapIfNeeded(decoded, 1280)
                    val webpName = safeName.substringBeforeLast('.') + ".webp"
                    val destFile = File(attachmentsDir(context), "${id}_$webpName")
                    FileOutputStream(destFile).use { out ->
                        scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 76, out)
                    }
                    if (scaled !== decoded) decoded.recycle()
                    scaled.recycle()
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

            val destFile = File(attachmentsDir(context), "${id}_$safeName")
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return null

            PendingAttachment(
                id = id,
                localPath = destFile.absolutePath,
                displayName = displayName,
                mimeType = detectedMime,
                sizeBytes = destFile.length(),
                isImage = detectedMime.startsWith("image/"),
                isPreparing = false
            )
        } catch (_: Exception) {
            null
        }
    }

    fun readFileTextSafe(localPath: String, maxChars: Int = 500_000): String {
        return try {
            val f = File(localPath)
            if (f.exists()) f.readText().take(maxChars) else ""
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

    fun saveToDeviceDownloadsOrGallery(context: Context, localPath: String, displayName: String, mimeType: String): Boolean {
        val file = File(localPath)
        if (!file.exists()) return false
        return try {
            val isImage = mimeType.startsWith("image/")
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
                file.inputStream().use { input -> input.copyTo(out) }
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
        val intent = if (shareOnly) {
            Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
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
            else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        }
    }

    fun guessMimeType(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "txt", "log" -> "text/plain"
            "md" -> "text/markdown"
            "json" -> "application/json"
            "csv" -> "text/csv"
            "html", "htm" -> "text/html"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "pdf" -> "application/pdf"
            "kt", "py", "js", "xml" -> "text/plain"
            else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(ext)?.let { ext }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: "application/octet-stream"
        }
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
        return Bitmap.createScaledBitmap(bitmap, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx)
            }
        }
        return null
    }
}
