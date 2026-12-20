package com.yahea.bot.automation

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Xml
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.utils.FileUtils
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * محرك المعالجة الشاملة لجميع أنواع وأحجام الملفات:
 * 1) ينسخ كل مرفق إلى workspace/uploads/ بالبث (دون OOM) ليكون قابلاً للقراءة والتعديل بأدوات المشروع.
 * 2) يفك ضغط ملفات .zip تلقائياً بأمان (حماية Zip-Slip وZip-Bomb) إلى workspace/uploads_extracted/<name>/.
 * 3) يستخرج نصوص وجداول Office (DOCX / XLSX / PPTX) ومخططات SQLite (DB / SQLITE).
 * 4) يبني فهرساً هيكلياً ذكياً لأي ملف نصي/كود ضخم (> 100KB) فلا ينقطع الرد ولا يتجاوز حد الرموز.
 * 5) يضمن عدم إرسال أي MIME غير مدعوم إلى Gemini inlineData نهائياً (صفر أخطاء HTTP 400).
 */
class FileIngestionEngine(
    private val context: Context,
    private val workspaceRoot: File
) {
    private val uploadsDir: File
        get() = File(workspaceRoot, "uploads").apply { mkdirs() }

    private val extractedRoot: File
        get() = File(workspaceRoot, "uploads_extracted").apply { mkdirs() }

    companion object {
        const val INLINE_SAFE_TEXT_MAX_BYTES = 95L * 1024L
        const val INLINE_SAFE_MEDIA_MAX_BYTES = 4L * 1024L * 1024L
        private const val MAX_UNZIP_ENTRIES = 6000
        private const val MAX_UNZIP_TOTAL_BYTES = 220L * 1024L * 1024L
        private const val COPY_BUF = 64 * 1024

        val GEMINI_SUPPORTED_IMAGE_MIMES = setOf(
            "image/png", "image/jpeg", "image/webp", "image/heic", "image/heif", "image/gif"
        )
        val GEMINI_SUPPORTED_AUDIO_MIMES = setOf(
            "audio/wav", "audio/mp3", "audio/mpeg", "audio/aiff", "audio/aac", "audio/ogg", "audio/flac", "audio/mp4"
        )
        val GEMINI_SUPPORTED_VIDEO_MIMES = setOf(
            "video/mp4", "video/mpeg", "video/mov", "video/quicktime", "video/avi",
            "video/x-flv", "video/mpg", "video/webm", "video/wmv", "video/3gpp"
        )
    }

    sealed class PreparedAttachmentPayload {
        data class TextDescription(val text: String) : PreparedAttachmentPayload()
        data class NativeInline(val mimeType: String, val file: File, val caption: String) : PreparedAttachmentPayload()
        data class NeedsFilesApiUpload(val mimeType: String, val file: File, val fallbackDescription: String) : PreparedAttachmentPayload()
        data class ExistingFileUri(val mimeType: String, val fileUri: String, val caption: String) : PreparedAttachmentPayload()
    }

    /**
     * يجهّز المرفق بأفضل وأضمن صيغة مناسبة لـ Gemini ولأدوات مساحة العمل.
     */
    fun prepareAttachment(
        item: AttachmentItem,
        isRecentTurn: Boolean
    ): PreparedAttachmentPayload {
        val srcFile = File(item.localPath)
        if (!srcFile.exists() || !srcFile.isFile) {
            return PreparedAttachmentPayload.TextDescription("[ملف مرفق غير متوفر محلياً: ${item.displayName}]")
        }

        val workspaceCopy = stageFileToWorkspace(srcFile, item.displayName)
        val wsRelPath = "uploads/${workspaceCopy.name}"
        val ext = item.displayName.substringAfterLast('.', srcFile.extension).lowercase(Locale.US)
        val rawMime = item.mimeType.lowercase(Locale.US).trim()
        val normalizedMime = normalizeMimeForGemini(ext, rawMime)

        // إذا كان الملف مرفوعاً مسبقاً على Gemini Files API وكان من النوع المدعوم أصلياً
        if (!item.geminiFileUri.isNullOrBlank() && isNativeGeminiMime(normalizedMime)) {
            return if (isRecentTurn) {
                PreparedAttachmentPayload.ExistingFileUri(
                    mimeType = normalizedMime,
                    fileUri = item.geminiFileUri,
                    caption = "[مرفق محفوظ في workspace/$wsRelPath | ${item.displayName} (${FileUtils.formatFileSize(srcFile.length())})]"
                )
            } else {
                PreparedAttachmentPayload.TextDescription(
                    "[مرفق سابق: ${item.displayName} (${FileUtils.formatFileSize(srcFile.length())}) — محفوظ في workspace/$wsRelPath]"
                )
            }
        }

        // 1) الصور المدعومة
        if (normalizedMime in GEMINI_SUPPORTED_IMAGE_MIMES) {
            return if (isRecentTurn) {
                PreparedAttachmentPayload.NativeInline(
                    mimeType = normalizedMime,
                    file = srcFile,
                    caption = "[صورة مرفقة: ${item.displayName} | محفوظة في workspace/$wsRelPath]"
                )
            } else {
                PreparedAttachmentPayload.TextDescription(
                    "[صورة سابقة تم تحليلها: ${item.displayName} — محفوظة في workspace/$wsRelPath]"
                )
            }
        }

        // 2) الأرشيفات: ZIP (فك تلقائي آمن + فهرس كامل — ينهي خطأ application/zip تماماً!)
        if (ext == "zip" || rawMime == "application/zip" || rawMime == "application/x-zip-compressed") {
            return PreparedAttachmentPayload.TextDescription(
                buildZipManifestAndAutoExtract(workspaceCopy, item.displayName, wsRelPath, isRecentTurn)
            )
        }
        if (ext in setOf("jar", "apk", "aar")) {
            return PreparedAttachmentPayload.TextDescription(
                buildJarApkSummary(workspaceCopy, item.displayName, wsRelPath)
            )
        }

        // 3) مستندات Office (DOCX / XLSX / PPTX) — استخراج نص وجداول مباشرة بلا أخطاء MIME
        if (ext in setOf("docx", "xlsx", "pptx")) {
            val extracted = extractOfficePreview(workspaceCopy, ext)
            val summary = buildString {
                append("[مستند ${ext.uppercase(Locale.US)}: ${item.displayName} | الحجم: ${FileUtils.formatFileSize(srcFile.length())} | المسار: workspace/$wsRelPath]\n")
                if (isRecentTurn) {
                    append(extracted.take(45_000))
                    append("\n(للاستخراج التفصيلي استخدم أداة parse_document على \"$wsRelPath\")")
                } else {
                    append("(محتوى مستند سابق — محفوظ في workspace/$wsRelPath؛ اقرأه بـ parse_document عند الحاجة.)")
                }
            }.trim()
            return PreparedAttachmentPayload.TextDescription(summary)
        }

        // 4) ملفات PDF (مدعومة أصلياً؛ إن كَبُرت نرفعها عبر Files API أو نعرض فهرساً)
        if (normalizedMime == "application/pdf") {
            val fallback = buildString {
                append("[ملف PDF: ${item.displayName} | الحجم: ${FileUtils.formatFileSize(srcFile.length())} | المسار: workspace/$wsRelPath]\n")
                append("استخدم أداة parse_document(path=\"$wsRelPath\", page_start=1, page_end=3) لقراءة وتصيير صفحاته بصرياً دون انقطاع.")
            }
            if (!isRecentTurn) {
                return PreparedAttachmentPayload.TextDescription(
                    "[ملف PDF سابق: ${item.displayName} (${FileUtils.formatFileSize(srcFile.length())}) — محفوظ في workspace/$wsRelPath]"
                )
            }
            return if (srcFile.length() <= INLINE_SAFE_MEDIA_MAX_BYTES) {
                PreparedAttachmentPayload.NativeInline(normalizedMime, srcFile, fallback)
            } else {
                PreparedAttachmentPayload.NeedsFilesApiUpload(normalizedMime, srcFile, fallback)
            }
        }

        // 5) قواعد بيانات SQLite
        if (ext in setOf("db", "sqlite", "sqlite3") || rawMime.contains("sqlite")) {
            return PreparedAttachmentPayload.TextDescription(
                buildSqliteSummary(workspaceCopy, item.displayName, wsRelPath)
            )
        }

        // 6) ملفات النصوص والكود البرمجي بأي حجم
        if (FileUtils.isTextOrCodeExtension(item.displayName) || rawMime.startsWith("text/") ||
            rawMime == "application/json" || rawMime == "application/xml" || rawMime == "application/javascript" ||
            looksLikeUtf8Text(workspaceCopy)
        ) {
            return PreparedAttachmentPayload.TextDescription(
                buildSmartTextPayload(workspaceCopy, item.displayName, wsRelPath, isRecentTurn)
            )
        }

        // 7) الصوت والفيديو المدعومان
        if (normalizedMime in GEMINI_SUPPORTED_AUDIO_MIMES || normalizedMime in GEMINI_SUPPORTED_VIDEO_MIMES) {
            val fallback = buildString {
                append("[ملف وسائط: ${item.displayName} | النوع: $normalizedMime | الحجم: ${FileUtils.formatFileSize(srcFile.length())} | المسار: workspace/$wsRelPath]\n")
                append("استخدم أداة inspect_media أو media_ocr_tool (FFmpeg/FFprobe في Termux) لتحليله أو قصّه.")
            }
            if (!isRecentTurn) {
                return PreparedAttachmentPayload.TextDescription(
                    "[وسائط سابقة: ${item.displayName} (${FileUtils.formatFileSize(srcFile.length())}) — محفوظة في workspace/$wsRelPath]"
                )
            }
            return if (srcFile.length() <= INLINE_SAFE_MEDIA_MAX_BYTES) {
                PreparedAttachmentPayload.NativeInline(normalizedMime, srcFile, fallback)
            } else {
                PreparedAttachmentPayload.NeedsFilesApiUpload(normalizedMime, srcFile, fallback)
            }
        }

        // 8) أي ملف ثنائي آخر (.rar, .7z, .tar, .gz, .mkv, .exe, .so, .bin...)
        return PreparedAttachmentPayload.TextDescription(
            buildGenericBinaryManifest(workspaceCopy, item.displayName, rawMime, wsRelPath)
        )
    }

    private fun stageFileToWorkspace(srcFile: File, displayName: String): File {
        val safeName = FileUtils.sanitizeFileName(displayName)
        val dest = File(uploadsDir, safeName)
        if (dest.isFile && dest.length() == srcFile.length()) {
            return dest
        }
        return try {
            srcFile.inputStream().use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out, COPY_BUF) }
            }
            dest
        } catch (_: Exception) {
            srcFile
        }
    }

    private fun buildZipManifestAndAutoExtract(
        zipFile: File,
        displayName: String,
        wsRelPath: String,
        isRecentTurn: Boolean
    ): String {
        val folderName = FileUtils.sanitizeFileName(displayName.substringBeforeLast('.')).ifBlank { "archive" }
        val extractDir = File(extractedRoot, folderName)
        val extractedRel = "uploads_extracted/$folderName"
        val entries = mutableListOf<String>()
        var totalEntries = 0
        var totalUncompressed = 0L
        var extractedCount = 0
        var skippedLarge = false

        val shouldExtract = isRecentTurn && !(extractDir.isDirectory && (extractDir.list()?.isNotEmpty() == true))
        val shouldInspectOnly = !shouldExtract

        runCatching {
            if (shouldExtract) extractDir.mkdirs()
            val canonicalBase = extractDir.canonicalPath
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    totalEntries++
                    val cleanEntryName = entry.name.replace('\\', '/')
                    if (entries.size < 180) {
                        val sizeStr = if (entry.size >= 0) " (${FileUtils.formatFileSize(entry.size)})" else ""
                        entries.add(if (entry.isDirectory) "[DIR] $cleanEntryName" else "$cleanEntryName$sizeStr")
                    }

                    if (shouldExtract && totalEntries <= MAX_UNZIP_ENTRIES && totalUncompressed < MAX_UNZIP_TOTAL_BYTES) {
                        val outFile = File(extractDir, cleanEntryName).canonicalFile
                        if (outFile.path.startsWith(canonicalBase)) {
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                val buffer = ByteArray(16 * 1024)
                                var entryBytes = 0L
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        val read = zis.read(buffer)
                                        if (read <= 0) break
                                        entryBytes += read
                                        totalUncompressed += read
                                        if (totalUncompressed > MAX_UNZIP_TOTAL_BYTES) {
                                            skippedLarge = true
                                            break
                                        }
                                        fos.write(buffer, 0, read)
                                    }
                                }
                                extractedCount++
                            }
                        }
                    } else if (shouldExtract && totalEntries > MAX_UNZIP_ENTRIES) {
                        skippedLarge = true
                    }

                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }

        if (shouldInspectOnly && extractDir.isDirectory) {
            extractedCount = extractDir.walkTopDown().filter { it.isFile }.take(MAX_UNZIP_ENTRIES).count()
        }

        return buildString {
            append("[أرشيف ZIP: $displayName | الحجم المضغوط: ${FileUtils.formatFileSize(zipFile.length())}]\n")
            append("• المسار الأصلي: workspace/$wsRelPath\n")
            append("• تم فك الضغط تلقائياً داخل: workspace/$extractedRel/ ($extractedCount ملف${if (skippedLarge) " — تم إيقاف الفك عند حد الحماية" else ""})\n")
            append("• إجمالي المدخلات داخل الأرشيف: $totalEntries\n")
            if (isRecentTurn && entries.isNotEmpty()) {
                append("\n[فهرس الملفات (أول ${entries.size} من $totalEntries)]:\n")
                entries.forEach { append("  $it\n") }
            }
            append("\nتعليمات التعديل الآمن: استخدم `workspace_tree(sub_dir=\"$extractedRel\")` و`workspace_read_file` و`workspace_grep` و`workspace_patch_file` لتعديل أي ملف دون انقطاع الرد.")
            append(" وعند الانتهاء أعد الضغط بأداة `workspace_manage(action=\"zip\", path=\"$extractedRel\", dest_path=\"modified_$displayName\")` وأرسله للمستخدم عبر `workspace_send_file_to_chat(path=\"modified_$displayName\")`.")
        }.trim()
    }

    private fun buildJarApkSummary(file: File, displayName: String, wsRelPath: String): String {
        val entries = mutableListOf<String>()
        var total = 0
        runCatching {
            ZipInputStream(FileInputStream(file)).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    total++
                    if (entries.size < 80) entries.add(e.name)
                    zis.closeEntry()
                    e = zis.nextEntry
                }
            }
        }
        return buildString {
            append("[حزمة ${file.extension.uppercase(Locale.US)}: $displayName | الحجم: ${FileUtils.formatFileSize(file.length())} | المسار: workspace/$wsRelPath]\n")
            append("إجمالي المدخلات: $total\n")
            if (entries.isNotEmpty()) {
                append("أبرز الملفات:\n${entries.joinToString("\n") { "  $it" }}\n")
            }
            append("للفحص أو التفكيك أو التعديل استخدم `parse_document`, `workspace_manage(unzip)`, أو `termux_exec`.")
        }.trim()
    }

    private fun buildSmartTextPayload(
        file: File,
        displayName: String,
        wsRelPath: String,
        isRecentTurn: Boolean
    ): String {
        val size = file.length()
        if (!isRecentTurn) {
            return "[ملف نصي/كود سابق: $displayName (${FileUtils.formatFileSize(size)}) — محفوظ في workspace/$wsRelPath؛ اقرأه بـ workspace_read_file عند الحاجة.]"
        }

        if (size <= INLINE_SAFE_TEXT_MAX_BYTES) {
            val content = FileUtils.readFileTextSafe(file.absolutePath, 100_000)
            val lines = content.lines().size
            return buildString {
                append("[ملف نصي/كود: $displayName | $lines سطر | ${FileUtils.formatFileSize(size)} | المسار: workspace/$wsRelPath]\n")
                append("(ملاحظة: لتعديله استخدم workspace_patch_file على \"$wsRelPath\" بدلاً من إعادة طباعته كاملاً لتجنب أي انقطاع.)\n\n")
                append(content)
            }
        }

        // ملف ضخم (> 95KB): فهرس هيكلي سريع بدون قراءة الملف كاملاً في الذاكرة
        var lineCount = 0
        val head = mutableListOf<String>()
        val tail = ArrayDeque<String>(50)
        val symbols = mutableListOf<String>()
        val symbolRegex = Regex("^\\s*(public |private |internal |protected |export |async )?(class |interface |object |enum |fun |def |function |CREATE TABLE |# |## )")

        runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    lineCount++
                    val cur = line!!
                    if (head.size < 90) head.add("$lineCount: ${cur.take(220)}")
                    if (tail.size >= 40) tail.removeFirst()
                    tail.addLast("$lineCount: ${cur.take(220)}")
                    if (symbols.size < 45 && cur.length < 180 && symbolRegex.containsMatchIn(cur)) {
                        symbols.add("L$lineCount: ${cur.trim().take(120)}")
                    }
                }
            }
        }

        return buildString {
            append("[ملف كبير: $displayName | إجمالي الأسطر: $lineCount | الحجم: ${FileUtils.formatFileSize(size)} | المسار: workspace/$wsRelPath]\n")
            append("بسبب حجم الملف الكبير تم حفظه كاملاً في مساحة العمل وبناء فهرس له هنا لمنع انقطاع الرد:\n")
            if (symbols.isNotEmpty()) {
                append("\n[أبرز الدوال / الفئات / العناوين]:\n${symbols.joinToString("\n")}\n")
            }
            append("\n[أول ${head.size} سطر]:\n${head.joinToString("\n")}\n")
            append("\n[آخر ${tail.size} سطر]:\n${tail.joinToString("\n")}\n")
            append("\nلقراءة أي نطاق: `workspace_read_file(path=\"$wsRelPath\", start_line=..., end_line=...)`، للبحث: `workspace_grep`، وللتعديل الدقيق: `workspace_patch_file`.")
        }.trim()
    }

    private fun buildSqliteSummary(file: File, displayName: String, wsRelPath: String): String {
        val sb = StringBuilder()
        sb.append("[قاعدة بيانات SQLite: $displayName | الحجم: ${FileUtils.formatFileSize(file.length())} | المسار: workspace/$wsRelPath]\n")
        runCatching {
            SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT type, name, sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name LIMIT 60", null).use { c ->
                    while (c.moveToNext()) {
                        sb.append("• [${c.getString(0)}] ${c.getString(1)}: ${c.getString(2)?.replace("\n", " ")?.take(200).orEmpty()}\n")
                    }
                }
            }
        }.onFailure {
            sb.append("تعذر فحص المخطط تلقائياً (${it.message}).")
        }
        sb.append("استخدم أداة `sqlite_query(db_path=\"$wsRelPath\", sql=\"...\")` للاستعلام أو التعديل.")
        return sb.toString().trim()
    }

    private fun buildGenericBinaryManifest(file: File, displayName: String, rawMime: String, wsRelPath: String): String {
        val headerHex = runCatching {
            FileInputStream(file).use { fis ->
                val b = ByteArray(16)
                val n = fis.read(b)
                if (n > 0) b.copyOf(n).joinToString(" ") { "%02X".format(it) } else ""
            }
        }.getOrDefault("")
        val sha = if (file.length() <= 30L * 1024L * 1024L) {
            runCatching {
                val md = MessageDigest.getInstance("SHA-256")
                FileInputStream(file).use { fis ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        md.update(buf, 0, n)
                    }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            }.getOrDefault("")
        } else "(ملف أكبر من 30MB)"

        return buildString {
            append("[ملف ثنائي محفوظ في مساحة العمل: $displayName]\n")
            append("• المسار: workspace/$wsRelPath\n")
            append("• النوع: $rawMime | الحجم: ${FileUtils.formatFileSize(file.length())}\n")
            if (headerHex.isNotBlank()) append("• ترويسة Bytes: $headerHex\n")
            if (sha.isNotBlank()) append("• SHA-256: $sha\n")
            append("ملاحظة: هذه الصيغة غير مدعومة كـ inlineData في Gemini؛ انقل الملف إلى Termux via `termux_transfer` أو افحصه بـ `run_terminal_command` / `run_python` / `parse_document`.")
        }.trim()
    }

    private fun extractOfficePreview(file: File, ext: String): String {
        return when (ext) {
            "docx" -> runCatching {
                ZipInputStream(FileInputStream(file)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (entry.name == "word/document.xml") {
                            val parser = Xml.newPullParser()
                            parser.setInput(zis, "UTF-8")
                            val sb = StringBuilder()
                            var ev = parser.eventType
                            while (ev != XmlPullParser.END_DOCUMENT && sb.length < 45_000) {
                                when (ev) {
                                    XmlPullParser.TEXT -> sb.append(parser.text)
                                    XmlPullParser.END_TAG -> {
                                        if (parser.name == "p" || parser.name == "tr") sb.append('\n')
                                        else if (parser.name == "tc") sb.append(" | ")
                                    }
                                }
                                ev = parser.next()
                            }
                            return sb.toString().replace(Regex("\n{3,}"), "\n\n")
                        }
                        entry = zis.nextEntry
                    }
                }
                "ملف DOCX بدون word/document.xml."
            }.getOrElse { "تعذر استخراج DOCX: ${it.message}" }

            "xlsx" -> runCatching {
                val shared = mutableListOf<String>()
                val sheets = linkedMapOf<String, ByteArray>()
                ZipInputStream(FileInputStream(file)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        when {
                            entry.name == "xl/sharedStrings.xml" -> {
                                val bytes = zis.readBytes()
                                val parser = Xml.newPullParser()
                                parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
                                var inSi = false
                                val cur = StringBuilder()
                                var ev = parser.eventType
                                while (ev != XmlPullParser.END_DOCUMENT) {
                                    when (ev) {
                                        XmlPullParser.START_TAG -> if (parser.name == "si") { inSi = true; cur.clear() }
                                        XmlPullParser.TEXT -> if (inSi) cur.append(parser.text)
                                        XmlPullParser.END_TAG -> if (parser.name == "si") { shared.add(cur.toString()); inSi = false }
                                    }
                                    ev = parser.next()
                                }
                            }
                            entry.name.startsWith("xl/worksheets/sheet") && entry.name.endsWith(".xml") -> {
                                sheets[entry.name] = zis.readBytes()
                            }
                        }
                        entry = zis.nextEntry
                    }
                }
                val sb = StringBuilder()
                sheets.entries.sortedBy { it.key }.take(4).forEach { (name, bytes) ->
                    sb.append("\n=== ${name.substringAfterLast('/')} ===\n")
                    val parser = Xml.newPullParser()
                    parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
                    var ev = parser.eventType
                    var cellType = ""
                    var inVal = false
                    val rowVals = mutableListOf<String>()
                    var rows = 0
                    while (ev != XmlPullParser.END_DOCUMENT && rows < 120) {
                        when (ev) {
                            XmlPullParser.START_TAG -> when (parser.name) {
                                "row" -> rowVals.clear()
                                "c" -> cellType = parser.getAttributeValue(null, "t").orEmpty()
                                "v", "t" -> inVal = true
                            }
                            XmlPullParser.TEXT -> if (inVal) {
                                val raw = parser.text
                                rowVals.add(if (cellType == "s") raw.toIntOrNull()?.let { shared.getOrNull(it) } ?: raw else raw)
                            }
                            XmlPullParser.END_TAG -> {
                                if (parser.name == "v" || parser.name == "t") inVal = false
                                if (parser.name == "row" && rowVals.isNotEmpty()) {
                                    sb.append("| ${rowVals.joinToString(" | ")} |\n")
                                    rows++
                                }
                            }
                        }
                        ev = parser.next()
                    }
                }
                sb.toString()
            }.getOrElse { "تعذر استخراج XLSX: ${it.message}" }

            "pptx" -> runCatching {
                val slides = linkedMapOf<Int, String>()
                ZipInputStream(FileInputStream(file)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (entry.name.startsWith("ppt/slides/slide") && entry.name.endsWith(".xml")) {
                            val num = Regex("slide(\\d+)\\.xml").find(entry.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            val parser = Xml.newPullParser()
                            parser.setInput(ByteArrayInputStream(zis.readBytes()), "UTF-8")
                            val sb = StringBuilder()
                            var ev = parser.eventType
                            while (ev != XmlPullParser.END_DOCUMENT) {
                                when (ev) {
                                    XmlPullParser.TEXT -> sb.append(parser.text)
                                    XmlPullParser.END_TAG -> if (parser.name == "p") sb.append('\n')
                                }
                                ev = parser.next()
                            }
                            slides[num] = sb.toString().trim()
                        }
                        entry = zis.nextEntry
                    }
                }
                slides.entries.sortedBy { it.key }.joinToString("\n\n") { (num, txt) -> "--- شريحة $num ---\n$txt" }
            }.getOrElse { "تعذر استخراج PPTX: ${it.message}" }

            else -> ""
        }
    }

    private fun looksLikeUtf8Text(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val buf = ByteArray(minOf(2048L, file.length()).toInt())
                val n = fis.read(buf)
                if (n <= 0) return false
                var suspicious = 0
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xFF
                    if (b == 0) return false
                    if (b < 0x09 || (b in 0x0E..0x1F && b != 0x1B)) suspicious++
                }
                suspicious.toFloat() / n.toFloat() < 0.05f
            }
        }.getOrDefault(false)
    }

    fun normalizeMimeForGemini(ext: String, rawMime: String): String {
        val m = rawMime.lowercase(Locale.US).trim()
        return when {
            m in GEMINI_SUPPORTED_IMAGE_MIMES -> m
            m in GEMINI_SUPPORTED_AUDIO_MIMES -> m
            m in GEMINI_SUPPORTED_VIDEO_MIMES -> m
            m == "application/pdf" || ext == "pdf" -> "application/pdf"
            ext == "jpg" || ext == "jpeg" -> "image/jpeg"
            ext == "png" -> "image/png"
            ext == "webp" -> "image/webp"
            ext == "gif" -> "image/gif"
            ext == "heic" -> "image/heic"
            ext == "heif" -> "image/heif"
            ext == "mp3" -> "audio/mp3"
            ext == "wav" -> "audio/wav"
            ext == "m4a" || ext == "aac" -> "audio/mp4"
            ext == "ogg" || ext == "opus" -> "audio/ogg"
            ext == "flac" -> "audio/flac"
            ext == "mp4" -> "video/mp4"
            ext == "webm" -> "video/webm"
            ext == "mov" -> "video/quicktime"
            ext == "3gp" -> "video/3gpp"
            ext == "avi" -> "video/avi"
            else -> m.ifBlank { FileUtils.guessMimeType("f.$ext") }
        }
    }

    fun isNativeGeminiMime(mime: String): Boolean {
        val m = mime.lowercase(Locale.US)
        return m == "application/pdf" ||
            m in GEMINI_SUPPORTED_IMAGE_MIMES ||
            m in GEMINI_SUPPORTED_AUDIO_MIMES ||
            m in GEMINI_SUPPORTED_VIDEO_MIMES
    }
}
