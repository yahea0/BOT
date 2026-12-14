package com.yahea.bot.network

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.yahea.bot.data.ApiKeyEntity
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotEntity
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
import java.net.URLEncoder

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
    private val googleSearcher: GoogleWebViewSearcher
) {
    companion object {
        const val PREF_CUSTOM_RELAY_URL = "custom_relay_base_url"
        private const val DEFAULT_HOST = "https://generativelanguage.googleapis.com"
        private const val INLINE_FILE_LIMIT_BYTES = 6L * 1024L * 1024L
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
                compareByDescending<GeminiModelEntity> { it.modelId == "gemini-3.8-flash" }
                    .thenByDescending { it.modelId == "gemini-4-hydrogen" }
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
        onStreamProgress: (liveThoughts: String, liveAnswer: String) -> Unit
    ): Result<GeminiGenerationResult> = withContext(Dispatchers.IO) {
        val cleanModelId = bot.modelId.removePrefix("models/")
        val modelMeta = modelDao.getById(cleanModelId)
        val isGemma = cleanModelId.lowercase().contains("gemma")

        runWithKeyFailover(modelId = cleanModelId) { apiKey ->
            var useServerSearch = enableNativeSearch &&
                !isGemma &&
                !keyManager.isNativeSearchKnownUnsupported(apiKey.id)
            var downgradeThinkingOnce = false
            var stripToolsForGemma = isGemma
            var lastException: GeminiApiException? = null

            for (attempt in 0..3) {
                val payload = buildGenerateContentPayload(
                    bot = bot,
                    modelMeta = modelMeta,
                    contents = contents,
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

                if (useServerSearch && (httpCode == 400 || httpCode == 429)) {
                    val isBareSearchQuota429 = httpCode == 429 &&
                        !lower.contains("perminute") &&
                        !lower.contains("per_minute") &&
                        !lower.contains("requestsperday")
                    val isSearch400 = httpCode == 400 && (
                        lower.contains("include_server_side_tool_invocations") ||
                            lower.contains("multiple tools") ||
                            lower.contains("search tool") ||
                            lower.contains("google_search") ||
                            lower.contains("built-in")
                        )

                    if (isBareSearchQuota429 || isSearch400) {
                        useServerSearch = false
                        keyManager.markNativeSearchUnsupported(apiKey.id)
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
                        } else if (part["thoughtSignature"] != null && !isThought) {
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

        // إذا انقطع البث تماماً دون أي نص أو أداة أو reason، فشل اتصال واضح لتتم إعادة المحاولة فوراً
        if (finalAnswer.isEmpty() && calls.isEmpty() && lastFinishReason == null && finalThoughts == null) {
            throw GeminiApiException(503, "انقطع اتصال البث الحي على الشبكة البطيئة؛ جاري الإعادة...")
        }

        val effectiveFinishReason = when {
            lastFinishReason != null -> lastFinishReason
            calls.isNotEmpty() -> "STOP"
            else -> "INCOMPLETE_STREAM" // انقطع منتصف الإجابة على الـ 3G -> AgentEngine سيكمل الإجابة تلقائياً!
        }

        val finalRawParts = mutableListOf<JsonObject>()
        if (finalAnswer.isNotEmpty() && collectedRawParts.none { it["text"] != null }) {
            finalRawParts.add(buildJsonObject { put("text", finalAnswer) })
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
                val maxOut = (modelMeta?.outputTokenLimit ?: 65536).coerceIn(8192, 131072)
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

    /**
     * بحث قوي متعدد الطبقات عبر محرك Google العالمي بحسابك الشخصي + Gemini Grounding + احتياط فوري
     */
    suspend fun groundedWebSearch(query: String, preferredModelId: String): Result<Pair<String, List<GroundingSource>>> =
        withContext(Dispatchers.IO) {
            // 1) إذا لم يكن حساب البحث المجاني محظوراً من Native Google Search على Gemini، نجرب بسرعة على مفتاح واحد فقط
            val keys = keyManager.getAllKeysOnce()
            val nativeSearchCandidate = keys.firstOrNull {
                it.status != "INVALID" && !keyManager.isNativeSearchKnownUnsupported(it.id)
            }
            if (nativeSearchCandidate != null) {
                val m = preferredModelId.removePrefix("models/")
                    .takeIf { it.contains("2.5") || !it.contains("3") } ?: "gemini-2.5-flash-lite"
                val quickNative = runCatching {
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
                        .url("${baseUrl()}/models/$m:generateContent")
                        .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .addHeader("x-goog-api-key", nativeSearchCandidate.apiKey)
                        .build()
                    val (code, ok, bodyStr) = okHttp.newCall(req).execute().use { r ->
                        Triple(r.code, r.isSuccessful, r.body?.string().orEmpty())
                    }
                    if (!ok) {
                        if (code == 429 || code == 400) keyManager.markNativeSearchUnsupported(nativeSearchCandidate.id)
                        throw GeminiApiException(code, bodyStr)
                    }
                    val parsed = parseGenerateResponse(bodyStr, nativeSearchCandidate.label)
                    parsed.text to parsed.groundingSources
                }
                if (quickNative.isSuccess) return@withContext quickNative
            }

            // 2) بحث Google العالمي الحقيقي عبر WebView باستخدام جلسة حساب جوجل الشخصي للمستخدم
            val googleWebRes = googleSearcher.searchGoogle(query)
            if (googleWebRes.isSuccess) {
                return@withContext googleWebRes
            }

            // 3) احتياط فوري متعدد المصادر (DuckDuckGo + Wikipedia + Google News)
            directWebSearchFallback(query)
        }

    private fun directWebSearchFallback(query: String): Result<Pair<String, List<GroundingSource>>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val collectedSources = mutableListOf<GroundingSource>()
        val summaryBuilder = StringBuilder()

        // أ) DuckDuckGo HTML
        try {
            val req = Request.Builder()
                .url("https://html.duckduckgo.com/html/?q=$encoded")
                .get()
                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
                .build()
            val html = okHttp.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
            }
            if (html.isNotBlank()) {
                val linkRegex = Regex("<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>")
                val snippetRegex = Regex("<a[^>]*class=\"result__snippet\"[^>]*>([\\s\\S]*?)</a>")
                val links = linkRegex.findAll(html).toList()
                val snippets = snippetRegex.findAll(html).toList()
                for (i in 0 until minOf(links.size, 7)) {
                    val rawUrl = links[i].groupValues[1].replace("&amp;", "&")
                    val cleanTitle = links[i].groupValues[2].replace(Regex("<[^>]+>"), "").trim()
                    val cleanSnippet = snippets.getOrNull(i)?.groupValues?.get(1)
                        ?.replace(Regex("<[^>]+>"), "")?.trim().orEmpty()
                    if (cleanTitle.isNotEmpty() && rawUrl.startsWith("http")) {
                        collectedSources.add(GroundingSource(cleanTitle, rawUrl))
                        summaryBuilder.append("• $cleanTitle\n  $cleanSnippet\n  $rawUrl\n\n")
                    }
                }
            }
        } catch (_: Exception) {
        }

        // ب) Google News RSS
        if (collectedSources.size < 3) {
            try {
                val rssReq = Request.Builder()
                    .url("https://news.google.com/rss/search?q=$encoded&hl=ar&gl=EG&ceid=EG:ar")
                    .get()
                    .addHeader("User-Agent", "Mozilla/5.0")
                    .build()
                val xml = okHttp.newCall(rssReq).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
                val itemRegex = Regex("<item>[\\s\\S]*?<title>([\\s\\S]*?)</title>[\\s\\S]*?<link>([\\s\\S]*?)</link>[\\s\\S]*?</item>")
                for (m in itemRegex.findAll(xml).take(6)) {
                    val title = m.groupValues[1].replace("<![CDATA[", "").replace("]]>", "").trim()
                    val link = m.groupValues[2].trim()
                    if (title.isNotEmpty() && link.startsWith("http")) {
                        collectedSources.add(GroundingSource(title, link))
                        summaryBuilder.append("• $title\n  $link\n\n")
                    }
                }
            } catch (_: Exception) {
            }
        }

        // ج) Wikipedia API العربي والإنجليزي
        if (collectedSources.isEmpty()) {
            for (lang in listOf("ar", "en")) {
                try {
                    val wikiReq = Request.Builder()
                        .url("https://$lang.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&format=json&utf8=1&srlimit=4")
                        .get()
                        .build()
                    val body = okHttp.newCall(wikiReq).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
                    if (body.isNotBlank()) {
                        val arr = json.parseToJsonElement(body).jsonObject["query"]?.jsonObject?.get("search")?.jsonArray
                        if (arr != null) {
                            for (el in arr) {
                                val title = el.jsonObject["title"]?.jsonPrimitive?.content ?: continue
                                val snippet = el.jsonObject["snippet"]?.jsonPrimitive?.content
                                    ?.replace(Regex("<[^>]+>"), "").orEmpty()
                                val url = "https://$lang.wikipedia.org/wiki/${URLEncoder.encode(title.replace(" ", "_"), "UTF-8")}"
                                collectedSources.add(GroundingSource(title, url))
                                summaryBuilder.append("• $title (Wikipedia)\n  $snippet\n  $url\n\n")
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
            Result.failure(Exception("تعذر الحصول على نتائج بحث؛ تأكد من اتصال الإنترنت أو سجل الدخول بحسابك من الإعدادات."))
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

    suspend fun attachmentToPartJson(
        item: AttachmentItem,
        apiKeyForLargeUpload: String?,
        skipHeavyMedia: Boolean = false,
        onUploadProgress: ((String, String) -> Unit)? = null
    ): JsonObject = withContext(Dispatchers.IO) {
        val file = File(item.localPath)
        if (!file.exists()) {
            return@withContext buildJsonObject {
                put("text", "[ملف مرفق: ${item.displayName}]")
            }
        }

        if (skipHeavyMedia && item.isImage) {
            return@withContext buildJsonObject {
                put("text", "[صورة سابقة تم تحليلها: ${item.displayName}]")
            }
        }

        if (item.geminiFileUri != null) {
            onUploadProgress?.invoke(item.id, "تم")
            return@withContext buildJsonObject {
                put("fileData", buildJsonObject {
                    put("mimeType", item.mimeType)
                    put("fileUri", item.geminiFileUri)
                })
            }
        }

        if (file.length() <= INLINE_FILE_LIMIT_BYTES) {
            onUploadProgress?.invoke(item.id, "جاري الإرسال...")
            val bytes = file.readBytes()
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            onUploadProgress?.invoke(item.id, "تم")
            return@withContext buildJsonObject {
                put("inlineData", buildJsonObject {
                    put("mimeType", item.mimeType)
                    put("data", b64)
                })
            }
        }

        if (apiKeyForLargeUpload != null) {
            onUploadProgress?.invoke(item.id, "جاري الرفع لـ Gemini...")
            val uploadedUri = uploadFileResumable(file, item.mimeType, item.displayName, apiKeyForLargeUpload)
            if (uploadedUri != null) {
                onUploadProgress?.invoke(item.id, "تم")
                return@withContext buildJsonObject {
                    put("fileData", buildJsonObject {
                        put("mimeType", item.mimeType)
                        put("fileUri", uploadedUri)
                    })
                }
            }
        }

        if (item.mimeType.startsWith("text/") || item.mimeType.contains("json") || item.mimeType.contains("html")) {
            val textSnippet = file.readText().take(180_000)
            onUploadProgress?.invoke(item.id, "تم")
            return@withContext buildJsonObject {
                put("text", "محتوى الملف (${item.displayName}):\n$textSnippet")
            }
        }

        onUploadProgress?.invoke(item.id, "تعذر الرفع")
        buildJsonObject {
            put("text", "[ملف كبير جداً: ${item.displayName}]")
        }
    }

    private suspend fun uploadFileResumable(
        file: File,
        mimeType: String,
        displayName: String,
        apiKey: String
    ): String? {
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
        while (state == "PROCESSING" && polls < 20) {
            delay(1200L)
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
        return uri
    }

    suspend fun fetchWebpageText(url: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(url)
                .get()
                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36")
                .build()
            okHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("HTTP ${resp.code}"))
                }
                val raw = resp.body?.string().orEmpty()
                val stripped = raw
                    .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                Result.success(stripped.take(24_000))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadUrlToFile(url: String, targetFile: File): Result<Pair<File, String>> =
        withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .get()
                    .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 13) Mobile")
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
                            input.copyTo(output)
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
        val keepImagesFromIndex = (ordered.size - 3).coerceAtLeast(0)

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
                val attachments = try {
                    json.decodeFromString<List<AttachmentItem>>(msg.attachmentsJson)
                } catch (_: Exception) {
                    emptyList()
                }
                val isRecentTurn = idx >= keepImagesFromIndex
                for (att in attachments) {
                    partsList.add(
                        attachmentToPartJson(
                            item = att,
                            apiKeyForLargeUpload = currentApiKey,
                            skipHeavyMedia = !isRecentTurn,
                            onUploadProgress = if (idx == ordered.lastIndex) onUploadProgress else null
                        )
                    )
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
        block: suspend (ApiKeyEntity) -> T
    ): Result<T> {
        val allKeysCount = keyManager.getAllKeysOnce().size
        if (allKeysCount == 0) {
            return Result.failure(IllegalStateException("لا توجد مفاتيح Gemini API محفوظة. أضف مفتاحاً واحداً أو أكثر من الإعدادات."))
        }

        val triedIds = mutableSetOf<Long>()
        val maxAttempts = allKeysCount.coerceIn(1, 150)
        var lastException: Exception? = null

        for (i in 0 until maxAttempts) {
            val selected = keyManager.selectBestKey(modelId, triedIds)
            if (selected == null) {
                val waitMs = keyManager.getShortestCooldownRemainingMs(modelId)
                if (waitMs in 1..15_000L && i == 0) {
                    delay(waitMs)
                    val retryKey = keyManager.selectBestKey(modelId, triedIds)
                    if (retryKey != null) {
                        triedIds.add(retryKey.id)
                        try {
                            val result = block(retryKey)
                            keyManager.markSuccess(retryKey.id, modelId)
                            return Result.success(result)
                        } catch (e: GeminiApiException) {
                            keyManager.reportError(retryKey, modelId, e.httpCode, e.message ?: "")
                            lastException = e
                            continue
                        }
                    }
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
                val shouldRotate = e.httpCode == 429 || e.httpCode == 401 || e.httpCode == 403 || e.httpCode >= 500
                if (!shouldRotate) {
                    return Result.failure(e)
                }
            } catch (e: Exception) {
                lastException = e
                return Result.failure(e)
            }
        }

        val friendlyErr = formatFriendlyApiError(modelId, lastException, allKeysCount)
        return Result.failure(IllegalStateException(friendlyErr))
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

        return when {
            lastException is GeminiApiException && lastException.httpCode == 429 &&
                (lower.contains("limit: 0") || (!lower.contains("perminute") && !lower.contains("requestsperday"))) -> {
                "النموذج ($cleanModel) غير متاح على الباقة المجانية لمفاتيحك الـ $keysCount (أو حصته 0 على هذه المفاتيح).\n" +
                    "اختر نموذجاً مجانياً مثل: gemini-3.8-flash أو gemini-4-hydrogen أو gemini-3.6-flash أو gemini-3.5-flash-lite."
            }
            lastException is GeminiApiException && lastException.httpCode == 429 -> {
                "استنفدت جميع المفاتيح ($keysCount) حد السرعة أو الحصة اليومية لنموذج ($cleanModel).\nالتفاصيل: $apiMsg"
            }
            else -> apiMsg.ifBlank { "تعذر الاتصال بـ Gemini عبر جميع المفاتيح ($keysCount)." }
        }
    }
}
