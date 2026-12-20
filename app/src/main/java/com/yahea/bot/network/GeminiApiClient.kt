package com.yahea.bot.network

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.yahea.bot.automation.FileIngestionEngine
import com.yahea.bot.data.ApiKeyEntity
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ChatMessageDao
import com.yahea.bot.data.ChatMessageEntity
import com.yahea.bot.data.GeminiModelDao
import com.yahea.bot.data.GeminiModelEntity
import com.yahea.bot.data.GroundingSource
import com.yahea.bot.data.ModelCapabilityResolver
import com.yahea.bot.data.ThinkingLevelOption
import com.yahea.bot.data.ThinkingSupportType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.random.Random

data class FunctionCallPart(
    val id: String?,
    val name: String,
    val args: JsonObject
)

data class GeminiGenerationResult(
    val text: String,
    val thoughtsText: String?,
    val functionCalls: List<FunctionCallPart>,
    val groundingSources: List<GroundingSource>,
    val rawModelPartsJson: String,
    val usedKeyLabel: String,
    val finishReason: String? = null
)

class GeminiApiException(
    val httpCode: Int,
    message: String
) : Exception(message)

class GeminiApiClient(
    private val context: Context,
    private val okHttp: OkHttpClient,
    private val json: Json,
    private val keyManager: SmartKeyManager,
    private val modelDao: GeminiModelDao,
    private val prefs: SharedPreferences,
    private val googleSearcher: GoogleWebViewSearcher,
    private val fileIngestionEngine: FileIngestionEngine,
    private val chatMessageDao: ChatMessageDao
) {
    companion object {
        const val PREF_CUSTOM_RELAY_URL = "custom_relay_base_url"
        private const val DEFAULT_HOST = "https://generativelanguage.googleapis.com"

        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val FREE_TIER_MODEL_HINTS = setOf(
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
            "gemini-3.7-flash",
            "gemini-3.6-flash",
            "gemini-3-flash-preview",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite"
        )
    }

    private fun apiHost(): String {
        val custom = prefs.getString(PREF_CUSTOM_RELAY_URL, null)?.trim()?.trimEnd('/')
        return if (!custom.isNullOrBlank() && (custom.startsWith("https://") || custom.startsWith("http://"))) {
            custom
        } else {
            DEFAULT_HOST
        }
    }

    private fun baseUrl(): String = "${apiHost()}/v1beta"
    private fun uploadUrl(): String = "${apiHost()}/upload/v1beta/files"

    fun getCustomRelayUrl(): String = prefs.getString(PREF_CUSTOM_RELAY_URL, "") ?: ""

    fun setCustomRelayUrl(url: String) {
        prefs.edit().putString(PREF_CUSTOM_RELAY_URL, url.trim().trimEnd('/')).apply()
    }

    suspend fun fetchAvailableModels(): Result<List<GeminiModelEntity>> = withContext(Dispatchers.IO) {
        runWithKeyFailover(modelId = "models-list") { apiKey ->
            val collected = mutableListOf<GeminiModelEntity>()
            var pageToken: String? = null
            var safetyPages = 0

            do {
                safetyPages++
                val url = buildString {
                    append("${baseUrl()}/models?pageSize=100")
                    if (!pageToken.isNullOrBlank()) append("&pageToken=$pageToken")
                }
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .addHeader("x-goog-api-key", apiKey.apiKey)
                    .build()

                val (httpCode, isSuccess, bodyStr) = okHttp.newCall(request).execute().use { response ->
                    Triple(response.code, response.isSuccessful, response.body?.string().orEmpty())
                }
                if (!isSuccess) throw GeminiApiException(httpCode, bodyStr)

                val root = json.parseToJsonElement(bodyStr).jsonObject
                val modelsArray = root["models"]?.jsonArray ?: JsonArray(emptyList())
                val now = System.currentTimeMillis()

                for (item in modelsArray) {
                    val obj = item.jsonObject
                    val fullName = obj["name"]?.jsonPrimitive?.content ?: continue
                    val cleanId = fullName.removePrefix("models/")
                    val methods = obj["supportedGenerationMethods"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.content }
                        ?: emptyList()

                    if ("generateContent" !in methods) continue

                    val displayName = obj["displayName"]?.jsonPrimitive?.content ?: cleanId
                    val description = obj["description"]?.jsonPrimitive?.content ?: ""
                    val inputLimit = obj["inputTokenLimit"]?.jsonPrimitive?.intOrNull ?: 1_048_576
                    val outputLimit = obj["outputTokenLimit"]?.jsonPrimitive?.intOrNull ?: 65_536
                    val apiThinking = obj["thinking"]?.jsonPrimitive?.booleanOrNull

                    val inferredThinking = apiThinking ?: (
                        (cleanId.contains("gemini-4") ||
                            cleanId.contains("gemini-3") ||
                            cleanId.contains("gemini-2.5") ||
                            cleanId.contains("thinking")) &&
                            !cleanId.contains("transcribe") &&
                            !cleanId.contains("-tts") &&
                            !cleanId.contains("embedding")
                        )

                    collected.add(
                        GeminiModelEntity(
                            modelId = cleanId,
                            displayName = displayName,
                            description = description,
                            inputTokenLimit = inputLimit,
                            outputTokenLimit = outputLimit,
                            supportsThinking = inferredThinking,
                            defaultTemperature = obj["temperature"]?.jsonPrimitive?.floatOrNull,
                            maxTemperature = obj["maxTemperature"]?.jsonPrimitive?.floatOrNull,
                            defaultTopP = obj["topP"]?.jsonPrimitive?.floatOrNull,
                            defaultTopK = obj["topK"]?.jsonPrimitive?.intOrNull,
                            supportedMethodsJson = JsonArray(methods.map { JsonPrimitive(it) }).toString(),
                            fetchedAtMs = now
                        )
                    )
                }
                pageToken = root["nextPageToken"]?.jsonPrimitive?.content
            } while (!pageToken.isNullOrBlank() && safetyPages < 10)

            val sorted = collected.sortedWith(
                compareByDescending<GeminiModelEntity> { it.modelId == "gemini-4-hydrogen" }
                    .thenByDescending { it.modelId == "gemini-3.8-flash" }
                    .thenByDescending { it.modelId.contains("3.6-flash") || it.modelId.contains("3.5-flash") }
                    .thenByDescending { it.modelId.contains("flash") && !it.modelId.contains("image") && !it.modelId.contains("tts") }
                    .thenByDescending { it.modelId.contains("gemini-4") }
                    .thenByDescending { it.modelId.contains("gemini-3") }
                    .thenByDescending { it.modelId.contains("gemini-2.5") }
                    .thenBy { it.displayName }
            )
            modelDao.clearAll()
            modelDao.upsertAll(sorted)
            sorted
        }
    }

    suspend fun testSingleKey(key: ApiKeyEntity): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl()}/models?pageSize=1")
            .get()
            .addHeader("x-goog-api-key", key.apiKey)
            .build()
        try {
            okHttp.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    keyManager.markSuccess(key.id, "models-list")
                    true
                } else {
                    keyManager.reportError(key, "models-list", response.code, body)
                    false
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun generateTurnStreaming(
        bot: BotEntity,
        contents: JsonArray,
        functionDeclarations: JsonArray?,
        enableNativeSearch: Boolean,
        systemInstructionText: String,
        onStatusUpdate: ((String) -> Unit)? = null,
        onStreamProgress: (liveThoughts: String, liveAnswer: String) -> Unit
    ): Result<GeminiGenerationResult> = withContext(Dispatchers.IO) {
        val cleanModelId = bot.modelId.removePrefix("models/")
        val modelMeta = modelDao.getById(cleanModelId)
        val isGemma = cleanModelId.lowercase().contains("gemma")
        val hasFunctions = functionDeclarations != null && functionDeclarations.isNotEmpty()

        runWithKeyFailover(
            modelId = cleanModelId,
            onStatusUpdate = onStatusUpdate
        ) { apiKey ->
            var useServerSearch = enableNativeSearch &&
                !hasFunctions &&
                !isGemma &&
                !cleanModelId.contains("hydrogen", ignoreCase = true) &&
                !keyManager.isNativeSearchKnownUnsupported(apiKey.id, cleanModelId)

            var downgradeThinkingOnce = false
            var stripToolsForGemma = isGemma
            var effectiveContents = contents
            var strippedUnsupportedMimeOnce = false
            var lastException: GeminiApiException? = null

            for (attempt in 0..4) {
                val payload = buildGenerateContentPayload(
                    bot = bot,
                    modelMeta = modelMeta,
                    contents = effectiveContents,
                    functionDeclarations = if (stripToolsForGemma) null else functionDeclarations,
                    includeGoogleSearch = useServerSearch,
                    downgradeThinking = downgradeThinkingOnce,
                    systemInstructionText = systemInstructionText,
                    isGemmaModel = isGemma
                )

                val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val request = Request.Builder()
                    .url("${baseUrl()}/models/$cleanModelId:streamGenerateContent?alt=sse")
                    .post(body)
                    .addHeader("x-goog-api-key", apiKey.apiKey)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Accept", "text/event-stream")
                    .build()

                val streamOutcome = okHttp.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Triple(response.code, false, response.body?.string().orEmpty()) to null
                    } else {
                        val parsed = readSseStream(response.body?.byteStream(), apiKey.label, onStreamProgress)
                        Triple(response.code, true, "") to parsed
                    }
                }

                val (meta, streamedResult) = streamOutcome
                val (httpCode, isSuccess, errStr) = meta

                if (isSuccess && streamedResult != null) {
                    return@runWithKeyFailover streamedResult
                }

                val lower = errStr.lowercase()

                if (httpCode == 400 && !strippedUnsupportedMimeOnce && (
                        lower.contains("unsupported mime") ||
                            lower.contains("mime type") ||
                            lower.contains("mime_type") ||
                            lower.contains("inline_data")
                        )
                ) {
                    strippedUnsupportedMimeOnce = true
                    effectiveContents = sanitizeContentsStripUnsupportedInlineData(effectiveContents)
                    onStatusUpdate?.invoke("تم تحويل المرفق غير المدعوم تلقائياً إلى فهرس قابل للقراءة والتعديل...")
                    lastException = GeminiApiException(httpCode, errStr)
                    continue
                }

                if (useServerSearch && (httpCode == 400 || httpCode == 429)) {
                    val isSearchError =
                        lower.contains("grounding") ||
                            lower.contains("google_search") ||
                            lower.contains("search_types") ||
                            lower.contains("include_server_side_tool_invocations") ||
                            lower.contains("multiple tools") ||
                            lower.contains("search tool") ||
                            lower.contains("built-in") ||
                            (httpCode == 429 && lower.contains("limit: 0"))

                    if (isSearchError) {
                        useServerSearch = false
                        keyManager.markNativeSearchUnsupported(apiKey.id, cleanModelId)
                        lastException = GeminiApiException(httpCode, errStr)
                        continue
                    }
                }

                if (httpCode == 400) {
                    if (!downgradeThinkingOnce && (
                            lower.contains("thinking") ||
                                lower.contains("thinkinglevel") ||
                                lower.contains("thinkingbudget")
                            )
                    ) {
                        downgradeThinkingOnce = true
                        lastException = GeminiApiException(httpCode, errStr)
                        continue
                    }
                    if (!stripToolsForGemma && (
                            lower.contains("function calling") ||
                                lower.contains("tools") ||
                                lower.contains("developer instruction")
                            )
                    ) {
                        stripToolsForGemma = true
                        lastException = GeminiApiException(httpCode, errStr)
                        continue
                    }
                }

                throw GeminiApiException(httpCode, errStr)
            }
            throw (lastException ?: GeminiApiException(400, "Bad Request"))
        }
    }

    private fun sanitizeContentsStripUnsupportedInlineData(contents: JsonArray): JsonArray {
        return JsonArray(
            contents.map { el ->
                val obj = el.jsonObject
                val role = obj["role"]?.jsonPrimitive?.content ?: "user"
                val parts = obj["parts"]?.jsonArray ?: return@map el
                val cleaned = parts.map { partEl ->
                    val part = partEl.jsonObject
                    val inlineObj = part["inlineData"]?.jsonObject
                    if (inlineObj != null) {
                        val mime = inlineObj["mimeType"]?.jsonPrimitive?.content.orEmpty()
                        if (fileIngestionEngine.isNativeGeminiMime(mime)) {
                            partEl
                        } else {
                            buildJsonObject {
                                put("text", "[مرفق بصيغة $mime محفوظ داخل workspace/uploads/ — استخدم workspace_tree / workspace_read_file / parse_document لقراءته أو تعديله.]")
                            }
                        }
                    } else {
                        partEl
                    }
                }
                buildJsonObject {
                    put("role", role)
                    put("parts", JsonArray(cleaned))
                }
            }
        )
    }

    private fun readSseStream(
        inputStream: java.io.InputStream?,
        usedKeyLabel: String,
        onStreamProgress: (liveThoughts: String, liveAnswer: String) -> Unit
    ): GeminiGenerationResult {
        if (inputStream == null) {
            throw GeminiApiException(503, "انقطع تدفق البيانات من السيرفر")
        }

        val thoughtsBuilder = StringBuilder()
        val answerBuilder = StringBuilder()
        val calls = mutableListOf<FunctionCallPart>()
        val sources = mutableListOf<GroundingSource>()
        val collectedRawParts = mutableListOf<JsonObject>()
        var lastTextSignature: String? = null
        var lastFinishReason: String? = null
        var lastUiEmitMs = 0L

        inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val dataJson = line.removePrefix("data:").trim()
                if (dataJson.isEmpty() || dataJson == "[DONE]") continue

                val root = try {
                    json.parseToJsonElement(dataJson).jsonObject
                } catch (_: Exception) {
                    continue
                }

                root["error"]?.jsonObject?.let { errObj ->
                    val errCode = errObj["code"]?.jsonPrimitive?.intOrNull ?: 503
                    throw GeminiApiException(errCode, dataJson)
                }

                val candidate = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                candidate["finishReason"]?.jsonPrimitive?.content?.let { fr ->
                    lastFinishReason = fr
                }

                val partsArray = candidate["content"]?.jsonObject?.get("parts")?.jsonArray
                if (partsArray != null) {
                    for (partEl in partsArray) {
                        val part = partEl.jsonObject
                        val isThought = part["thought"]?.jsonPrimitive?.booleanOrNull == true
                        val textVal = part["text"]?.jsonPrimitive?.content

                        if (!textVal.isNullOrEmpty()) {
                            if (isThought) {
                                thoughtsBuilder.append(textVal)
                            } else {
                                answerBuilder.append(textVal)
                                part["thoughtSignature"]?.jsonPrimitive?.content?.let { sig ->
                                    lastTextSignature = sig
                                }
                            }
                        }

                        val fcObj = part["functionCall"]?.jsonObject
                        if (fcObj != null) {
                            val fcName = fcObj["name"]?.jsonPrimitive?.content
                            if (fcName != null) {
                                val fcArgs = fcObj["args"]?.jsonObject ?: buildJsonObject { }
                                val fcId = fcObj["id"]?.jsonPrimitive?.content
                                calls.add(FunctionCallPart(id = fcId, name = fcName, args = fcArgs))
                            }
                            collectedRawParts.add(part)
                        } else if (part["thoughtSignature"] != null && !isThought && textVal.isNullOrEmpty()) {
                            collectedRawParts.add(part)
                        }
                    }

                    val now = System.currentTimeMillis()
                    val emitInterval = if (answerBuilder.length > 4000) 140L else 60L
                    if (now - lastUiEmitMs >= emitInterval) {
                        lastUiEmitMs = now
                        onStreamProgress(thoughtsBuilder.toString(), answerBuilder.toString())
                    }
                }

                val chunks = candidate["groundingMetadata"]?.jsonObject?.get("groundingChunks")?.jsonArray
                if (chunks != null) {
                    for (chunk in chunks) {
                        val web = chunk.jsonObject["web"]?.jsonObject ?: continue
                        val uri = web["uri"]?.jsonPrimitive?.content ?: continue
                        val title = web["title"]?.jsonPrimitive?.content ?: uri
                        sources.add(GroundingSource(title = title, uri = uri))
                    }
                }
            }
        }

        onStreamProgress(thoughtsBuilder.toString(), answerBuilder.toString())

        val finalAnswer = answerBuilder.toString().trim()
        val finalThoughts = thoughtsBuilder.toString().trim().takeIf { it.isNotEmpty() }

        if (finalAnswer.isEmpty() && calls.isEmpty() && lastFinishReason == null && finalThoughts == null) {
            throw GeminiApiException(503, "انقطع اتصال البث الحي على الشبكة؛ جاري الإعادة...")
        }

        val effectiveFinishReason = when {
            lastFinishReason != null -> lastFinishReason
            calls.isNotEmpty() -> "STOP"
            else -> "INCOMPLETE_STREAM"
        }

        val finalRawParts = mutableListOf<JsonObject>()
        if (finalAnswer.isNotEmpty()) {
            finalRawParts.add(buildJsonObject {
                put("text", finalAnswer)
                lastTextSignature?.let { put("thoughtSignature", it) }
            })
        }
        finalRawParts.addAll(collectedRawParts)

        return GeminiGenerationResult(
            text = finalAnswer,
            thoughtsText = finalThoughts,
            functionCalls = calls,
            groundingSources = sources.distinctBy { it.uri },
            rawModelPartsJson = JsonArray(finalRawParts).toString(),
            usedKeyLabel = usedKeyLabel,
            finishReason = effectiveFinishReason
        )
    }

    private fun buildGenerateContentPayload(
        bot: BotEntity,
        modelMeta: GeminiModelEntity?,
        contents: JsonArray,
        functionDeclarations: JsonArray?,
        includeGoogleSearch: Boolean,
        downgradeThinking: Boolean,
        systemInstructionText: String,
        isGemmaModel: Boolean
    ): JsonObject {
        val cleanModelId = bot.modelId.removePrefix("models/")
        val spec = ModelCapabilityResolver.resolveThinkingSpec(
            modelId = cleanModelId,
            supportsThinkingFromApi = modelMeta?.supportsThinking
        )

        val effectiveContents = if (isGemmaModel && systemInstructionText.isNotBlank() && contents.isNotEmpty()) {
            val list = contents.toMutableList()
            val firstObj = list[0].jsonObject
            val firstParts = firstObj["parts"]?.jsonArray?.toMutableList() ?: mutableListOf()
            firstParts.add(0, buildJsonObject { put("text", "[تعليمات النظام]\n$systemInstructionText\n") })
            list[0] = buildJsonObject {
                put("role", firstObj["role"]?.jsonPrimitive?.content ?: "user")
                put("parts", JsonArray(firstParts))
            }
            JsonArray(list)
        } else {
            contents
        }

        return buildJsonObject {
            if (!isGemmaModel && systemInstructionText.isNotBlank()) {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", systemInstructionText) })
                    })
                })
            }

            put("contents", effectiveContents)

            val hasFunctions = functionDeclarations != null && functionDeclarations.isNotEmpty()
            if (hasFunctions || includeGoogleSearch) {
                put("tools", buildJsonArray {
                    if (hasFunctions) {
                        add(buildJsonObject { put("functionDeclarations", functionDeclarations!!) })
                    }
                    if (includeGoogleSearch) {
                        add(buildJsonObject { put("google_search", buildJsonObject { }) })
                    }
                })
                if (hasFunctions && includeGoogleSearch) {
                    put("toolConfig", buildJsonObject {
                        put("includeServerSideToolInvocations", true)
                    })
                }
            }

            put("generationConfig", buildJsonObject {
                val maxOut = (modelMeta?.outputTokenLimit ?: 65536).coerceIn(4096, 65536)
                put("maxOutputTokens", maxOut)

                if (ModelCapabilityResolver.supportsSamplingParams(cleanModelId) && bot.temperature != null) {
                    val maxTemp = modelMeta?.maxTemperature ?: 2.0f
                    put("temperature", bot.temperature.coerceIn(0f, maxTemp))
                }

                if (!downgradeThinking && !isGemmaModel) {
                    when (spec.type) {
                        ThinkingSupportType.LEVEL -> {
                            val selected = ThinkingLevelOption.fromApi(bot.thinkingLevel)
                            val valid = if (selected in spec.supportedLevels) selected else spec.defaultLevel
                            put("thinkingConfig", buildJsonObject {
                                put("thinkingLevel", valid.apiValue)
                                put("includeThoughts", bot.includeThoughts)
                            })
                        }
                        ThinkingSupportType.BUDGET -> {
                            val rawBudget = bot.thinkingBudget
                            val validBudget = when {
                                rawBudget == -1 -> -1
                                rawBudget == 0 && spec.supportsOffBudget -> 0
                                rawBudget <= 0 -> spec.minBudget.coerceAtLeast(128)
                                else -> rawBudget.coerceIn(spec.minBudget, spec.maxBudget)
                            }
                            put("thinkingConfig", buildJsonObject {
                                put("thinkingBudget", validBudget)
                                if (validBudget != 0) {
                                    put("includeThoughts", bot.includeThoughts)
                                }
                            })
                        }
                        ThinkingSupportType.NONE -> {
                        }
                    }
                }
            })
        }
    }

    private fun parseGenerateResponse(responseStr: String, usedKeyLabel: String): GeminiGenerationResult {
        val root = json.parseToJsonElement(responseStr).jsonObject
        val candidates = root["candidates"]?.jsonArray
        if (candidates == null || candidates.isEmpty()) {
            val blockReason = root["promptFeedback"]?.jsonObject?.get("blockReason")?.jsonPrimitive?.content
            throw GeminiApiException(422, "لم يُرجع النموذج استجابة (${blockReason ?: "فارغ"})")
        }

        val candidate = candidates[0].jsonObject
        val partsArray = candidate["content"]?.jsonObject?.get("parts")?.jsonArray ?: JsonArray(emptyList())

        val answerBuilder = StringBuilder()
        val thoughtsBuilder = StringBuilder()
        val calls = mutableListOf<FunctionCallPart>()

        for (partEl in partsArray) {
            val part = partEl.jsonObject
            val isThought = part["thought"]?.jsonPrimitive?.booleanOrNull == true
            val textVal = part["text"]?.jsonPrimitive?.content
            if (!textVal.isNullOrEmpty()) {
                if (isThought) thoughtsBuilder.append(textVal) else answerBuilder.append(textVal)
            }
            val fcObj = part["functionCall"]?.jsonObject
            if (fcObj != null) {
                val fcName = fcObj["name"]?.jsonPrimitive?.content ?: continue
                val fcArgs = fcObj["args"]?.jsonObject ?: buildJsonObject { }
                val fcId = fcObj["id"]?.jsonPrimitive?.content
                calls.add(FunctionCallPart(id = fcId, name = fcName, args = fcArgs))
            }
        }

        val sources = mutableListOf<GroundingSource>()
        val chunks = candidate["groundingMetadata"]?.jsonObject?.get("groundingChunks")?.jsonArray
        if (chunks != null) {
            for (chunk in chunks) {
                val web = chunk.jsonObject["web"]?.jsonObject ?: continue
                val uri = web["uri"]?.jsonPrimitive?.content ?: continue
                val title = web["title"]?.jsonPrimitive?.content ?: uri
                sources.add(GroundingSource(title = title, uri = uri))
            }
        }

        return GeminiGenerationResult(
            text = answerBuilder.toString().trim(),
            thoughtsText = thoughtsBuilder.toString().trim().takeIf { it.isNotEmpty() },
            functionCalls = calls,
            groundingSources = sources.distinctBy { it.uri },
            rawModelPartsJson = partsArray.toString(),
            usedKeyLabel = usedKeyLabel,
            finishReason = candidate["finishReason"]?.jsonPrimitive?.content ?: "STOP"
        )
    }

    suspend fun groundedWebSearch(query: String, preferredModelId: String): Result<Pair<String, List<GroundingSource>>> =
        withContext(Dispatchers.IO) {
            val hasAccountSession = googleSearcher.hasGoogleSessionCookies()
            if (hasAccountSession) {
                val accountGoogleRes = googleSearcher.searchGoogle(query)
                if (accountGoogleRes.isSuccess) {
                    return@withContext accountGoogleRes
                }
            }

            val cleanPref = preferredModelId.removePrefix("models/")
            val catalogIds = runCatching { modelDao.getAllOnce().map { it.modelId.removePrefix("models/") } }.getOrDefault(emptyList())
            val candidateSearchModels = buildList {
                if (!cleanPref.contains("hydrogen", true) && !cleanPref.contains("gemma", true)) {
                    add(cleanPref)
                }
                listOf("gemini-3.8-flash", "gemini-3-flash-preview", "gemini-2.5-flash", "gemini-2.5-flash-lite").forEach { m ->
                    if (m !in this && (catalogIds.isEmpty() || catalogIds.any { it.equals(m, true) })) {
                        add(m)
                    }
                }
            }.ifEmpty { listOf("gemini-2.5-flash", "gemini-3.8-flash") }

            for (searchModel in candidateSearchModels.take(3)) {
                val triedKeys = mutableSetOf<Long>()
                for (keyTry in 0 until 3) {
                    val key = keyManager.selectBestKey(searchModel, triedKeys) ?: break
                    triedKeys.add(key.id)
                    if (keyManager.isNativeSearchKnownUnsupported(key.id, searchModel)) continue

                    val attemptRes = runCatching {
                        val payload = buildJsonObject {
                            put("contents", buildJsonArray {
                                add(buildJsonObject {
                                    put("role", "user")
                                    put("parts", buildJsonArray { add(buildJsonObject { put("text", query) }) })
                                })
                            })
                            put("tools", buildJsonArray { add(buildJsonObject { put("google_search", buildJsonObject { }) }) })
                        }
                        val req = Request.Builder()
                            .url("${baseUrl()}/models/$searchModel:generateContent")
                            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                            .addHeader("x-goog-api-key", key.apiKey)
                            .build()
                        val (code, ok, bodyStr) = okHttp.newCall(req).execute().use { r ->
                            Triple(r.code, r.isSuccessful, r.body?.string().orEmpty())
                        }
                        if (!ok) {
                            keyManager.reportError(key, searchModel, code, bodyStr)
                            if (code == 429 || code == 400) {
                                val l = bodyStr.lowercase()
                                if (l.contains("limit: 0") || l.contains("grounding") || l.contains("google_search")) {
                                    keyManager.markNativeSearchUnsupported(key.id, searchModel)
                                }
                            }
                            throw GeminiApiException(code, bodyStr)
                        }
                        keyManager.markSuccess(key.id, searchModel)
                        val parsed = parseGenerateResponse(bodyStr, key.label)
                        if (parsed.text.isBlank()) throw GeminiApiException(422, "Empty search text")
                        parsed.text to parsed.groundingSources
                    }
                    if (attemptRes.isSuccess) return@withContext attemptRes
                }
            }

            if (!hasAccountSession) {
                val googleWebRes = googleSearcher.searchGoogle(query)
                if (googleWebRes.isSuccess) {
                    return@withContext googleWebRes
                }
            }

            directWebSearchFallback(query)
        }

    private fun directWebSearchFallback(query: String): Result<Pair<String, List<GroundingSource>>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val collectedSources = mutableListOf<GroundingSource>()
        val seenUrls = mutableSetOf<String>()
        val summaryBuilder = StringBuilder()

        fun addResult(title: String, rawUrl: String, snippet: String) {
            val cleanTitle = decodeHtmlEntities(title.replace(Regex("<[^>]+>"), "")).trim()
            val cleanSnippet = decodeHtmlEntities(snippet.replace(Regex("<[^>]+>"), "")).trim()
            val resolvedUrl = resolveRedirectUrl(rawUrl)
            if (cleanTitle.length >= 2 && resolvedUrl.startsWith("http") && seenUrls.add(resolvedUrl)) {
                collectedSources.add(GroundingSource(cleanTitle, resolvedUrl))
                summaryBuilder.append("• $cleanTitle\n")
                if (cleanSnippet.isNotBlank()) summaryBuilder.append("  ${cleanSnippet.take(350)}\n")
                summaryBuilder.append("  $resolvedUrl\n\n")
            }
        }

        try {
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$encoded")
                .get()
                .addHeader("User-Agent", BROWSER_UA)
                .addHeader("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
                .build()
            val html = okHttp.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }
            if (html.isNotBlank()) {
                val linkRegex = Regex("<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>")
                val snippetRegex = Regex("<a[^>]*class=\"result__snippet\"[^>]*>([\\s\\S]*?)</a>")
                val links = linkRegex.findAll(html).toList()
                val snippets = snippetRegex.findAll(html).toList()
                for (i in 0 until minOf(links.size, 8)) {
                    addResult(
                        title = links[i].groupValues[2],
                        rawUrl = links[i].groupValues[1],
                        snippet = snippets.getOrNull(i)?.groupValues?.get(1).orEmpty()
                    )
                }
            }
        } catch (_: Exception) {
        }

        if (collectedSources.size < 4) {
            try {
                val bingReq = Request.Builder()
                    .url("https://www.bing.com/search?q=$encoded&format=rss")
                    .get()
                    .addHeader("User-Agent", BROWSER_UA)
                    .build()
                val xml = okHttp.newCall(bingReq).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
                val itemRegex = Regex("<item>([\\s\\S]*?)</item>")
                for (item in itemRegex.findAll(xml).take(7)) {
                    val block = item.groupValues[1]
                    val t = Regex("<title>([\\s\\S]*?)</title>").find(block)?.groupValues?.get(1).orEmpty()
                        .replace("<![CDATA[", "").replace("]]>", "")
                    val l = Regex("<link>([\\s\\S]*?)</link>").find(block)?.groupValues?.get(1).orEmpty().trim()
                    val d = Regex("<description>([\\s\\S]*?)</description>").find(block)?.groupValues?.get(1).orEmpty()
                        .replace("<![CDATA[", "").replace("]]>", "")
                    addResult(t, l, d)
                }
            } catch (_: Exception) {
            }
        }

        if (collectedSources.size < 4) {
            try {
                val hasArabic = Regex("[\\u0600-\\u06FF]").containsMatchIn(query)
                val langParams = if (hasArabic) "hl=ar&gl=EG&ceid=EG:ar" else "hl=en-US&gl=US&ceid=US:en"
                val rssReq = Request.Builder()
                    .url("https://news.google.com/rss/search?q=$encoded&$langParams")
                    .get()
                    .addHeader("User-Agent", BROWSER_UA)
                    .build()
                val xml = okHttp.newCall(rssReq).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
                val itemRegex = Regex("<item>([\\s\\S]*?)</item>")
                for (m in itemRegex.findAll(xml).take(6)) {
                    val block = m.groupValues[1]
                    val title = Regex("<title>([\\s\\S]*?)</title>").find(block)?.groupValues?.get(1).orEmpty()
                        .replace("<![CDATA[", "").replace("]]>", "")
                    val link = Regex("<link>([\\s\\S]*?)</link>").find(block)?.groupValues?.get(1).orEmpty().trim()
                    addResult(title, link, "")
                }
            } catch (_: Exception) {
            }
        }

        if (collectedSources.size < 2) {
            val langs = if (Regex("[\\u0600-\\u06FF]").containsMatchIn(query)) listOf("ar", "en") else listOf("en", "ar")
            for (lang in langs) {
                try {
                    val wikiReq = Request.Builder()
                        .url("https://$lang.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&format=json&utf8=1&srlimit=4")
                        .get()
                        .addHeader("User-Agent", "MonolithBot/2.0 (Android 13; https://github.com/monolith)")
                        .build()
                    val body = okHttp.newCall(wikiReq).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
                    if (body.isNotBlank()) {
                        val arr = json.parseToJsonElement(body).jsonObject["query"]?.jsonObject?.get("search")?.jsonArray
                        if (arr != null) {
                            for (el in arr) {
                                val title = el.jsonObject["title"]?.jsonPrimitive?.content ?: continue
                                val snippet = el.jsonObject["snippet"]?.jsonPrimitive?.content.orEmpty()
                                val url = "https://$lang.wikipedia.org/wiki/${URLEncoder.encode(title.replace(" ", "_"), "UTF-8")}"
                                addResult("$title (Wikipedia)", url, snippet)
                            }
                        }
                    }
                    if (collectedSources.isNotEmpty()) break
                } catch (_: Exception) {
                }
            }
        }

        return if (summaryBuilder.isNotEmpty()) {
            Result.success(summaryBuilder.toString().trim() to collectedSources)
        } else {
            Result.failure(Exception("تعذر الحصول على نتائج بحث؛ تأكد من اتصال الإنترنت أو افتح رابط البحث مباشرة."))
        }
    }

    private fun resolveRedirectUrl(rawUrl: String): String {
        var u = decodeHtmlEntities(rawUrl).trim()
        if (u.startsWith("//")) u = "https:$u"
        if (u.startsWith("/l/?")) u = "https://duckduckgo.com$u"
        if (u.contains("uddg=")) {
            val match = Regex("[?&]uddg=([^&]+)").find(u)
            if (match != null) {
                runCatching {
                    u = URLDecoder.decode(match.groupValues[1], "UTF-8")
                }
            }
        }
        return u
    }

    private fun decodeHtmlEntities(input: String): String {
        return input
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .replace(Regex("&#(\\d+);")) { m ->
                m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: ""
            }
            .replace(Regex("&#x([0-9a-fA-F]+);")) { m ->
                m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: ""
            }
    }

    suspend fun generateImageToFile(prompt: String, outputFile: File): Result<File> =
        withContext(Dispatchers.IO) {
            val catalog = modelDao.getAllOnce()
            val candidateModels = listOfNotNull(
                catalog.firstOrNull { it.modelId.contains("nano-banana-3") }?.modelId,
                catalog.firstOrNull { it.modelId.contains("3.1-flash-image") }?.modelId,
                catalog.firstOrNull { it.modelId.contains("image") && !it.modelId.contains("lite") }?.modelId,
                "gemini-3.1-flash-image",
                "gemini-2.5-flash-image"
            ).distinct()

            var lastError: Throwable? = null
            for (imgModel in candidateModels) {
                val res = runWithKeyFailover(modelId = imgModel) { apiKey ->
                    val payload = buildJsonObject {
                        put("contents", buildJsonArray {
                            add(buildJsonObject {
                                put("role", "user")
                                put("parts", buildJsonArray {
                                    add(buildJsonObject { put("text", prompt) })
                                })
                            })
                        })
                        put("generationConfig", buildJsonObject {
                            put("responseModalities", buildJsonArray {
                                add(JsonPrimitive("TEXT"))
                                add(JsonPrimitive("IMAGE"))
                            })
                        })
                    }

                    val request = Request.Builder()
                        .url("${baseUrl()}/models/${imgModel.removePrefix("models/")}:generateContent")
                        .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .addHeader("x-goog-api-key", apiKey.apiKey)
                        .build()

                    val (httpCode, isSuccess, bodyStr) = okHttp.newCall(request).execute().use { resp ->
                        Triple(resp.code, resp.isSuccessful, resp.body?.string().orEmpty())
                    }
                    if (!isSuccess) throw GeminiApiException(httpCode, bodyStr)

                    val root = json.parseToJsonElement(bodyStr).jsonObject
                    val parts = root["candidates"]?.jsonArray?.firstOrNull()
                        ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray
                        ?: throw GeminiApiException(422, "لم يتم إرجاع صورة")

                    for (partEl in parts) {
                        val inlineData = partEl.jsonObject["inlineData"]?.jsonObject ?: continue
                        val dataB64 = inlineData["data"]?.jsonPrimitive?.content ?: continue
                        val bytes = Base64.decode(dataB64, Base64.DEFAULT)
                        outputFile.parentFile?.mkdirs()
                        FileOutputStream(outputFile).use { it.write(bytes) }
                        return@runWithKeyFailover outputFile
                    }
                    throw GeminiApiException(422, "لم يحتوِ الرد على بيانات صورة")
                }
                if (res.isSuccess) return@withContext res
                lastError = res.exceptionOrNull()
            }
            Result.failure(lastError ?: Exception("تعذر توليد الصورة عبر النماذج المتوفرة"))
        }

    suspend fun attachmentToSafeParts(
        item: AttachmentItem,
        apiKeyForLargeUpload: String?,
        isRecentTurn: Boolean,
        onUploadProgress: ((String, String) -> Unit)? = null,
        onFileUriObtained: (suspend (attId: String, fileUri: String) -> Unit)? = null
    ): List<JsonObject> = withContext(Dispatchers.IO) {
        onUploadProgress?.invoke(item.id, "جاري تحليل ${item.displayName}...")
        val prepared = fileIngestionEngine.prepareAttachment(item, isRecentTurn)
        when (prepared) {
            is FileIngestionEngine.PreparedAttachmentPayload.TextDescription -> {
                onUploadProgress?.invoke(item.id, "تم")
                listOf(buildJsonObject { put("text", prepared.text) })
            }

            is FileIngestionEngine.PreparedAttachmentPayload.ExistingFileUri -> {
                onUploadProgress?.invoke(item.id, "تم")
                listOf(
                    buildJsonObject { put("text", prepared.caption) },
                    buildJsonObject {
                        put("fileData", buildJsonObject {
                            put("mimeType", prepared.mimeType)
                            put("fileUri", prepared.fileUri)
                        })
                    }
                )
            }

            is FileIngestionEngine.PreparedAttachmentPayload.NativeInline -> {
                onUploadProgress?.invoke(item.id, "جاري التجهيز...")
                val b64 = Base64.encodeToString(prepared.file.readBytes(), Base64.NO_WRAP)
                onUploadProgress?.invoke(item.id, "تم")
                listOf(
                    buildJsonObject { put("text", prepared.caption) },
                    buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", prepared.mimeType)
                            put("data", b64)
                        })
                    }
                )
            }

            is FileIngestionEngine.PreparedAttachmentPayload.NeedsFilesApiUpload -> {
                if (apiKeyForLargeUpload != null) {
                    onUploadProgress?.invoke(item.id, "جاري رفع الملف الكبير لـ Gemini...")
                    val uploadedUri = uploadFileResumable(
                        file = prepared.file,
                        mimeType = prepared.mimeType,
                        displayName = item.displayName,
                        apiKey = apiKeyForLargeUpload
                    )
                    if (uploadedUri != null) {
                        onFileUriObtained?.invoke(item.id, uploadedUri)
                        onUploadProgress?.invoke(item.id, "تم")
                        return@withContext listOf(
                            buildJsonObject { put("text", prepared.fallbackDescription) },
                            buildJsonObject {
                                put("fileData", buildJsonObject {
                                    put("mimeType", prepared.mimeType)
                                    put("fileUri", uploadedUri)
                                })
                            }
                        )
                    }
                }
                onUploadProgress?.invoke(item.id, "تم")
                listOf(buildJsonObject { put("text", prepared.fallbackDescription) })
            }
        }
    }

    private suspend fun uploadFileResumable(
        file: File,
        mimeType: String,
        displayName: String,
        apiKey: String
    ): String? {
        if (!file.isFile || file.length() > 1_900_000_000L) return null
        return runCatching {
            val startMetadata = buildJsonObject {
                put("file", buildJsonObject { put("displayName", displayName) })
            }.toString()

            val startReq = Request.Builder()
                .url(uploadUrl())
                .post(startMetadata.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .addHeader("x-goog-api-key", apiKey)
                .addHeader("X-Goog-Upload-Protocol", "resumable")
                .addHeader("X-Goog-Upload-Command", "start")
                .addHeader("X-Goog-Upload-Header-Content-Length", file.length().toString())
                .addHeader("X-Goog-Upload-Header-Content-Type", mimeType)
                .build()

            val uploadSessionUrl = okHttp.newCall(startReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.header("X-Goog-Upload-URL")
            } ?: return null

            val uploadReq = Request.Builder()
                .url(uploadSessionUrl)
                .post(file.asRequestBody(mimeType.toMediaType()))
                .addHeader("X-Goog-Upload-Offset", "0")
                .addHeader("X-Goog-Upload-Command", "upload, finalize")
                .build()

            val fileObj = okHttp.newCall(uploadReq).execute().use { resp ->
                val str = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return null
                json.parseToJsonElement(str).jsonObject["file"]?.jsonObject
            } ?: return null

            val uri = fileObj["uri"]?.jsonPrimitive?.content ?: return null
            val name = fileObj["name"]?.jsonPrimitive?.content ?: return uri
            var state = fileObj["state"]?.jsonPrimitive?.content ?: "ACTIVE"

            var polls = 0
            while (state == "PROCESSING" && polls < 24) {
                delay(1500L)
                polls++
                val checkReq = Request.Builder()
                    .url("${baseUrl()}/$name")
                    .get()
                    .addHeader("x-goog-api-key", apiKey)
                    .build()
                okHttp.newCall(checkReq).execute().use { r ->
                    if (r.isSuccessful) {
                        val obj = json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject
                        state = obj["state"]?.jsonPrimitive?.content ?: "ACTIVE"
                    }
                }
            }
            if (state == "FAILED") null else uri
        }.getOrNull()
    }

    suspend fun fetchWebpageText(url: String): Result<String> = withContext(Dispatchers.IO) {
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            return@withContext Result.failure(IllegalArgumentException("الرابط غير صالح: $url"))
        }

        try {
            val req = Request.Builder()
                .url(cleanUrl)
                .get()
                .addHeader("User-Agent", BROWSER_UA)
                .addHeader("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,application/json;q=0.9,*/*;q=0.8")
                .addHeader("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
                .addHeader("Cache-Control", "no-cache")
                .addHeader("Upgrade-Insecure-Requests", "1")
                .build()

            val outcome = okHttp.newCall(req).execute().use { resp ->
                val code = resp.code
                val contentType = resp.header("Content-Type")?.lowercase().orEmpty()
                val rawBody = if (code in 200..299 && !contentType.contains("application/pdf")) {
                    resp.body?.string().orEmpty()
                } else {
                    ""
                }
                Triple(code, contentType, rawBody)
            }

            val (code, contentType, raw) = outcome

            if (code in 400..599) {
                if (code == 403 || code == 406 || code == 429 || code == 503 || code == 520 || code == 521) {
                    val rendered = googleSearcher.fetchRenderedWebpage(cleanUrl)
                    if (rendered.isSuccess) return@withContext rendered
                }
                return@withContext Result.failure(Exception("تعذر فتح الرابط: HTTP $code"))
            }

            if (contentType.contains("application/pdf")) {
                return@withContext Result.success(
                    "الرابط يشير إلى ملف PDF ($cleanUrl). استخدم download_and_send_file أو حمّله إلى workspace ثم اقرأه بأداة parse_document."
                )
            }

            if (contentType.contains("application/json") ||
                contentType.contains("text/plain") ||
                contentType.contains("text/csv") ||
                contentType.contains("application/xml") ||
                contentType.contains("text/xml")
            ) {
                return@withContext Result.success(raw.take(36_000))
            }

            val rawLower = raw.lowercase()
            val looksBlockedOrChallenge = rawLower.contains("just a moment") ||
                rawLower.contains("cf-browser-verification") ||
                rawLower.contains("enable javascript and cookies") ||
                rawLower.contains("checking your browser")

            val title = Regex("<title[^>]*>([\\s\\S]*?)</title>", RegexOption.IGNORE_CASE)
                .find(raw)?.groupValues?.get(1)
                ?.let { decodeHtmlEntities(it).trim() }.orEmpty()

            val stripped = raw
                .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("<noscript[^>]*>[\\s\\S]*?</noscript>", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("<svg[^>]*>[\\s\\S]*?</svg>", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("</?(p|div|br|li|h[1-6]|tr|section|article)[^>]*>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("<[^>]+>"), " ")
                .let { decodeHtmlEntities(it) }
                .replace(Regex("[ \\t]+"), " ")
                .replace(Regex("\\n{3,}"), "\n\n")
                .trim()

            val looksLikeSpa = stripped.length < 320 && (
                rawLower.contains("id=\"root\"") ||
                    rawLower.contains("id=\"app\"") ||
                    rawLower.contains("__next_data__") ||
                    rawLower.contains("<script")
                )

            if (looksBlockedOrChallenge || looksLikeSpa || stripped.length < 100) {
                val rendered = googleSearcher.fetchRenderedWebpage(cleanUrl)
                if (rendered.isSuccess) return@withContext rendered
            }

            if (stripped.isEmpty()) {
                return@withContext Result.failure(Exception("محتوى الصفحة فارغ."))
            }

            val extractedLinks = Regex("<a[^>]*href=\"(https?://[^\"]+)\"[^>]*>([\\s\\S]*?)</a>", RegexOption.IGNORE_CASE)
                .findAll(raw)
                .mapNotNull { m ->
                    val href = m.groupValues[1]
                    val label = decodeHtmlEntities(m.groupValues[2].replace(Regex("<[^>]+>"), "")).trim()
                    if (label.length >= 2) "• ${label.take(60)} -> $href" else null
                }
                .distinct()
                .take(18)
                .joinToString("\n")

            val finalOut = buildString {
                if (title.isNotBlank()) append("العنوان: $title\n")
                append("الرابط: $cleanUrl\n\n")
                append(stripped.take(28_000))
                if (extractedLinks.isNotBlank()) {
                    append("\n\n[أهم الروابط بالصفحة]:\n$extractedLinks")
                }
            }.trim()

            Result.success(finalOut)
        } catch (e: Exception) {
            val renderedFallback = googleSearcher.fetchRenderedWebpage(cleanUrl)
            if (renderedFallback.isSuccess) renderedFallback else Result.failure(e)
        }
    }

    suspend fun downloadUrlToFile(url: String, targetFile: File): Result<Pair<File, String>> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .addHeader("User-Agent", BROWSER_UA)
                    .build()
                okHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(Exception("فشل التنزيل: HTTP ${resp.code}"))
                    }
                    val mime = resp.header("Content-Type")?.substringBefore(";")?.trim()
                        ?: "application/octet-stream"
                    val body = resp.body ?: return@withContext Result.failure(Exception("ملف فارغ"))
                    targetFile.parentFile?.mkdirs()
                    body.byteStream().use { input ->
                        FileOutputStream(targetFile).use { output ->
                            input.copyTo(output, 64 * 1024)
                        }
                    }
                    Result.success(targetFile to mime)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun convertHistoryToContents(
        history: List<ChatMessageEntity>,
        currentApiKey: String?,
        contextTokenLimit: Int = 1_000_000,
        onUploadProgress: ((String, String) -> Unit)? = null
    ): JsonArray {
        val safeBudget = contextTokenLimit.coerceIn(4_096, 2_000_000)
        var usedEstimatedTokens = 0
        val selectedReversed = mutableListOf<ChatMessageEntity>()

        for (i in history.indices.reversed()) {
            val msg = history[i]
            val msgTokens = (msg.text.length / 3) + 64
            if (selectedReversed.isNotEmpty() && usedEstimatedTokens + msgTokens > safeBudget) {
                break
            }
            usedEstimatedTokens += msgTokens
            selectedReversed.add(msg)
        }

        val ordered = selectedReversed.asReversed()
        val keepFullAttachmentsFromIndex = (ordered.size - 3).coerceAtLeast(0)

        return buildJsonArray {
            ordered.forEachIndexed { idx, msg ->
                if (msg.role == "model" && !msg.rawModelPartsJson.isNullOrBlank()) {
                    try {
                        val rawParts = json.parseToJsonElement(msg.rawModelPartsJson).jsonArray
                        val nonFunctionParts = rawParts.filter { it.jsonObject["functionCall"] == null }
                        if (nonFunctionParts.isNotEmpty()) {
                            add(buildJsonObject {
                                put("role", "model")
                                put("parts", JsonArray(nonFunctionParts))
                            })
                            return@forEachIndexed
                        }
                    } catch (_: Exception) {
                    }
                }

                val partsList = mutableListOf<JsonElement>()
                val attachments = runCatching {
                    json.decodeFromString<List<AttachmentItem>>(msg.attachmentsJson)
                }.getOrDefault(emptyList()).toMutableList()

                var attsModified = false
                val isRecentTurn = idx >= keepFullAttachmentsFromIndex

                attachments.forEachIndexed { attIdx, att ->
                    val safeParts = attachmentToSafeParts(
                        item = att,
                        apiKeyForLargeUpload = currentApiKey,
                        isRecentTurn = isRecentTurn,
                        onUploadProgress = if (idx == ordered.lastIndex) onUploadProgress else null,
                        onFileUriObtained = { _, uri ->
                            attachments[attIdx] = att.copy(geminiFileUri = uri)
                            attsModified = true
                        }
                    )
                    partsList.addAll(safeParts)
                }

                if (attsModified) {
                    runCatching {
                        chatMessageDao.updateAttachmentsJson(msg.id, json.encodeToString(attachments))
                    }
                }

                if (msg.text.isNotBlank()) {
                    partsList.add(buildJsonObject { put("text", msg.text) })
                }
                if (partsList.isNotEmpty()) {
                    add(buildJsonObject {
                        put("role", if (msg.role == "model") "model" else "user")
                        put("parts", JsonArray(partsList))
                    })
                }
            }
        }
    }

    private suspend fun <T> runWithKeyFailover(
        modelId: String,
        onStatusUpdate: ((String) -> Unit)? = null,
        block: suspend (ApiKeyEntity) -> T
    ): Result<T> {
        val allKeysCount = keyManager.getAllKeysOnce().size
        if (allKeysCount == 0) {
            return Result.failure(IllegalStateException("لا توجد مفاتيح Gemini API محفوظة. أضف مفتاحاً واحداً أو أكثر من الإعدادات."))
        }

        val triedIds = mutableSetOf<Long>()
        val maxIterations = allKeysCount.coerceIn(1, 150) + 12
        var lastException: Exception? = null
        var serverOverloadCount = 0
        var serverBackoffPasses = 0
        var networkBackoffPasses = 0
        val maxServerBackoffPasses = 5
        val maxNetworkBackoffPasses = 5
        val backoffScheduleMs = longArrayOf(3_000L, 7_000L, 14_000L, 25_000L, 45_000L)

        for (iter in 0 until maxIterations) {
            val selected = keyManager.selectBestKey(modelId, triedIds)
            if (selected == null) {
                val waitMs = keyManager.getShortestCooldownRemainingMs(modelId, triedIds)
                if (waitMs in 1..15_000L) {
                    onStatusUpdate?.invoke("انتظار قصير لتخفيف الضغط (${(waitMs / 1000L).coerceAtLeast(1)}ث)...")
                    delay(waitMs + 150L)
                    continue
                }
                if (lastException is GeminiApiException &&
                    (lastException as GeminiApiException).httpCode >= 500 &&
                    serverBackoffPasses < maxServerBackoffPasses
                ) {
                    val baseDelay = backoffScheduleMs[serverBackoffPasses.coerceIn(0, backoffScheduleMs.lastIndex)]
                    serverBackoffPasses++
                    val backoffMs = baseDelay + Random.nextLong(300L, 1200L)
                    onStatusUpdate?.invoke("تعذّر الرد بسبب ضغط الخادم — سأحاول مجدداً خلال ${backoffMs / 1000L}ث (محاولة $serverBackoffPasses من $maxServerBackoffPasses)...")
                    delay(backoffMs)
                    triedIds.clear()
                    continue
                }
                break
            }

            triedIds.add(selected.id)
            try {
                val result = block(selected)
                keyManager.markSuccess(selected.id, modelId)
                return Result.success(result)
            } catch (e: GeminiApiException) {
                lastException = e
                keyManager.reportError(selected, modelId, e.httpCode, e.message ?: "")

                if (e.httpCode >= 500) {
                    serverOverloadCount++
                    if (serverOverloadCount >= minOf(allKeysCount, 3) && serverBackoffPasses < maxServerBackoffPasses) {
                        val baseDelay = backoffScheduleMs[serverBackoffPasses.coerceIn(0, backoffScheduleMs.lastIndex)]
                        serverBackoffPasses++
                        serverOverloadCount = 0
                        val backoffMs = baseDelay + Random.nextLong(300L, 1200L)
                        onStatusUpdate?.invoke("تعذّر الرد بسبب ضغط على السيرفر (${e.httpCode}) — سأعيد المحاولة خلال ${backoffMs / 1000L}ث (محاولة $serverBackoffPasses من $maxServerBackoffPasses)...")
                        delay(backoffMs)
                        triedIds.clear()
                        continue
                    } else if (serverOverloadCount >= minOf(allKeysCount, 3) && serverBackoffPasses >= maxServerBackoffPasses) {
                        break
                    } else {
                        delay(Random.nextLong(500L, 1100L))
                        continue
                    }
                }

                val shouldRotate = e.httpCode == 429 || e.httpCode == 401 || e.httpCode == 403
                if (!shouldRotate) {
                    return Result.failure(GeminiApiException(e.httpCode, formatFriendlyApiError(modelId, e, allKeysCount)))
                }
                delay(150L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastException = e
                val lower = (e.message ?: e.javaClass.simpleName).lowercase()
                val isNetDrop = lower.contains("timeout") ||
                    lower.contains("unable to resolve") ||
                    lower.contains("reset") ||
                    lower.contains("eof") ||
                    lower.contains("broken pipe") ||
                    lower.contains("connect") ||
                    lower.contains("network") ||
                    lower.contains("ssl") ||
                    lower.contains("socket") ||
                    e is java.io.IOException
                if (isNetDrop && networkBackoffPasses < maxNetworkBackoffPasses) {
                    val baseDelay = backoffScheduleMs[networkBackoffPasses.coerceIn(0, backoffScheduleMs.lastIndex)]
                    networkBackoffPasses++
                    val backoffMs = baseDelay + Random.nextLong(300L, 1200L)
                    onStatusUpdate?.invoke("ضعف أو انقطاع في الإنترنت — سأعيد الاتصال خلال ${backoffMs / 1000L}ث (محاولة $networkBackoffPasses من $maxNetworkBackoffPasses)...")
                    delay(backoffMs)
                    triedIds.remove(selected.id)
                    continue
                }
                return Result.failure(e)
            }
        }

        val friendlyErr = formatFriendlyApiError(modelId, lastException, allKeysCount)
        val finalCode = (lastException as? GeminiApiException)?.httpCode ?: 503
        return Result.failure(GeminiApiException(finalCode, friendlyErr))
    }

    private fun formatFriendlyApiError(modelId: String, lastException: Exception?, keysCount: Int): String {
        val raw = lastException?.message.orEmpty()
        val apiMsg = try {
            json.parseToJsonElement(raw).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content
        } catch (_: Exception) {
            null
        } ?: raw

        val lower = raw.lowercase()
        val cleanModel = modelId.removePrefix("models/")
        val httpCode = (lastException as? GeminiApiException)?.httpCode ?: 0
        val isKnownFreeModel = FREE_TIER_MODEL_HINTS.any { cleanModel.equals(it, ignoreCase = true) }

        return when {
            httpCode == 400 && (lower.contains("unsupported mime") || lower.contains("mime type")) -> {
                "صيغة أحد المرفقات القديمة لم تكن مدعومة مباشرة في Gemini ($apiMsg). تمت تهيئة المحوّل التلقائي للملفات — اضغط «استكمال العمل» الآن وسيتم فحصه وتعديله بسلاسة."
            }
            httpCode == 400 && (lower.contains("token") || lower.contains("too large") || lower.contains("exceeds")) -> {
                "حجم الطلب أو الملف تجاوز حد السياق المتاح لـ ($cleanModel). سيعمل المساعد الآن على قراءة الملف على أجزاء صغيرة من مساحة العمل."
            }
            httpCode == 503 || lower.contains("high demand") || lower.contains("unavailable") -> {
                "النموذج ($cleanModel) يشهد ضغطاً مؤقتاً مرتفعاً في خوادم Google حالياً (Error 503).\n" +
                    "مفاتيحك الـ $keysCount سليمة ولم تُستهلك حصتها؛ أعد المحاولة بعد لحظات."
            }
            httpCode == 429 && (lower.contains("limit: 0") || lower.contains("limit:0") || lower.contains("billing")) -> {
                if (isKnownFreeModel) {
                    "أبلغ خادم Google عن (limit: 0) لنموذج ($cleanModel) على هذه المفاتيح ($apiMsg).\n" +
                        "جرّب التبديل مؤقتاً إلى gemini-3.8-flash أو gemini-3.6-flash."
                } else {
                    "النموذج ($cleanModel) غير متاح على الباقة المجانية لمفاتيحك الـ $keysCount.\n" +
                        "اختر نموذجاً مجانياً مثل: gemini-4-hydrogen أو gemini-3.8-flash أو gemini-3.6-flash أو gemini-3.5-flash-lite."
                }
            }
            httpCode == 429 -> {
                "تجاوز مؤقت لحد السرعة أو التوكن في الدقيقة (429) على ($cleanModel) عبر المفاتيح ($keysCount).\nالتفاصيل: $apiMsg"
            }
            else -> apiMsg.ifBlank { "تعذر الاتصال بـ Gemini عبر جميع المفاتيح ($keysCount)." }
        }
    }
}
