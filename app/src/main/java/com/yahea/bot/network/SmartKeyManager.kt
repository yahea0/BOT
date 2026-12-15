package com.yahea.bot.network

import com.yahea.bot.data.ApiKeyDao
import com.yahea.bot.data.ApiKeyEntity
import com.yahea.bot.data.KeyStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class KeyImportResult(
    val totalParsed: Int,
    val addedNew: Int,
    val skippedDuplicates: Int
)

class SmartKeyManager(
    private val apiKeyDao: ApiKeyDao
) {
    private val selectionMutex = Mutex()
    private val roundRobinCursor = AtomicInteger(0)

    // تتبع دقيق على مستوى (معرّف المفتاح + اسم النموذج)
    private val perKeyModelCooldown = ConcurrentHashMap<String, Long>()
    private val perKeyModelExhausted = ConcurrentHashMap<String, Boolean>()
    private val pairWithoutNativeSearch = ConcurrentHashMap<String, Boolean>()

    fun observeKeys(): Flow<List<ApiKeyEntity>> = apiKeyDao.observeAll()

    fun isNativeSearchKnownUnsupported(keyId: Long, modelId: String = ""): Boolean {
        val norm = modelId.removePrefix("models/").lowercase()
        return pairWithoutNativeSearch["$keyId::$norm"] == true ||
            pairWithoutNativeSearch["$keyId::*"] == true
    }

    fun markNativeSearchUnsupported(keyId: Long, modelId: String = "") {
        val norm = modelId.removePrefix("models/").lowercase().ifEmpty { "*" }
        pairWithoutNativeSearch["$keyId::$norm"] = true
    }

    suspend fun importBulkKeys(rawInput: String): KeyImportResult {
        val extracted = extractKeysFromText(rawInput)
        if (extracted.isEmpty()) return KeyImportResult(0, 0, 0)

        val existingCount = apiKeyDao.getAllOnce().size
        val entities = extracted.mapIndexed { idx, key ->
            val shortTail = if (key.length > 6) key.takeLast(6) else key
            ApiKeyEntity(
                apiKey = key,
                label = "Key #${existingCount + idx + 1} (…$shortTail)",
                status = KeyStatus.ACTIVE.name
            )
        }
        val insertResults = apiKeyDao.insertAllIgnore(entities)
        val added = insertResults.count { it != -1L }
        return KeyImportResult(
            totalParsed = extracted.size,
            addedNew = added,
            skippedDuplicates = extracted.size - added
        )
    }

    private fun extractKeysFromText(raw: String): List<String> {
        val googleRegex = Regex("AIza[0-9A-Za-z_\\-]{20,80}")
        val matched = googleRegex.findAll(raw).map { it.value.trim() }.toMutableList()

        if (matched.isEmpty()) {
            raw.split('\n', '\r', ',', ';', ' ', '\t')
                .map { it.trim().trim('"', '\'', '`') }
                .filter { it.length >= 24 && !it.contains("http") }
                .forEach { matched.add(it) }
        }
        return matched.distinct()
    }

    suspend fun selectBestKey(
        modelId: String,
        excludedKeyIds: Set<Long> = emptySet(),
        allowCoolingFallback: Boolean = false
    ): ApiKeyEntity? = selectionMutex.withLock {
        val allKeys = apiKeyDao.getAllOnce()
        if (allKeys.isEmpty()) return null

        val now = System.currentTimeMillis()
        val normalizedModel = modelId.removePrefix("models/").lowercase()

        // تنشيط أي مفتاح انتهت استراحته تلقائياً
        allKeys.forEach { key ->
            if (key.status != KeyStatus.INVALID.name &&
                key.status != KeyStatus.ACTIVE.name &&
                key.cooldownUntilMs <= now
            ) {
                apiKeyDao.updateHealth(key.id, KeyStatus.ACTIVE.name, 0L, null)
            }
        }

        val candidates = allKeys.filter { key ->
            if (key.id in excludedKeyIds) return@filter false
            if (key.status == KeyStatus.INVALID.name) return@filter false
            val pairKey = "${key.id}::$normalizedModel"
            if (perKeyModelExhausted[pairKey] == true) return@filter false
            val modelCd = perKeyModelCooldown[pairKey] ?: 0L
            if (modelCd > now) return@filter false
            true
        }

        if (candidates.isNotEmpty()) {
            val activeOnes = candidates.filter { it.status == KeyStatus.ACTIVE.name }
            val pool = activeOnes.ifEmpty { candidates }
            val sorted = pool.sortedWith(compareBy<ApiKeyEntity> { it.lastUsedAtMs }.thenBy { it.failCount })
            val index = Math.floorMod(roundRobinCursor.getAndIncrement(), sorted.size)
            return if (sorted.first().lastUsedAtMs == 0L) sorted.first() else sorted[index.coerceAtMost(sorted.size - 1)]
        }

        if (!allowCoolingFallback) {
            return null
        }

        return allKeys.filter { key ->
            key.id !in excludedKeyIds &&
                key.status != KeyStatus.INVALID.name &&
                perKeyModelExhausted["${key.id}::$normalizedModel"] != true
        }.minByOrNull { key ->
            perKeyModelCooldown["${key.id}::$normalizedModel"] ?: 0L
        }
    }

    suspend fun getShortestCooldownRemainingMs(modelId: String, excludedKeyIds: Set<Long> = emptySet()): Long {
        val allKeys = apiKeyDao.getAllOnce()
        val now = System.currentTimeMillis()
        val normalizedModel = modelId.removePrefix("models/").lowercase()
        val times = allKeys.mapNotNull { key ->
            if (key.id in excludedKeyIds) return@mapNotNull null
            if (key.status == KeyStatus.INVALID.name) return@mapNotNull null
            if (perKeyModelExhausted["${key.id}::$normalizedModel"] == true) return@mapNotNull null
            val until = perKeyModelCooldown["${key.id}::$normalizedModel"] ?: 0L
            if (until > now) until - now else 0L
        }
        return times.minOrNull() ?: 0L
    }

    suspend fun markSuccess(keyId: Long, modelId: String) {
        val normalizedModel = modelId.removePrefix("models/").lowercase()
        val pairKey = "${keyId}::$normalizedModel"
        perKeyModelCooldown.remove(pairKey)
        perKeyModelExhausted.remove(pairKey)
        apiKeyDao.markSuccess(keyId, System.currentTimeMillis())
    }

    suspend fun reportError(
        key: ApiKeyEntity,
        modelId: String,
        httpCode: Int,
        errorBody: String
    ) {
        val now = System.currentTimeMillis()
        val normalizedModel = modelId.removePrefix("models/").lowercase()
        val pairKey = "${key.id}::$normalizedModel"
        val lower = errorBody.lowercase()

        when {
            httpCode == 401 ||
                lower.contains("api_key_invalid") ||
                lower.contains("api key not valid") ||
                lower.contains("api key expired") ||
                (httpCode == 403 && (lower.contains("leaked") || (lower.contains("permission_denied") && lower.contains("disabled")))) -> {
                apiKeyDao.incrementFailure(key.id, now)
                apiKeyDao.updateHealth(key.id, KeyStatus.INVALID.name, Long.MAX_VALUE, "مفتاح غير صالح أو محظور ($httpCode)")
            }

            httpCode == 429 || lower.contains("resource_exhausted") -> {
                apiKeyDao.incrementFailure(key.id, now)
                val hasRetryDelay = extractRetryDelayMs(errorBody)
                val isExplicitZeroQuota = lower.contains("limit: 0") ||
                    lower.contains("limit:0") ||
                    lower.contains("not available on the free tier") ||
                    lower.contains("enable billing")

                val isDaily = !isExplicitZeroQuota && (
                    lower.contains("requestsperday") ||
                        lower.contains("perday") ||
                        lower.contains("per_day") ||
                        lower.contains("requests per day") ||
                        (lower.contains("daily") && !lower.contains("perminute") && !lower.contains("per minute"))
                    )

                when {
                    isExplicitZeroQuota -> {
                        // لا نُفسد حالة المفتاح في قاعدة البيانات لبقية النماذج
                        perKeyModelCooldown[pairKey] = now + 120_000L
                    }
                    isDaily -> {
                        perKeyModelExhausted[pairKey] = true
                        val twoHours = 2 * 60 * 60 * 1000L
                        perKeyModelCooldown[pairKey] = now + twoHours
                        apiKeyDao.updateHealth(
                            key.id,
                            KeyStatus.EXHAUSTED_RPD.name,
                            now + twoHours,
                            "نفدت الحصة اليومية على $normalizedModel"
                        )
                    }
                    else -> {
                        val retryMs = hasRetryDelay ?: 25_000L
                        perKeyModelCooldown[pairKey] = now + retryMs
                        apiKeyDao.updateHealth(
                            key.id,
                            KeyStatus.COOLDOWN_RPM.name,
                            now + retryMs,
                            "حد السرعة (${retryMs / 1000}ث) على $normalizedModel"
                        )
                    }
                }
            }

            httpCode == 403 -> {
                apiKeyDao.incrementFailure(key.id, now)
                perKeyModelCooldown[pairKey] = now + 180_000L
            }

            httpCode >= 500 -> {
                // ضغط مؤقت من خوادم Google (503) — لا نسجل فشلاً على المفتاح ولا نعطل حالته
                perKeyModelCooldown[pairKey] = now + 1_200L
            }
        }
    }

    private fun extractRetryDelayMs(errorBody: String): Long? {
        val regex = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+)(?:\\.\\d+)?s\"")
        val match = regex.find(errorBody) ?: return null
        val seconds = match.groupValues[1].toLongOrNull() ?: return null
        return (seconds + 2L).coerceIn(5L, 300L) * 1000L
    }

    suspend fun clearExpiredAndTransientCooldownsOnBoot() {
        val now = System.currentTimeMillis()
        val all = apiKeyDao.getAllOnce()
        for (key in all) {
            if (key.status == KeyStatus.COOLDOWN_RPM.name ||
                (key.status == KeyStatus.EXHAUSTED_RPD.name && key.cooldownUntilMs <= now)
            ) {
                apiKeyDao.updateHealth(key.id, KeyStatus.ACTIVE.name, 0L, null)
            }
        }
    }

    suspend fun resetAllCooldowns() {
        perKeyModelCooldown.clear()
        perKeyModelExhausted.clear()
        pairWithoutNativeSearch.clear()
        apiKeyDao.resetNonInvalidStatuses()
    }

    suspend fun deleteKey(id: Long) = apiKeyDao.deleteById(id)

    suspend fun deleteInvalidKeys() = apiKeyDao.deleteInvalidKeys()

    suspend fun deleteAllKeys() {
        perKeyModelCooldown.clear()
        perKeyModelExhausted.clear()
        pairWithoutNativeSearch.clear()
        apiKeyDao.deleteAll()
    }

    suspend fun getAllKeysOnce(): List<ApiKeyEntity> = apiKeyDao.getAllOnce()
}
