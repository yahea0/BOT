package com.yahea.bot.automation

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class WorkspaceToolExecutor(
    private val context: Context,
    private val json: Json,
    private val okHttp: OkHttpClient
) {
    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun workspaceDir(): File = File(context.filesDir, "workspace").apply { mkdirs() }
    fun toolsDir(): File = File(context.filesDir, "tools").apply { mkdirs() }
    private fun vcsDir(): File = File(workspaceDir(), ".monolith_vcs").apply { mkdirs() }

    private fun jarContainsDex(file: File): Boolean {
        if (!file.isFile || file.length() < 100L) return false
        return runCatching {
            ZipFile(file).use { zf ->
                zf.entries().asSequence().any { it.name.endsWith(".dex", ignoreCase = true) }
            }
        }.getOrDefault(false)
    }

    private fun hasValidWasmMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 1024L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val h = ByteArray(4)
                fis.read(h) == 4 &&
                    h[0] == 0x00.toByte() &&
                    h[1] == 0x61.toByte() &&
                    h[2] == 0x73.toByte() &&
                    h[3] == 0x6d.toByte()
            }
        }.getOrDefault(false)
    }

    fun safeResolve(relativePath: String): File? {
        val base = workspaceDir().canonicalFile
        val clean = relativePath.trim().trimStart('/')
        if (clean.isEmpty()) return base
        val candidate = File(base, clean).canonicalFile
        return if (candidate.path.startsWith(base.path)) candidate else null
    }

    fun resolveReadableExternalOrWorkspace(rawPath: String): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("/")) {
            val f = File(trimmed).canonicalFile
            val allowedRoots = listOf(
                workspaceDir().canonicalPath,
                context.filesDir.canonicalPath,
                "/sdcard",
                "/storage/emulated/0"
            )
            if (allowedRoots.any { f.path.startsWith(it) } && f.exists()) {
                return f
            }
        }
        return safeResolve(trimmed)
    }

    fun patchFile(
        relativePath: String,
        edits: List<Pair<String, String>>,
        startLine: Int?,
        endLine: Int?,
        replacement: String?
    ): Pair<Boolean, String> {
        val target = safeResolve(relativePath) ?: return false to "مسار ملف غير مسموح."
        if (!target.exists() || !target.isFile) {
            return false to "الملف غير موجود: $relativePath"
        }

        return try {
            val originalText = target.readText()
            saveAutoBackup(relativePath, originalText)

            var updatedText = originalText.replace("\r\n", "\n")
            val appliedSummaries = mutableListOf<String>()

            if (edits.isNotEmpty()) {
                for ((idx, pair) in edits.withIndex()) {
                    val oldBlock = pair.first.replace("\r\n", "\n")
                    val newBlock = pair.second.replace("\r\n", "\n")
                    if (oldBlock.isEmpty()) {
                        return false to "التعديل رقم ${idx + 1} يحتوي على old_text فارغ."
                    }

                    val occurrences = countOccurrences(updatedText, oldBlock)
                    when {
                        occurrences == 1 -> {
                            updatedText = updatedText.replaceFirst(oldBlock, newBlock)
                            appliedSummaries.add("✓ تعديل #${idx + 1}: استبدال دقيق (${oldBlock.lines().size} أسطر -> ${newBlock.lines().size} أسطر)")
                        }
                        occurrences > 1 -> {
                            return false to "التعديل رقم ${idx + 1} تكرر $occurrences مرات في $relativePath. أضف سطراً أو سطرين قبل وبعد المقطع في old_text ليكون فريداً."
                        }
                        else -> {
                            val fuzzyPatched = replaceLineTrimmedUnique(updatedText, oldBlock, newBlock)
                            if (fuzzyPatched != null) {
                                updatedText = fuzzyPatched
                                appliedSummaries.add("✓ تعديل #${idx + 1}: استبدال متطابق مع تسامح المسافات")
                            } else {
                                return false to "لم يتم العثور على المقطع المطلوب في التعديل #${idx + 1} داخل $relativePath. اقرأ الأسطر أولاً عبر workspace_read_file."
                            }
                        }
                    }
                }
            } else if (startLine != null && endLine != null && replacement != null) {
                val lines = updatedText.lines().toMutableList()
                val s = (startLine - 1).coerceIn(0, lines.size)
                val e = endLine.coerceIn(s, lines.size)
                val repLines = replacement.replace("\r\n", "\n").lines()
                val resultLines = lines.subList(0, s) + repLines + lines.subList(e, lines.size)
                updatedText = resultLines.joinToString("\n")
                appliedSummaries.add("✓ استبدال الأسطر $startLine..$endLine (${e - s} أسطر -> ${repLines.size} أسطر)")
            } else {
                return false to "يرجى تمرير edits أو (start_line, end_line, replacement)."
            }

            target.writeText(updatedText)
            val newLineCount = updatedText.lines().size
            true to "تم تعديل $relativePath بنجاح (إجمالي الأسطر الآن: $newLineCount):\n${appliedSummaries.joinToString("\n")}"
        } catch (e: Exception) {
            false to "فشل تعديل الملف: ${e.message}"
        }
    }

    private fun countOccurrences(haystack: String, needle: String): Int {
        var count = 0
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }

    private fun replaceLineTrimmedUnique(source: String, oldBlock: String, newBlock: String): String? {
        val srcLines = source.lines()
        val targetLines = oldBlock.lines().map { it.trim() }
        if (targetLines.isEmpty() || srcLines.size < targetLines.size) return null

        val matchStarts = mutableListOf<Int>()
        for (i in 0..(srcLines.size - targetLines.size)) {
            var allMatch = true
            for (j in targetLines.indices) {
                if (srcLines[i + j].trim() != targetLines[j]) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) matchStarts.add(i)
        }
        if (matchStarts.size != 1) return null

        val pos = matchStarts[0]
        val newLines = srcLines.subList(0, pos) + newBlock.lines() + srcLines.subList(pos + targetLines.size, srcLines.size)
        return newLines.joinToString("\n")
    }

    private fun saveAutoBackup(relativePath: String, content: String) {
        runCatching {
            val backupDir = File(vcsDir(), "auto_backups").apply { mkdirs() }
            val safe = relativePath.replace("/", "__").replace("\\", "__")
            File(backupDir, "${System.currentTimeMillis()}_$safe").writeText(content)
            val allBackups = backupDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
            allBackups.drop(40).forEach { it.delete() }
        }
    }

    fun grepWorkspace(
        pattern: String,
        subDir: String = "",
        fileGlob: String = "",
        caseSensitive: Boolean = false,
        contextLines: Int = 1,
        maxResults: Int = 80
    ): Pair<Boolean, String> {
        if (pattern.isBlank()) return false to "نمط البحث فارغ."
        val rootDir = safeResolve(subDir) ?: return false to "مسار البحث غير صالح."
        if (!rootDir.exists()) return false to "المسار غير موجود: $subDir"

        val regex = try {
            val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            Regex(pattern, opts)
        } catch (_: Exception) {
            val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            Regex(Regex.escape(pattern), opts)
        }

        val globRegex = fileGlob.trim().takeIf { it.isNotEmpty() }?.let { globToRegex(it) }
        val base = workspaceDir().canonicalFile
        val matches = mutableListOf<String>()
        var filesScanned = 0
        val ctx = contextLines.coerceIn(0, 4)
        val cap = maxResults.coerceIn(1, 200)

        rootDir.walkTopDown().onEnter { dir ->
            val name = dir.name
            name != ".monolith_vcs" && name != ".git" && name != "node_modules" && name != "build"
        }.forEach { file ->
            if (matches.size >= cap) return@forEach
            if (!file.isFile || file.length() > 2 * 1024 * 1024) return@forEach
            val rel = file.relativeTo(base).path
            if (globRegex != null && !globRegex.matches(rel) && !globRegex.matches(file.name)) return@forEach
            if (isLikelyBinary(file)) return@forEach

            filesScanned++
            val lines = runCatching { file.readLines() }.getOrNull() ?: return@forEach
            for (i in lines.indices) {
                if (matches.size >= cap) break
                if (regex.containsMatchIn(lines[i])) {
                    if (ctx == 0) {
                        matches.add("$rel:${i + 1}: ${lines[i].take(260)}")
                    } else {
                        val from = (i - ctx).coerceAtLeast(0)
                        val to = (i + ctx).coerceAtMost(lines.lastIndex)
                        val block = (from..to).joinToString("\n") { ln ->
                            val marker = if (ln == i) ">" else " "
                            "$rel:${ln + 1}:$marker ${lines[ln].take(240)}"
                        }
                        matches.add(block)
                    }
                }
            }
        }

        return if (matches.isEmpty()) {
            true to "تم فحص $filesScanned ملف — لا توجد نتائج مطابقة لـ \"$pattern\"."
        } else {
            true to "تم العثور على ${matches.size} تطابق (تم فحص $filesScanned ملف):\n\n${matches.joinToString("\n---\n")}"
        }
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        for (ch in glob) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append(".")
                '.', '(', ')', '+', '|', '^', '$', '@', '%' -> sb.append("\\").append(ch)
                else -> sb.append(ch)
            }
        }
        sb.append("$")
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }

    private fun isLikelyBinary(file: File): Boolean {
        val ext = file.extension.lowercase()
        if (ext in setOf("png", "jpg", "jpeg", "webp", "gif", "pdf", "zip", "jar", "dex", "wasm", "mp3", "mp4", "mkv", "so", "db", "sqlite")) {
            return true
        }
        return try {
            FileInputStream(file).use { fis ->
                val buf = ByteArray(512)
                val n = fis.read(buf)
                for (i in 0 until n) {
                    if (buf[i].toInt() == 0) return true
                }
            }
            false
        } catch (_: Exception) {
            true
        }
    }

    fun getWorkspaceTree(subDir: String = "", maxDepth: Int = 5): Pair<Boolean, String> {
        val startDir = safeResolve(subDir) ?: return false to "مسار غير صالح."
        if (!startDir.exists()) return false to "المسار غير موجود."

        val sb = StringBuilder()
        var entriesCount = 0
        val depthLimit = maxDepth.coerceIn(1, 10)

        fun walk(dir: File, prefix: String, depth: Int) {
            if (depth > depthLimit || entriesCount >= 260) return
            val children = dir.listFiles()
                ?.filter { it.name != ".monolith_vcs" }
                ?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                ?: return

            children.forEachIndexed { idx, child ->
                if (entriesCount >= 260) return
                entriesCount++
                val isLast = idx == children.lastIndex
                val branch = if (isLast) "└── " else "├── "
                val nextPrefix = prefix + if (isLast) "    " else "│   "
                if (child.isDirectory) {
                    sb.append("$prefix$branch${child.name}/\n")
                    walk(child, nextPrefix, depth + 1)
                } else {
                    val info = if (!isLikelyBinary(child) && child.length() < 512_000) {
                        val lines = runCatching { child.readLines().size }.getOrNull()
                        if (lines != null) "${child.length()} B, ${lines}L" else "${child.length()} B"
                    } else {
                        "${child.length()} B"
                    }
                    sb.append("$prefix$branch${child.name} ($info)\n")
                }
            }
        }

        sb.append("${if (subDir.isBlank()) "workspace" else subDir}/\n")
        walk(startDir, "", 1)
        if (entriesCount >= 260) sb.append("... (تم الاقتصار على أول 260 عنصراً)\n")
        return true to sb.toString().trim()
    }

    fun manageWorkspaceFiles(action: String, path: String, destPath: String = ""): Pair<Boolean, String> {
        val src = safeResolve(path) ?: return false to "المسار غير مسموح: $path"
        return when (action.lowercase().trim()) {
            "mkdir" -> {
                src.mkdirs()
                true to "تم إنشاء المجلد: $path"
            }
            "delete" -> {
                if (src == workspaceDir().canonicalFile) return false to "لا يمكن حذف جذر مساحة العمل."
                if (!src.exists()) return false to "غير موجود: $path"
                val ok = src.deleteRecursively()
                ok to if (ok) "تم حذف $path" else "فشل حذف $path"
            }
            "move", "rename" -> {
                val dst = safeResolve(destPath) ?: return false to "مسار الوجهة غير مسموح: $destPath"
                if (!src.exists()) return false to "المصدر غير موجود: $path"
                dst.parentFile?.mkdirs()
                if (src.renameTo(dst)) {
                    true to "تم النقل من $path إلى $destPath"
                } else {
                    src.copyRecursively(dst, overwrite = true)
                    src.deleteRecursively()
                    true to "تم النسخ والحذف من $path إلى $destPath"
                }
            }
            "copy" -> {
                val dst = safeResolve(destPath) ?: return false to "مسار الوجهة غير مسموح: $destPath"
                if (!src.exists()) return false to "المصدر غير موجود: $path"
                dst.parentFile?.mkdirs()
                src.copyRecursively(dst, overwrite = true)
                true to "تم النسخ من $path إلى $destPath"
            }
            "zip" -> {
                if (!src.exists()) return false to "المصدر غير موجود: $path"
                val outName = destPath.ifBlank { "${path.trimEnd('/')}.zip" }
                val dst = safeResolve(outName) ?: return false to "وجهة zip غير مسموحة."
                dst.parentFile?.mkdirs()
                ZipOutputStream(FileOutputStream(dst)).use { zos ->
                    if (src.isFile) {
                        zos.putNextEntry(ZipEntry(src.name))
                        src.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    } else {
                        src.walkTopDown().filter { it.isFile && !it.absolutePath.contains("/.monolith_vcs/") }.forEach { f ->
                            val rel = f.relativeTo(src).path
                            zos.putNextEntry(ZipEntry(rel))
                            f.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                    }
                }
                true to "تم الضغط بنجاح: $outName (${dst.length()} B)"
            }
            "unzip" -> {
                if (!src.exists() || !src.isFile) return false to "ملف الأرشيف غير موجود: $path"
                val targetDir = if (destPath.isBlank()) workspaceDir().canonicalFile else (safeResolve(destPath) ?: return false to "وجهة غير صالحة")
                targetDir.mkdirs()
                val canonicalTarget = targetDir.canonicalPath
                var count = 0
                ZipInputStream(FileInputStream(src)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val outFile = File(targetDir, entry.name).canonicalFile
                        if (!outFile.path.startsWith(canonicalTarget)) {
                            return false to "تم حظر مسار غير آمن داخل الأرشيف: ${entry.name}"
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                            count++
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                true to "تم فك ضغط $count ملف بنجاح في ${destPath.ifBlank { "workspace/" }}"
            }
            else -> false to "إجراء غير مدعوم: $action (المتاح: mkdir, delete, move, rename, copy, zip, unzip)"
        }
    }

    fun snapshotVersionControl(action: String, message: String = "", snapshotId: String = ""): Pair<Boolean, String> {
        val snapsRoot = File(vcsDir(), "snapshots").apply { mkdirs() }
        val base = workspaceDir().canonicalFile

        fun currentWorkspaceFiles(): Map<String, File> {
            return base.walkTopDown()
                .filter { f ->
                    f.isFile &&
                        !f.absolutePath.contains("/.monolith_vcs/") &&
                        !f.absolutePath.contains("/.monolith_logs/") &&
                        f.length() <= 2 * 1024 * 1024
                }
                .associateBy { it.relativeTo(base).path }
        }

        fun latestSnapshotDir(): File? {
            return snapsRoot.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
        }

        return when (action.lowercase().trim()) {
            "commit" -> {
                val id = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val snapDir = File(snapsRoot, id).apply { mkdirs() }
                val filesDir = File(snapDir, "files").apply { mkdirs() }
                val current = currentWorkspaceFiles()
                current.forEach { (rel, file) ->
                    val dest = File(filesDir, rel)
                    dest.parentFile?.mkdirs()
                    file.copyTo(dest, overwrite = true)
                }
                val meta = buildJsonObject {
                    put("id", id)
                    put("message", message.ifBlank { "Snapshot $id" })
                    put("fileCount", current.size)
                    put("timestampMs", System.currentTimeMillis())
                }
                File(snapDir, "meta.json").writeText(meta.toString())
                true to "تم حفظ لقطة المشروع (Snapshot): $id (${current.size} ملف) — الرسالة: ${message.ifBlank { "Snapshot $id" }}"
            }

            "log" -> {
                val list = snapsRoot.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name } ?: emptyList()
                if (list.isEmpty()) return true to "لا توجد لقطات محفوظة بعد."
                val out = list.take(20).joinToString("\n") { dir ->
                    val metaText = runCatching { File(dir, "meta.json").readText() }.getOrDefault("{}")
                    val obj = runCatching { json.parseToJsonElement(metaText).jsonObject }.getOrNull()
                    val msg = obj?.get("message")?.jsonPrimitive?.content ?: ""
                    val cnt = obj?.get("fileCount")?.jsonPrimitive?.content ?: "?"
                    "• ${dir.name} ($cnt ملف) — $msg"
                }
                true to "سجل اللقطات المحفوظة:\n$out"
            }

            "status", "diff" -> {
                val snap = if (snapshotId.isNotBlank()) File(snapsRoot, snapshotId) else latestSnapshotDir()
                if (snap == null || !snap.exists()) {
                    return true to "لا توجد لقطة مرجعية بعد. استخدم action='commit' لإنشاء أول لقطة."
                }
                val snapFilesRoot = File(snap, "files")
                val oldFiles = snapFilesRoot.walkTopDown().filter { it.isFile }.associateBy { it.relativeTo(snapFilesRoot).path }
                val curFiles = currentWorkspaceFiles()

                val added = curFiles.keys - oldFiles.keys
                val deleted = oldFiles.keys - curFiles.keys
                val modified = curFiles.keys.intersect(oldFiles.keys).filter { rel ->
                    curFiles[rel]?.readBytes()?.contentEquals(oldFiles[rel]?.readBytes()) == false
                }

                val sb = StringBuilder("المقارنة مع اللقطة ${snap.name}:\n")
                sb.append("+ مضاف: ${added.size} | ~ معدّل: ${modified.size} | - محذوف: ${deleted.size}\n")
                if (added.isNotEmpty()) sb.append("مضافة:\n${added.take(20).joinToString("\n") { "  + $it" }}\n")
                if (deleted.isNotEmpty()) sb.append("محذوفة:\n${deleted.take(20).joinToString("\n") { "  - $it" }}\n")

                if (action.equals("diff", true)) {
                    for (rel in modified.take(10)) {
                        val oldF = oldFiles[rel]!!
                        val newF = curFiles[rel]!!
                        if (!isLikelyBinary(newF)) {
                            sb.append("\n--- a/$rel\n+++ b/$rel\n")
                            sb.append(computeSimpleLineDiff(oldF.readLines(), newF.readLines()))
                        } else {
                            sb.append("\n~ ملف ثنائي معدّل: $rel\n")
                        }
                    }
                } else if (modified.isNotEmpty()) {
                    sb.append("معدّلة:\n${modified.take(20).joinToString("\n") { "  ~ $it" }}\n")
                }
                true to sb.toString().trim()
            }

            "restore" -> {
                val snap = if (snapshotId.isNotBlank()) File(snapsRoot, snapshotId) else latestSnapshotDir()
                if (snap == null || !snap.exists()) return false to "اللقطة غير موجودة."
                val filesRoot = File(snap, "files")
                if (message.isNotBlank()) {
                    val one = File(filesRoot, message.trimStart('/'))
                    val dst = safeResolve(message) ?: return false to "مسار غير مسموح."
                    if (!one.exists()) return false to "الملف غير موجود داخل اللقطة: $message"
                    dst.parentFile?.mkdirs()
                    one.copyTo(dst, overwrite = true)
                    return true to "تم استعادة الملف $message من اللقطة ${snap.name}"
                }
                var restored = 0
                filesRoot.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(filesRoot).path
                    val dst = File(base, rel)
                    dst.parentFile?.mkdirs()
                    f.copyTo(dst, overwrite = true)
                    restored++
                }
                true to "تم استعادة $restored ملف من اللقطة ${snap.name}."
            }

            else -> false to "إجراء غير مدعوم: $action (المتاح: commit, status, diff, log, restore)"
        }
    }

    private fun computeSimpleLineDiff(oldLines: List<String>, newLines: List<String>): String {
        val sb = StringBuilder()
        val max = maxOf(oldLines.size, newLines.size)
        var shown = 0
        for (i in 0 until max) {
            val o = oldLines.getOrNull(i)
            val n = newLines.getOrNull(i)
            if (o != n) {
                if (o != null) sb.append("-L${i + 1}: ${o.take(180)}\n")
                if (n != null) sb.append("+L${i + 1}: ${n.take(180)}\n")
                shown++
                if (shown >= 50) {
                    sb.append("... (باقي الفروقات مختصرة)\n")
                    break
                }
            }
        }
        return sb.toString()
    }

    fun querySqlite(dbPath: String, sql: String): Pair<Boolean, String> {
        val dbFile = safeResolve(dbPath) ?: return false to "مسار قاعدة البيانات غير مسموح: $dbPath"
        if (sql.isBlank()) return false to "استعلام SQL فارغ."
        dbFile.parentFile?.mkdirs()

        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            val statements = splitSqlStatements(sql)
            if (statements.isEmpty()) return false to "لم يتم العثور على جمل SQL صالحة."

            val results = mutableListOf<String>()
            for (stmt in statements) {
                val trimmed = stmt.trim()
                val upper = trimmed.uppercase(Locale.US)
                val isQuery = upper.startsWith("SELECT") ||
                    upper.startsWith("PRAGMA") ||
                    upper.startsWith("WITH") ||
                    upper.startsWith("EXPLAIN")

                if (isQuery) {
                    db.rawQuery(trimmed, null).use { cursor ->
                        val cols = cursor.columnNames
                        val sb = StringBuilder()
                        sb.append("| ${cols.joinToString(" | ")} |\n")
                        sb.append("| ${cols.joinToString(" | ") { "---" }} |\n")
                        var rowCount = 0
                        while (cursor.moveToNext() && rowCount < 150) {
                            val vals = cols.indices.map { i ->
                                when (cursor.getType(i)) {
                                    android.database.Cursor.FIELD_TYPE_NULL -> "NULL"
                                    android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i).toString()
                                    android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).toString()
                                    android.database.Cursor.FIELD_TYPE_BLOB -> "<BLOB ${cursor.getBlob(i).size}B>"
                                    else -> (cursor.getString(i) ?: "").replace("\n", " ").take(120)
                                }
                            }
                            sb.append("| ${vals.joinToString(" | ")} |\n")
                            rowCount++
                        }
                        if (cursor.count > 150) {
                            sb.append("... (عرض 150 من إجمالي ${cursor.count} صف)\n")
                        } else if (rowCount == 0) {
                            sb.append("(0 صفوف)\n")
                        }
                        results.add(sb.toString().trim())
                    }
                } else {
                    db.execSQL(trimmed)
                    results.add("✓ نُفّذ بنجاح: ${trimmed.take(80)}")
                }
            }
            true to results.joinToString("\n\n").take(26_000)
        } catch (e: Exception) {
            false to "خطأ SQLite: ${e.message}"
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun splitSqlStatements(sql: String): List<String> {
        val list = mutableListOf<String>()
        val sb = StringBuilder()
        var inSingle = false
        var inDouble = false
        var i = 0
        while (i < sql.length) {
            val ch = sql[i]
            if (ch == '\'' && !inDouble) {
                inSingle = !inSingle
            } else if (ch == '"' && !inSingle) {
                inDouble = !inDouble
            } else if (ch == ';' && !inSingle && !inDouble) {
                val s = sb.toString().trim()
                if (s.isNotEmpty()) list.add(s)
                sb.clear()
                i++
                continue
            }
            sb.append(ch)
            i++
        }
        val rem = sb.toString().trim()
        if (rem.isNotEmpty()) list.add(rem)
        return list
    }

    fun queryJson(targetOrRaw: String, expression: String): Pair<Boolean, String> {
        return try {
            val rawText = if (!targetOrRaw.trimStart().startsWith("{") && !targetOrRaw.trimStart().startsWith("[")) {
                val f = resolveReadableExternalOrWorkspace(targetOrRaw)
                if (f != null && f.isFile) f.readText() else targetOrRaw
            } else {
                targetOrRaw
            }

            val root = json.parseToJsonElement(rawText)
            val expr = expression.trim()

            if (expr.isEmpty() || expr == "." || expr == "pretty") {
                return true to prettyJson.encodeToString(JsonElement.serializer(), root).take(26_000)
            }
            if (expr == "validate") {
                val info = when (root) {
                    is JsonObject -> "JSON Object صالح (${root.size} مفاتيح رئيسية)"
                    is JsonArray -> "JSON Array صالح (${root.size} عناصر)"
                    else -> "JSON Primitive صالح"
                }
                return true to info
            }

            val current = navigateJsonPath(root, expr)
                ?: return false to "المسار غير موجود داخل JSON: $expr"

            val formatted = when (current) {
                is JsonPrimitive -> current.content
                else -> prettyJson.encodeToString(JsonElement.serializer(), current)
            }
            true to formatted.take(26_000)
        } catch (e: Exception) {
            false to "خطأ JSON: ${e.message}"
        }
    }

    private fun navigateJsonPath(root: JsonElement, expr: String): JsonElement? {
        if (expr == "keys") {
            return when (root) {
                is JsonObject -> JsonArray(root.keys.map { JsonPrimitive(it) })
                is JsonArray -> JsonPrimitive("Array size=${root.size}")
                else -> root
            }
        }
        if (expr == "length") {
            return when (root) {
                is JsonObject -> JsonPrimitive(root.size)
                is JsonArray -> JsonPrimitive(root.size)
                is JsonPrimitive -> JsonPrimitive(root.content.length)
            }
        }

        val tokens = mutableListOf<String>()
        val rem = expr.trimStart('.')
        val regex = Regex("([^.\\[\\]]+)|\\[(\\d+|\\*)\\]")
        for (m in regex.findAll(rem)) {
            val k = m.groupValues[1].ifEmpty { m.groupValues[2] }
            tokens.add(k)
        }

        var cur: JsonElement = root
        for (tok in tokens) {
            if (tok == "keys") {
                return if (cur is JsonObject) JsonArray(cur.keys.map { JsonPrimitive(it) }) else null
            }
            if (tok == "length") {
                return when (cur) {
                    is JsonObject -> JsonPrimitive(cur.size)
                    is JsonArray -> JsonPrimitive(cur.size)
                    is JsonPrimitive -> JsonPrimitive(cur.content.length)
                }
            }
            cur = when (cur) {
                is JsonObject -> cur[tok] ?: return null
                is JsonArray -> {
                    val idx = tok.toIntOrNull() ?: return null
                    if (idx in cur.indices) cur[idx] else return null
                }
                else -> return null
            }
        }
        return cur
    }

    fun parseDocument(
        rawPath: String,
        pageStart: Int = 1,
        pageEnd: Int = 3,
        renderPdfPages: Boolean = true
    ): Triple<Boolean, String, List<Pair<String, String>>> {
        val file = resolveReadableExternalOrWorkspace(rawPath)
            ?: return Triple(false, "الملف غير موجود أو غير مسموح بالوصول إليه: $rawPath", emptyList())
        if (!file.isFile) return Triple(false, "المسار ليس ملفاً: $rawPath", emptyList())

        return when (file.extension.lowercase()) {
            "pdf" -> parsePdfDocument(file, pageStart, pageEnd, renderPdfPages)
            "docx" -> Triple(true, parseDocxFile(file), emptyList())
            "xlsx" -> Triple(true, parseXlsxFile(file), emptyList())
            "pptx" -> Triple(true, parsePptxFile(file), emptyList())
            "zip", "apk", "jar" -> Triple(true, listZipEntries(file), emptyList())
            else -> {
                val txt = runCatching { file.readLines() }.getOrNull()
                    ?: return Triple(false, "تعذر قراءة الملف كنص.", emptyList())
                val slice = txt.take(400).mapIndexed { i, l -> "${i + 1}: $l" }.joinToString("\n")
                Triple(true, "إجمالي الأسطر: ${txt.size}\n$slice".take(28_000), emptyList())
            }
        }
    }

    private fun parsePdfDocument(
        file: File,
        pageStart: Int,
        pageEnd: Int,
        renderPdfPages: Boolean
    ): Triple<Boolean, String, List<Pair<String, String>>> {
        val renderedImages = mutableListOf<Pair<String, String>>()
        val sb = StringBuilder()

        var totalPages: Int
        if (renderPdfPages) {
            runCatching {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { renderer ->
                        totalPages = renderer.pageCount
                        sb.append("ملف PDF: ${file.name} | إجمالي الصفحات: $totalPages\n")
                        val from = (pageStart - 1).coerceIn(0, (totalPages - 1).coerceAtLeast(0))
                        val to = (pageEnd - 1).coerceIn(from, (from + 2).coerceAtMost((totalPages - 1).coerceAtLeast(0)))

                        if (totalPages > 0) {
                            for (pageIdx in from..to) {
                                renderer.openPage(pageIdx).use { page ->
                                    val targetW = 1080
                                    val targetH = ((targetW.toFloat() / page.width.coerceAtLeast(1)) * page.height)
                                        .toInt().coerceIn(300, 1800)
                                    val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                                    val out = ByteArrayOutputStream()
                                    bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 68, out)
                                    bmp.recycle()
                                    val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                    renderedImages.add("image/webp" to b64)
                                    sb.append("• تم تصيير الصفحة ${pageIdx + 1} للرؤية البصرية الدقيقة.\n")
                                }
                            }
                        }
                    }
                }
            }.onFailure { err ->
                sb.append("تنبيه PdfRenderer: ${err.message}\n")
            }
        }

        val extractedText = extractBasicPdfStreamText(file)
        if (extractedText.isNotBlank()) {
            sb.append("\n[النص المستخرج من التدفقات]:\n${extractedText.take(18_000)}")
        } else if (renderedImages.isNotEmpty()) {
            sb.append("\n(صفحات PDF مرفقة كصور عالية الوضوح في هذه الخطوة لقراءتها بصرياً بالكامل.)")
        }

        return Triple(true, sb.toString().trim(), renderedImages)
    }

    private fun extractBasicPdfStreamText(file: File): String {
        return runCatching {
            val bytes = file.readBytes()
            val latin = String(bytes, Charsets.ISO_8859_1)
            val sb = StringBuilder()
            val streamRegex = Regex("stream\\r?\\n([\\s\\S]*?)\\r?\\nendstream")
            for (m in streamRegex.findAll(latin).take(60)) {
                val rawStream = m.groupValues[1].toByteArray(Charsets.ISO_8859_1)
                val decoded = try {
                    InflaterInputStream(ByteArrayInputStream(rawStream)).bufferedReader(Charsets.UTF_8).readText()
                } catch (_: Exception) {
                    String(rawStream, Charsets.UTF_8)
                }
                val tjRegex = Regex("\\(([^()]{1,300})\\)\\s*Tj")
                for (tj in tjRegex.findAll(decoded)) {
                    val clean = tj.groupValues[1].replace("\\(", "(").replace("\\)", ")").replace("\\n", " ")
                    if (clean.any { it.isLetterOrDigit() }) sb.append(clean).append(' ')
                }
                if (sb.length > 18_000) break
            }
            sb.toString().replace(Regex("\\s+"), " ").trim()
        }.getOrDefault("")
    }

    private fun parseDocxFile(file: File): String {
        return runCatching {
            ZipInputStream(FileInputStream(file)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (entry.name == "word/document.xml") {
                        val parser = Xml.newPullParser()
                        parser.setInput(zis, "UTF-8")
                        val sb = StringBuilder()
                        var event = parser.eventType
                        while (event != XmlPullParser.END_DOCUMENT) {
                            when (event) {
                                XmlPullParser.TEXT -> sb.append(parser.text)
                                XmlPullParser.END_TAG -> {
                                    if (parser.name == "p" || parser.name == "tr") sb.append("\n")
                                    else if (parser.name == "tc") sb.append(" | ")
                                }
                            }
                            event = parser.next()
                        }
                        return "محتوى DOCX (${file.name}):\n${sb.toString().replace(Regex("\n{3,}"), "\n\n").take(26_000)}"
                    }
                    entry = zis.nextEntry
                }
            }
            "لم يُعثر على word/document.xml داخل ملف DOCX."
        }.getOrElse { "خطأ في قراءة DOCX: ${it.message}" }
    }

    private fun parseXlsxFile(file: File): String {
        return runCatching {
            val sharedStrings = mutableListOf<String>()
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
                                    XmlPullParser.START_TAG -> if (parser.name == "si") {
                                        inSi = true
                                        cur.clear()
                                    }
                                    XmlPullParser.TEXT -> if (inSi) cur.append(parser.text)
                                    XmlPullParser.END_TAG -> if (parser.name == "si") {
                                        sharedStrings.add(cur.toString())
                                        inSi = false
                                    }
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

            if (sheets.isEmpty()) return "لا توجد أوراق عمل داخل ملف XLSX."

            val out = StringBuilder("محتوى XLSX (${file.name}):\n")
            sheets.entries.sortedBy { it.key }.take(5).forEach { (name, bytes) ->
                out.append("\n=== الورقة: ${name.substringAfterLast('/')} ===\n")
                val parser = Xml.newPullParser()
                parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
                var ev = parser.eventType
                var cellType = ""
                var inVal = false
                val rowVals = mutableListOf<String>()
                var rowCount = 0
                while (ev != XmlPullParser.END_DOCUMENT && rowCount < 160) {
                    when (ev) {
                        XmlPullParser.START_TAG -> {
                            when (parser.name) {
                                "row" -> rowVals.clear()
                                "c" -> cellType = parser.getAttributeValue(null, "t").orEmpty()
                                "v", "t" -> inVal = true
                            }
                        }
                        XmlPullParser.TEXT -> {
                            if (inVal) {
                                val rawVal = parser.text
                                val decoded = if (cellType == "s") {
                                    rawVal.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: rawVal
                                } else rawVal
                                rowVals.add(decoded.replace("\n", " "))
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (parser.name == "v" || parser.name == "t") inVal = false
                            if (parser.name == "row" && rowVals.isNotEmpty()) {
                                out.append("| ${rowVals.joinToString(" | ")} |\n")
                                rowCount++
                            }
                        }
                    }
                    ev = parser.next()
                }
            }
            out.toString().take(26_000)
        }.getOrElse { "خطأ في قراءة XLSX: ${it.message}" }
    }

    private fun parsePptxFile(file: File): String {
        return runCatching {
            val slides = linkedMapOf<Int, String>()
            ZipInputStream(FileInputStream(file)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (entry.name.startsWith("ppt/slides/slide") && entry.name.endsWith(".xml")) {
                        val num = Regex("slide(\\d+)\\.xml").find(entry.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        val bytes = zis.readBytes()
                        val parser = Xml.newPullParser()
                        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
                        val sb = StringBuilder()
                        var ev = parser.eventType
                        while (ev != XmlPullParser.END_DOCUMENT) {
                            when (ev) {
                                XmlPullParser.TEXT -> sb.append(parser.text)
                                XmlPullParser.END_TAG -> if (parser.name == "p") sb.append("\n")
                            }
                            ev = parser.next()
                        }
                        slides[num] = sb.toString().trim()
                    }
                    entry = zis.nextEntry
                }
            }
            if (slides.isEmpty()) return "لم يتم العثور على شرائح في PPTX."
            slides.entries.sortedBy { it.key }.joinToString("\n\n") { (num, text) ->
                "--- الشريحة $num ---\n$text"
            }.take(26_000)
        }.getOrElse { "خطأ في قراءة PPTX: ${it.message}" }
    }

    private fun listZipEntries(file: File): String {
        return runCatching {
            val items = mutableListOf<String>()
            ZipInputStream(FileInputStream(file)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null && items.size < 200) {
                    items.add("${if (entry.isDirectory) "[DIR]" else "${entry.size} B"}  ${entry.name}")
                    entry = zis.nextEntry
                }
            }
            "محتويات الأرشيف ${file.name} (${items.size} مدخل):\n${items.joinToString("\n")}"
        }.getOrElse { "خطأ في فحص الأرشيف: ${it.message}" }
    }

    suspend fun githubApiAction(
        action: String,
        owner: String = "",
        repo: String = "",
        path: String = "",
        query: String = "",
        ref: String = "",
        content: String = "",
        commitMessage: String = "",
        token: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("monolith_prefs", Context.MODE_PRIVATE)
        val effectiveToken = token.ifBlank { prefs.getString("github_pat_token", "").orEmpty() }
        if (token.isNotBlank()) {
            prefs.edit().putString("github_pat_token", token.trim()).apply()
        }

        fun reqBuilder(url: String): Request.Builder {
            return Request.Builder()
                .url(url)
                .addHeader("Accept", "application/vnd.github+json")
                .addHeader("User-Agent", "MonolithBot/2.0")
                .apply {
                    if (effectiveToken.isNotBlank()) addHeader("Authorization", "Bearer $effectiveToken")
                }
        }

        try {
            when (action.lowercase().trim()) {
                "search_repos" -> {
                    val q = URLEncoder.encode(query, "UTF-8")
                    val req = reqBuilder("https://api.github.com/search/repositories?q=$q&per_page=10").get().build()
                    okHttp.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@withContext false to "GitHub HTTP ${resp.code}: ${body.take(400)}"
                        val items = json.parseToJsonElement(body).jsonObject["items"]?.jsonArray ?: JsonArray(emptyList())
                        val out = items.joinToString("\n\n") { el ->
                            val o = el.jsonObject
                            val full = o["full_name"]?.jsonPrimitive?.content.orEmpty()
                            val stars = o["stargazers_count"]?.jsonPrimitive?.content ?: "0"
                            val desc = o["description"]?.jsonPrimitive?.content.orEmpty()
                            val html = o["html_url"]?.jsonPrimitive?.content.orEmpty()
                            "• $full (★ $stars)\n  $desc\n  $html"
                        }
                        true to out.ifEmpty { "لا توجد مستودعات مطابقة." }
                    }
                }

                "get_repo" -> {
                    val req = reqBuilder("https://api.github.com/repos/$owner/$repo").get().build()
                    okHttp.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@withContext false to "GitHub HTTP ${resp.code}"
                        val o = json.parseToJsonElement(body).jsonObject
                        true to buildString {
                            append("المستودع: ${o["full_name"]?.jsonPrimitive?.content}\n")
                            append("الوصف: ${o["description"]?.jsonPrimitive?.content}\n")
                            append("الفرع الافتراضي: ${o["default_branch"]?.jsonPrimitive?.content}\n")
                            append("اللغة: ${o["language"]?.jsonPrimitive?.content} | ★ ${o["stargazers_count"]?.jsonPrimitive?.content}\n")
                            append("الرابط: ${o["html_url"]?.jsonPrimitive?.content}")
                        }
                    }
                }

                "list_tree" -> {
                    val branch = ref.ifBlank { "HEAD" }
                    val req = reqBuilder("https://api.github.com/repos/$owner/$repo/git/trees/$branch?recursive=1").get().build()
                    okHttp.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@withContext false to "GitHub HTTP ${resp.code}: ${body.take(300)}"
                        val tree = json.parseToJsonElement(body).jsonObject["tree"]?.jsonArray ?: JsonArray(emptyList())
                        val list = tree.take(250).joinToString("\n") {
                            val o = it.jsonObject
                            val t = o["type"]?.jsonPrimitive?.content
                            val p = o["path"]?.jsonPrimitive?.content
                            val sz = o["size"]?.jsonPrimitive?.content ?: ""
                            if (t == "tree") "[DIR] $p/" else "$p ($sz B)"
                        }
                        true to "إجمالي العناصر: ${tree.size}\n$list"
                    }
                }

                "read_file" -> {
                    val qRef = if (ref.isNotBlank()) "?ref=${URLEncoder.encode(ref, "UTF-8")}" else ""
                    val req = reqBuilder("https://api.github.com/repos/$owner/$repo/contents/${path.trimStart('/')}$qRef").get().build()
                    okHttp.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@withContext false to "GitHub HTTP ${resp.code}"
                        val o = json.parseToJsonElement(body).jsonObject
                        val b64 = o["content"]?.jsonPrimitive?.content?.replace("\n", "")
                            ?: return@withContext false to "المسار مجلد أو لا يحتوي محتوى نصي مباشر."
                        val decoded = String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                        true to decoded.take(28_000)
                    }
                }

                "clone_to_workspace" -> {
                    val branchPart = if (ref.isNotBlank()) "/$ref" else ""
                    val zipUrl = "https://api.github.com/repos/$owner/$repo/zipball$branchPart"
                    val req = reqBuilder(zipUrl).get().build()
                    okHttp.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext false to "فشل تنزيل المستودع: HTTP ${resp.code}"
                        val destFolder = safeResolve(path.ifBlank { repo }) ?: return@withContext false to "مسار غير صالح."
                        destFolder.mkdirs()
                        val canonicalDest = destFolder.canonicalPath
                        var count = 0
                        resp.body?.byteStream()?.let { stream ->
                            ZipInputStream(stream).use { zis ->
                                var entry = zis.nextEntry
                                while (entry != null) {
                                    val stripped = entry.name.substringAfter('/', "")
                                    if (stripped.isNotBlank()) {
                                        val outFile = File(destFolder, stripped).canonicalFile
                                        if (outFile.path.startsWith(canonicalDest)) {
                                            if (entry.isDirectory) {
                                                outFile.mkdirs()
                                            } else {
                                                outFile.parentFile?.mkdirs()
                                                FileOutputStream(outFile).use { zis.copyTo(it) }
                                                count++
                                            }
                                        }
                                    }
                                    zis.closeEntry()
                                    entry = zis.nextEntry
                                }
                            }
                        }
                        true to "تم استنساخ $owner/$repo ($count ملف) داخل workspace/${path.ifBlank { repo }}/"
                    }
                }

                "list_commits" -> {
                    val req = reqBuilder("https://api.github.com/repos/$owner/$repo/commits?per_page=12").get().build()
                    okHttp.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@withContext false to "GitHub HTTP ${resp.code}"
                        val arr = json.parseToJsonElement(body).jsonArray
                        val out = arr.joinToString("\n") { el ->
                            val o = el.jsonObject
                            val sha = o["sha"]?.jsonPrimitive?.content?.take(7) ?: ""
                            val msg = o["commit"]?.jsonObject?.get("message")?.jsonPrimitive?.content?.lines()?.firstOrNull().orEmpty()
                            "• [$sha] $msg"
                        }
                        true to out
                    }
                }

                "list_issues" -> {
                    val req = reqBuilder("https://api.github.com/repos/$owner/$repo/issues?state=open&per_page=15").get().build()
                    okHttp.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@withContext false to "GitHub HTTP ${resp.code}"
                        val arr = json.parseToJsonElement(body).jsonArray
                        val out = arr.joinToString("\n") { el ->
                            val o = el.jsonObject
                            "#${o["number"]?.jsonPrimitive?.content} ${o["title"]?.jsonPrimitive?.content}"
                        }
                        true to out.ifEmpty { "لا توجد Issues مفتوحة." }
                    }
                }

                "create_or_update_file" -> {
                    if (effectiveToken.isBlank()) return@withContext false to "يتطلب تعديل المستودع تمرير GitHub Token (PAT)."
                    val cleanPath = path.trimStart('/')
                    var existingSha: String? = null
                    val checkReq = reqBuilder("https://api.github.com/repos/$owner/$repo/contents/$cleanPath").get().build()
                    okHttp.newCall(checkReq).execute().use { r ->
                        if (r.isSuccessful) {
                            existingSha = json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["sha"]?.jsonPrimitive?.content
                        }
                    }
                    val payload = buildJsonObject {
                        put("message", commitMessage.ifBlank { "Update $cleanPath via Monolith BOT" })
                        put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                        if (existingSha != null) put("sha", existingSha!!)
                        if (ref.isNotBlank()) put("branch", ref)
                    }
                    val putReq = reqBuilder("https://api.github.com/repos/$owner/$repo/contents/$cleanPath")
                        .put(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    okHttp.newCall(putReq).execute().use { resp ->
                        if (resp.isSuccessful) true to "تم رفع وتحديث $cleanPath في $owner/$repo بنجاح."
                        else false to "فشل التحديث: HTTP ${resp.code} — ${resp.body?.string()?.take(300)}"
                    }
                }

                else -> false to "إجراء GitHub غير معروف: $action"
            }
        } catch (e: Exception) {
            false to "خطأ GitHub API: ${e.message}"
        }
    }

    suspend fun setupAndInspectToolchain(action: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val runtimeDir = File(toolsDir(), "runtime").apply { mkdirs() }
        val tsLibsDir = File(runtimeDir, "ts_libs").apply { mkdirs() }
        val esbuildDir = File(runtimeDir, "esbuild").apply { mkdirs() }
        val libDir = File(toolsDir(), "lib").apply { mkdirs() }
        val dexDir = File(toolsDir(), "dex").apply { mkdirs() }
        val pyodideDir = File(runtimeDir, "pyodide").apply { mkdirs() }
        val tsFile = File(runtimeDir, "typescript.js")
        val ecjFile = File(dexDir, "ecj.jar")
        val dxFile = File(dexDir, "dx.jar")
        val androidJarFile = File(libDir, "android.jar")
        val esbuildJs = File(esbuildDir, "browser.min.js")
        val esbuildWasm = File(esbuildDir, "esbuild.wasm")

        fun installTypescript(): Pair<Boolean, String> {
            val r = downloadToFileWithMirrors(
                listOf(
                    "https://cdn.jsdelivr.net/npm/typescript@5.6.3/lib/typescript.js",
                    "https://unpkg.com/typescript@5.6.3/lib/typescript.js"
                ),
                tsFile
            )
            if (r.isFailure) return false to "فشل تنزيل TypeScript: ${r.exceptionOrNull()?.message}"

            // تنزيل lib.es5, lib.dom, lib.dom.iterable, lib.es2022.full وكل المراجع التابعة لها تلقائياً (BFS)
            val queue = ArrayDeque<String>()
            val visited = mutableSetOf<String>()
            listOf("lib.es5.d.ts", "lib.dom.d.ts", "lib.dom.iterable.d.ts", "lib.es2022.full.d.ts").forEach {
                queue.addLast(it)
            }
            val refRegex = Regex("""///\s*<reference\s+lib="([^"]+)"\s*/>""")
            var downloadedOk = 0
            while (queue.isNotEmpty() && visited.size < 85) {
                val libName = queue.removeFirst()
                if (!visited.add(libName)) continue
                val libDest = File(tsLibsDir, libName)
                val ready = if (!libDest.exists() || libDest.length() < 120) {
                    val lr = downloadToFileWithMirrors(
                        listOf(
                            "https://cdn.jsdelivr.net/npm/typescript@5.6.3/lib/$libName",
                            "https://unpkg.com/typescript@5.6.3/lib/$libName"
                        ),
                        libDest
                    )
                    lr.isSuccess
                } else {
                    true
                }
                if (ready) {
                    downloadedOk++
                    runCatching {
                        val content = libDest.readText()
                        refRegex.findAll(content).forEach { m ->
                            val refFile = "lib.${m.groupValues[1].trim()}.d.ts"
                            if (refFile !in visited) queue.addLast(refFile)
                        }
                    }
                }
            }
            return true to "تم تثبيت TypeScript 5.6.3 (${tsFile.length() / 1024} KB) + كامل مكتبات ES2022 & DOM ($downloadedOk ملف .d.ts) ✓"
        }

        fun installEsbuildWasm(): Pair<Boolean, String> {
            val r1 = downloadToFileWithMirrors(
                listOf(
                    "https://cdn.jsdelivr.net/npm/esbuild-wasm@0.28.2/lib/browser.min.js",
                    "https://unpkg.com/esbuild-wasm@0.28.2/lib/browser.min.js"
                ),
                esbuildJs
            )
            if (r1.isFailure) return false to "فشل تنزيل esbuild browser.min.js: ${r1.exceptionOrNull()?.message}"
            val r2 = downloadToFileWithMirrors(
                listOf(
                    "https://cdn.jsdelivr.net/npm/esbuild-wasm@0.28.2/esbuild.wasm",
                    "https://unpkg.com/esbuild-wasm@0.28.2/esbuild.wasm"
                ),
                esbuildWasm
            )
            if (r2.isFailure || !hasValidWasmMagic(esbuildWasm)) {
                return false to "فشل تنزيل أو التحقق من esbuild.wasm: ${r2.exceptionOrNull()?.message ?: "ترويسة WASM غير صالحة"}"
            }
            return true to "تم تثبيت محزّم esbuild-wasm 0.28.2 محلياً (${esbuildWasm.length() / (1024 * 1024)} MB) ✓"
        }

        fun installAndroidJar(): Pair<Boolean, String> {
            val r = downloadToFileWithMirrors(
                listOf(
                    "https://raw.githubusercontent.com/Sable/android-platforms/master/android-33/android.jar"
                ),
                androidJarFile
            )
            return if (r.isSuccess && androidJarFile.length() > 5_000_000L) {
                true to "تم تثبيت android.jar (API 33 — ${androidJarFile.length() / (1024 * 1024)} MB) في tools/lib/android.jar ✓"
            } else {
                false to "فشل تنزيل android.jar: ${r.exceptionOrNull()?.message ?: "ملف غير مكتمل"}"
            }
        }

        fun installEcj(): Pair<Boolean, String> {
            val r = downloadToFileWithMirrors(
                listOf(
                    "https://repo1.maven.org/maven2/org/eclipse/jdt/ecj/3.38.0/ecj-3.38.0.jar",
                    "https://maven-central.storage-download.googleapis.com/maven2/org/eclipse/jdt/ecj/3.38.0/ecj-3.38.0.jar"
                ),
                ecjFile
            )
            if (r.isFailure) return false to "فشل تنزيل ecj.jar: ${r.exceptionOrNull()?.message}"
            return if (jarContainsDex(ecjFile)) {
                true to "تم تثبيت ecj.jar (DEX صالح ✓)"
            } else {
                false to "تنبيه صادق: تم تنزيل ecj.jar (${ecjFile.length() / 1024} KB) لكنه يحتوي بايتكود JVM (.class) وليس classes.dex، لذا dalvikvm على Android 13 لا يشغّله مباشرة. استخدم Termux عبر termux_setup_tools(suite='android_build') لبناء Java وAPK بأداء أصلي كامل!"
            }
        }

        fun installDx(): Pair<Boolean, String> {
            val r = downloadToFileWithMirrors(
                listOf(
                    "https://repo1.maven.org/maven2/com/google/android/tools/dx/1.7/dx-1.7.jar",
                    "https://maven-central.storage-download.googleapis.com/maven2/com/google/android/tools/dx/1.7/dx-1.7.jar"
                ),
                dxFile
            )
            if (r.isFailure) return false to "فشل تنزيل dx.jar: ${r.exceptionOrNull()?.message}"
            return if (jarContainsDex(dxFile)) {
                true to "تم تثبيت dx.jar (DEX صالح ✓)"
            } else {
                false to "تنبيه صادق: dx.jar يحتوي بايتكود JVM (.class) وليس classes.dex. استخدم Termux (d8/dx) عبر termux_setup_tools(suite='android_build') لترجمة وبناء وتوقيع APK كاملة."
            }
        }

        fun installPyodide(): Pair<Boolean, String> {
            val base = "https://cdn.jsdelivr.net/pyodide/v0.27.5/full"
            val coreFiles = listOf("pyodide.js", "pyodide.asm.js", "pyodide.asm.wasm", "python_stdlib.zip", "pyodide-lock.json")
            for (name in coreFiles) {
                val out = File(pyodideDir, name)
                val valid = out.exists() && out.length() > 500 &&
                    (name != "pyodide.asm.wasm" || hasValidWasmMagic(out))
                if (!valid) {
                    val r = downloadToFileWithMirrors(listOf("$base/$name"), out)
                    if (r.isFailure) {
                        return false to "فشل تنزيل $name: ${r.exceptionOrNull()?.message}"
                    }
                }
            }
            val wasmOk = hasValidWasmMagic(File(pyodideDir, "pyodide.asm.wasm"))
            return wasmOk to if (wasmOk) {
                "تم تثبيت والتحقق من نواة Python 3 (Pyodide v0.27.5 + ترويسة WASM سليمة) ✓"
            } else {
                "فشل التحقق من ترويسة pyodide.asm.wasm."
            }
        }

        when (action.lowercase().trim()) {
            "inspect" -> {
                val tsLibFiles = tsLibsDir.listFiles()?.filter { it.name.endsWith(".d.ts") }.orEmpty()
                val hasDom = tsLibFiles.any { it.name.equals("lib.dom.d.ts", true) }
                val hasEs2022 = tsLibFiles.any { it.name.contains("es2022", true) }
                val pyCoreOk = File(pyodideDir, "pyodide.js").isFile &&
                    File(pyodideDir, "pyodide.asm.js").isFile &&
                    hasValidWasmMagic(File(pyodideDir, "pyodide.asm.wasm")) &&
                    File(pyodideDir, "python_stdlib.zip").isFile &&
                    File(pyodideDir, "pyodide-lock.json").isFile
                val esbuildOk = esbuildJs.isFile && hasValidWasmMagic(esbuildWasm)
                val ecjDexOk = jarContainsDex(ecjFile)
                val dxDexOk = jarContainsDex(dxFile)
                val androidJarOk = androidJarFile.isFile && androidJarFile.length() > 5_000_000L

                true to buildString {
                    append("=== الفحص الفعلي الصادق للترسانة المدمجة ===\n")
                    append("• المعمارية: ${Build.SUPPORTED_ABIS.joinToString(", ")}\n")
                    append("• Python 3 (Pyodide v0.27.5 WASM): ${if (pyCoreOk) "مثبت ومتحقق من WASM ✓" else "تلقائي من CDN — اضغط تنزيل Pyodide للعمل بلا إنترنت"}\n")
                    append("• TypeScript 5.6.3 (tsc): ${if (tsFile.exists()) "مثبت ✓ (${tsFile.length() / 1024} KB)" else "تلقائي من CDN"} | مكتبات lib: ${tsLibFiles.size} (DOM=${if (hasDom) "✓" else "✕"}, ES2022=${if (hasEs2022) "✓" else "✕"})\n")
                    append("• محزّم esbuild-wasm (0.28.2): ${if (esbuildOk) "مثبت محلياً ✓" else "تلقائي من CDN — يُنصح بتنزيله للسرعة"}\n")
                    append("• android.jar (API 33): ${if (androidJarOk) "مثبت محلياً ✓ (${androidJarFile.length() / (1024 * 1024)} MB)" else "غير مثبت محلياً"}\n")
                    append("• ecj.jar (dalvikvm DEX): ${if (ecjDexOk) "DEX صالح ✓" else if (ecjFile.exists()) "بايتكود JVM .class (لا يعمل مع dalvikvm — استخدم Termux)" else "غير مثبت (مُوصى عبر Termux)"}\n")
                    append("• dx.jar (dalvikvm DEX): ${if (dxDexOk) "DEX صالح ✓" else if (dxFile.exists()) "بايتكود JVM .class (لا يعمل مع dalvikvm — استخدم Termux)" else "غير مثبت (مُوصى عبر Termux)"}\n")
                    append("• SQLite FTS4 + SQL Engine: مدمج أصلياً ✓\n")
                    append("• Chromium Headless Automation (browser_automate + webview_test_render): مدمج أصلياً ✓\n")
                    append("• جسر Termux (git, python3, node, esbuild, clang, rust, go, ffmpeg, magick, tesseract OCR, aapt2/d8/apksigner, ssh/scp/rsync, adb, rg, fd, ruff, eslint, prettier): افتح تبويب Termux للتحقق والتثبيت.")
                }
            }

            "install_all" -> {
                val results = mutableListOf<String>()
                var allOk = true
                listOf(installPyodide(), installTypescript(), installEsbuildWasm(), installAndroidJar()).forEach { (ok, msg) ->
                    if (!ok) allOk = false
                    results.add("${if (ok) "✓" else "✕"} $msg")
                }
                allOk to results.joinToString("\n")
            }

            "install_typescript" -> installTypescript()
            "install_esbuild" -> installEsbuildWasm()
            "install_android_jar" -> installAndroidJar()
            "install_ecj" -> installEcj()
            "install_dx" -> installDx()
            "install_pyodide" -> installPyodide()

            else -> false to "إجراء غير معروف: $action (inspect, install_all, install_pyodide, install_typescript, install_esbuild, install_android_jar, install_ecj, install_dx)"
        }
    }

    private fun downloadToFileWithMirrors(urls: List<String>, dest: File): Result<File> {
        var lastErr: Throwable? = null
        for (url in urls) {
            val res = downloadToFile(url, dest)
            if (res.isSuccess) return res
            lastErr = res.exceptionOrNull()
        }
        return Result.failure(lastErr ?: Exception("فشل التنزيل من جميع المرايا"))
    }

    private fun downloadToFile(url: String, dest: File): Result<File> {
        return try {
            val req = Request.Builder().url(url).get().addHeader("User-Agent", "MonolithBot/2.0").build()
            okHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return Result.failure(Exception("HTTP ${resp.code}"))
                dest.parentFile?.mkdirs()
                val tmp = File(dest.parentFile, "${dest.name}.tmp")
                resp.body?.byteStream()?.use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                } ?: return Result.failure(Exception("جسم استجابة فارغ"))
                if (dest.exists()) dest.delete()
                tmp.renameTo(dest)
                Result.success(dest)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
