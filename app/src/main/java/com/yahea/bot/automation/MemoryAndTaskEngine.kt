package com.yahea.bot.automation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Base64
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.MemoryEntity
import com.yahea.bot.data.TaskPlanEntity
import com.yahea.bot.data.TaskStepItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class MemoryAndTaskEngine(
    private val context: Context,
    private val database: BotDatabase,
    private val json: Json
) {
    private val ftsMutex = Mutex()
    @Volatile
    private var ftsInitialized = false

    fun observeAllMemories(): Flow<List<MemoryEntity>> = database.memoryDao().observeAll()

    fun observeLatestTaskPlan(botId: String): Flow<TaskPlanEntity?> = database.taskPlanDao().observeLatestForBot(botId)

    private suspend fun ensureFtsIndex() {
        if (ftsInitialized) return
        ftsMutex.withLock {
            if (ftsInitialized) return
            val db = database.openHelper.writableDatabase
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS memories_fts_idx USING fts4(mem_id, category, title, content, tags, tokenize=unicode61)"
            )
            var ftsCount = 0L
            db.query("SELECT COUNT(*) FROM memories_fts_idx").use { c ->
                if (c.moveToFirst()) ftsCount = c.getLong(0)
            }
            if (ftsCount == 0L) {
                val existing = database.memoryDao().getAllOnce()
                for (m in existing) {
                    db.execSQL(
                        "INSERT INTO memories_fts_idx(mem_id, category, title, content, tags) VALUES (?, ?, ?, ?, ?)",
                        arrayOf(m.id.toString(), m.category, m.title, m.content, m.tags)
                    )
                }
            }
            ftsInitialized = true
        }
    }

    suspend fun saveMemory(
        botId: String,
        title: String,
        content: String,
        category: String = "fact",
        tags: String = "",
        importance: Int = 5
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (title.isBlank() || content.isBlank()) {
            return@withContext false to "العنوان والمحتوى مطلوبان لحفظ الذاكرة."
        }
        ensureFtsIndex()

        val now = System.currentTimeMillis()
        val dao = database.memoryDao()
        val existing = dao.findByExactTitle(title.trim())
        val entity = if (existing != null) {
            existing.copy(
                botId = botId,
                category = category.trim().ifEmpty { existing.category },
                content = content.trim(),
                tags = tags.trim().ifEmpty { existing.tags },
                importance = importance.coerceIn(1, 10),
                updatedAtMs = now
            )
        } else {
            MemoryEntity(
                botId = botId,
                category = category.trim().ifEmpty { "fact" },
                title = title.trim(),
                content = content.trim(),
                tags = tags.trim(),
                importance = importance.coerceIn(1, 10),
                createdAtMs = now,
                updatedAtMs = now
            )
        }

        val savedId = dao.upsert(entity)
        val effectiveId = if (existing != null) existing.id else savedId
        val db = database.openHelper.writableDatabase
        db.execSQL("DELETE FROM memories_fts_idx WHERE mem_id = ?", arrayOf(effectiveId.toString()))
        db.execSQL(
            "INSERT INTO memories_fts_idx(mem_id, category, title, content, tags) VALUES (?, ?, ?, ?, ?)",
            arrayOf(effectiveId.toString(), entity.category, entity.title, entity.content, entity.tags)
        )

        true to "تم حفظ الذاكرة الدائمة (#$effectiveId | ${entity.category}): ${entity.title}"
    }

    suspend fun searchMemory(
        query: String,
        category: String = "",
        limit: Int = 12
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        ensureFtsIndex()
        val dao = database.memoryDao()
        val safeLimit = limit.coerceIn(1, 40)
        val cleanQuery = query.trim()
        val cleanCategory = category.trim()

        val results = linkedMapOf<Long, MemoryEntity>()

        if (cleanQuery.isBlank()) {
            dao.getRecent(cleanCategory, safeLimit).forEach { results[it.id] = it }
        } else {
            val tokens = Regex("[\\p{L}\\p{N}_]+")
                .findAll(cleanQuery)
                .map { it.value }
                .filter { it.length >= 2 }
                .distinct()
                .take(8)
                .toList()

            if (tokens.isNotEmpty()) {
                val ftsQuery = tokens.joinToString(" OR ") { "${it}*" }
                val ftsIds = mutableListOf<Long>()
                runCatching {
                    val db = database.openHelper.readableDatabase
                    db.query(
                        "SELECT mem_id FROM memories_fts_idx WHERE memories_fts_idx MATCH ? LIMIT ?",
                        arrayOf(ftsQuery, (safeLimit * 2).toString())
                    ).use { cursor ->
                        while (cursor.moveToNext()) {
                            cursor.getString(0)?.toLongOrNull()?.let { ftsIds.add(it) }
                        }
                    }
                }
                for (id in ftsIds) {
                    val item = dao.getById(id) ?: continue
                    if (cleanCategory.isEmpty() || item.category.equals(cleanCategory, ignoreCase = true)) {
                        results[item.id] = item
                    }
                }
            }

            if (results.size < safeLimit) {
                dao.searchLike(cleanQuery, cleanCategory, safeLimit).forEach {
                    results[it.id] = it
                }
            }
        }

        if (results.isEmpty()) {
            return@withContext true to "لا توجد ذكريات محفوظة مطابقة للاستعلام."
        }

        val sorted = results.values
            .sortedWith(compareByDescending<MemoryEntity> { it.importance }.thenByDescending { it.updatedAtMs })
            .take(safeLimit)

        val formatted = sorted.joinToString("\n\n") { m ->
            buildString {
                append("[#${m.id} | ${m.category} | أهمية ${m.importance}/10] ${m.title}\n")
                append(m.content)
                if (m.tags.isNotBlank()) append("\nالوسوم: ${m.tags}")
            }
        }
        true to formatted
    }

    suspend fun deleteMemory(id: Long): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        ensureFtsIndex()
        database.memoryDao().deleteById(id)
        database.openHelper.writableDatabase.execSQL(
            "DELETE FROM memories_fts_idx WHERE mem_id = ?",
            arrayOf(id.toString())
        )
        true to "تم حذف الذاكرة رقم #$id بنجاح."
    }

    suspend fun handleTaskTracker(
        action: String,
        botId: String,
        goal: String = "",
        steps: List<String> = emptyList(),
        stepIndex: Int? = null,
        status: String = "",
        notes: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val dao = database.taskPlanDao()
        val now = System.currentTimeMillis()

        when (action.lowercase().trim()) {
            "create" -> {
                if (goal.isBlank() || steps.isEmpty()) {
                    return@withContext false to "يرجى تحديد الهدف (goal) وقائمة الخطوات (steps)."
                }
                val items = steps.mapIndexed { idx, s ->
                    TaskStepItem(
                        index = idx + 1,
                        title = s.trim(),
                        status = if (idx == 0) "in_progress" else "pending",
                        notes = ""
                    )
                }
                val plan = TaskPlanEntity(
                    id = UUID.randomUUID().toString(),
                    botId = botId,
                    goal = goal.trim(),
                    stepsJson = json.encodeToString(items),
                    status = "active",
                    createdAtMs = now,
                    updatedAtMs = now
                )
                dao.upsert(plan)
                true to formatPlanReport(plan, items)
            }

            "update_step" -> {
                val existing = dao.getLatestForBot(botId)
                    ?: return@withContext false to "لا توجد خطة نشطة حالياً لهذا البوت. أنشئ خطة أولاً باستخدام action='create'."
                val currentSteps = runCatching {
                    json.decodeFromString<List<TaskStepItem>>(existing.stepsJson)
                }.getOrDefault(emptyList())
                val targetIdx = stepIndex ?: return@withContext false to "يرجى تمرير رقم الخطوة (step_index)."
                val normStatus = when (status.lowercase().trim()) {
                    "done", "completed" -> "done"
                    "in_progress", "active" -> "in_progress"
                    "blocked", "failed" -> "blocked"
                    else -> "pending"
                }

                var matched = false
                val updatedSteps = currentSteps.map { item ->
                    if (item.index == targetIdx) {
                        matched = true
                        item.copy(
                            status = normStatus,
                            notes = notes.ifBlank { item.notes }
                        )
                    } else item
                }
                if (!matched) {
                    return@withContext false to "رقم الخطوة $targetIdx غير موجود في الخطة (العدد: ${currentSteps.size})."
                }

                val allDone = updatedSteps.all { it.status == "done" }
                val updatedPlan = existing.copy(
                    stepsJson = json.encodeToString(updatedSteps),
                    status = if (allDone) "completed" else "active",
                    updatedAtMs = now
                )
                dao.upsert(updatedPlan)
                true to formatPlanReport(updatedPlan, updatedSteps)
            }

            "get_status" -> {
                val existing = dao.getLatestForBot(botId)
                    ?: return@withContext true to "لا توجد خطة مهام مسجلة حالياً."
                val currentSteps = runCatching {
                    json.decodeFromString<List<TaskStepItem>>(existing.stepsJson)
                }.getOrDefault(emptyList())
                true to formatPlanReport(existing, currentSteps)
            }

            "clear" -> {
                val existing = dao.getLatestForBot(botId)
                if (existing != null) dao.deleteById(existing.id)
                true to "تم مسح خطة المهام الحالية."
            }

            else -> false to "إجراء غير مدعوم: $action (المتاح: create, update_step, get_status, clear)"
        }
    }

    private fun formatPlanReport(plan: TaskPlanEntity, steps: List<TaskStepItem>): String {
        val doneCount = steps.count { it.status == "done" }
        val sb = StringBuilder()
        sb.append("الخطة: ${plan.goal} ($doneCount/${steps.size} مكتمل • ${plan.status})\n")
        for (st in steps) {
            val icon = when (st.status) {
                "done" -> "[✓]"
                "in_progress" -> "[▶]"
                "blocked" -> "[!]"
                else -> "[ ]"
            }
            sb.append("${st.index}. $icon ${st.title}")
            if (st.notes.isNotBlank()) sb.append(" — (${st.notes})")
            sb.append('\n')
        }
        return sb.toString().trim()
    }

    fun inspectImageFile(
        rawPath: String,
        workspaceRoot: File
    ): Triple<Boolean, String, Pair<String, String>?> {
        val file = resolveReadableFile(rawPath, workspaceRoot)
            ?: return Triple(false, "لم أجد ملف الصورة أو غير مسموح بالوصول إليه: $rawPath", null)
        if (!file.isFile) {
            return Triple(false, "المسار ليس ملف صورة: $rawPath", null)
        }

        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                return Triple(false, "الملف ليس صورة صالحة: ${file.name}", null)
            }

            val origW = boundsOpts.outWidth
            val origH = boundsOpts.outHeight
            var sample = 1
            while ((origW / sample) > 1400 || (origH / sample) > 1400) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
                ?: return Triple(false, "تعذر فك تشفير الصورة: ${file.name}", null)

            val maxDim = 1024
            val scaled = if (decoded.width > maxDim || decoded.height > maxDim) {
                val ratio = maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * ratio).toInt().coerceAtLeast(1),
                    (decoded.height * ratio).toInt().coerceAtLeast(1),
                    true
                )
            } else decoded

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 76, out)
            if (scaled !== decoded) decoded.recycle()
            scaled.recycle()

            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            val info = "الصورة: ${file.name} | الأبعاد الأصلية: ${origW}x${origH} | الحجم: ${file.length()} بايت (مرفقة للرؤية المباشرة)"
            Triple(true, info, "image/webp" to b64)
        } catch (e: Exception) {
            Triple(false, "خطأ أثناء فحص الصورة: ${e.message}", null)
        }
    }

    fun inspectMediaFile(
        rawPath: String,
        workspaceRoot: File,
        frameCount: Int = 3
    ): Triple<Boolean, String, List<Pair<String, String>>> {
        val file = resolveReadableFile(rawPath, workspaceRoot)
            ?: return Triple(false, "ملف الوسائط غير موجود: $rawPath", emptyList())
        if (!file.isFile) {
            return Triple(false, "المسار ليس ملفاً: $rawPath", emptyList())
        }

        val retriever = MediaMetadataRetriever()
        val inlineMedia = mutableListOf<Pair<String, String>>()

        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: "-"
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: "-"
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE) ?: "-"
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty()
            val ext = file.extension.lowercase()

            val sb = StringBuilder()
            sb.append("ملف الوسائط: ${file.name} (${file.length()} B)\n")
            sb.append("المدة: ${durationMs / 1000.0} ثانية | فيديو: $hasVideo (${width}x${height}) | صوت: $hasAudio | Bitrate: $bitrate\n")
            if (title.isNotBlank()) sb.append("العنوان الوصفي: $title\n")

            val isPureAudio = !hasVideo && (hasAudio || ext in setOf("mp3", "wav", "m4a", "ogg", "aac", "flac", "amr", "opus"))
            if (isPureAudio) {
                if (file.length() <= 6_000_000L) {
                    val mime = when (ext) {
                        "mp3" -> "audio/mp3"
                        "wav" -> "audio/wav"
                        "m4a", "aac" -> "audio/mp4"
                        "ogg", "opus" -> "audio/ogg"
                        "flac" -> "audio/flac"
                        else -> "audio/mp3"
                    }
                    val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    inlineMedia.add(mime to b64)
                    sb.append("• تم إرفاق المقطع الصوتي مباشرة لتفريغه وتحليله سمعياً.")
                } else {
                    sb.append("• حجم المقطع الصوتي أكبر من 6MB؛ استخدم قصّ الصوت عبر الطرفية/أدوات الصوت لفحص مقاطع أصغر.")
                }
            } else if (hasVideo && durationMs > 0) {
                val frames = frameCount.coerceIn(1, 5)
                for (i in 0 until frames) {
                    val frac = if (frames == 1) 0.5 else (i + 0.5) / frames.toDouble()
                    val timeUs = (durationMs * 1000.0 * frac).toLong()
                    val bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    if (bmp != null) {
                        val maxDim = 720
                        val scaled = if (bmp.width > maxDim || bmp.height > maxDim) {
                            val r = maxDim.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                            Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt().coerceAtLeast(1), (bmp.height * r).toInt().coerceAtLeast(1), true)
                        } else bmp
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 68, out)
                        if (scaled !== bmp) bmp.recycle()
                        scaled.recycle()
                        inlineMedia.add("image/webp" to Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                    }
                }
                sb.append("• تم استخراج ${inlineMedia.size} إطارات بصرية متوزعة زمنياً من الفيديو للفحص المباشر.")
            }

            Triple(true, sb.toString().trim(), inlineMedia)
        } catch (e: Exception) {
            Triple(false, "تعذر تحليل الوسائط: ${e.message}", emptyList())
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun resolveReadableFile(rawPath: String, workspaceRoot: File): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("/")) {
            val f = File(trimmed).canonicalFile
            val allowed = listOf(
                workspaceRoot.canonicalPath,
                context.filesDir.canonicalPath,
                "/sdcard",
                "/storage/emulated/0"
            )
            if (allowed.any { f.path.startsWith(it) } && f.exists()) return f
        }
        val rel = File(workspaceRoot, trimmed.trimStart('/')).canonicalFile
        return if (rel.path.startsWith(workspaceRoot.canonicalPath) && rel.exists()) rel else null
    }
}
