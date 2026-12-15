package com.yahea.bot.automation

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ChatMessageEntity
import com.yahea.bot.data.GroundingSource
import com.yahea.bot.data.PendingAttachment
import com.yahea.bot.data.ToolExecutionLog
import com.yahea.bot.network.GeminiApiClient
import com.yahea.bot.network.GeminiApiException
import com.yahea.bot.network.GeminiGenerationResult
import com.yahea.bot.network.GoogleWebViewSearcher
import com.yahea.bot.utils.FileUtils
import com.yahea.bot.voice.VoiceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class AgentUiState(
    val isRunning: Boolean = false,
    val statusText: String = "جاهز",
    val activeBotId: String? = null,
    val liveVisionActive: Boolean = false,
    val lastScreenSummaryTime: Long = 0L,
    val lastUsedKeyLabel: String? = null,
    val liveThoughtsText: String = "",
    val liveAnswerText: String = "",
    val liveToolLogs: List<ToolExecutionLog> = emptyList(),
    val uploadingAttachmentIds: Map<String, String> = emptyMap()
)

class AgentEngine(
    private val context: Context,
    private val database: BotDatabase,
    private val geminiClient: GeminiApiClient,
    private val voiceManager: VoiceManager,
    private val terminalExecutor: TerminalWorkspaceExecutor,
    private val googleSearcher: GoogleWebViewSearcher,
    private val json: Json
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentTaskJob: Job? = null
    private var liveVisionWatcherJob: Job? = null

    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    @Volatile
    private var latestLiveScreenWebPBase64: String? = null
    @Volatile
    private var latestLiveHierarchy: String? = null
    @Volatile
    private var latestLiveCapturedAt: Long = 0L

    fun setLiveVisionEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(liveVisionActive = enabled)
        if (enabled) {
            startLiveVisionWatcher()
        } else {
            liveVisionWatcherJob?.cancel()
            liveVisionWatcherJob = null
        }
    }

    private fun startLiveVisionWatcher() {
        if (liveVisionWatcherJob?.isActive == true) return
        liveVisionWatcherJob = scope.launch {
            var lastProcessedEvent = 0L
            while (isActive && _state.value.liveVisionActive) {
                val service = BotAccessibilityService.instance
                val eventTs = BotAccessibilityService.lastScreenEventMs.value
                val now = System.currentTimeMillis()
                if (service != null && (eventTs > lastProcessedEvent || now - latestLiveCapturedAt > 4000L)) {
                    lastProcessedEvent = eventTs
                    val bmp = service.captureScreenBitmap()
                    if (bmp != null) {
                        latestLiveScreenWebPBase64 = bitmapToUltraCompactWebPBase64(bmp)
                        bmp.recycle()
                    }
                    latestLiveHierarchy = service.dumpScreenHierarchyText()
                    latestLiveCapturedAt = System.currentTimeMillis()
                    _state.value = _state.value.copy(lastScreenSummaryTime = latestLiveCapturedAt)
                }
                delay(2000L)
            }
        }
    }

    fun sendUserPrompt(
        botId: String,
        userText: String,
        pendingAttachments: List<PendingAttachment> = emptyList(),
        attachCurrentScreenSnapshot: Boolean = false,
        speakResponseOverride: Boolean? = null
    ) {
        if (userText.isBlank() && pendingAttachments.isEmpty() && !attachCurrentScreenSnapshot) return

        currentTaskJob?.cancel()
        currentTaskJob = scope.launch {
            val bot = database.botDao().getById(botId) ?: return@launch
            val messageDao = database.chatMessageDao()
            val attachmentItems = pendingAttachments.map {
                AttachmentItem(
                    id = it.id,
                    localPath = it.localPath,
                    displayName = it.displayName,
                    mimeType = it.mimeType,
                    sizeBytes = it.sizeBytes,
                    isImage = it.isImage
                )
            }

            if (attachmentItems.isNotEmpty()) {
                _state.value = _state.value.copy(
                    uploadingAttachmentIds = attachmentItems.associate { it.id to "جاري التجهيز..." }
                )
            }

            val userMsg = ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                role = "user",
                text = userText.trim().ifEmpty { if (attachCurrentScreenSnapshot) "انظر إلى الشاشة الحالية وساعدني" else "تحليل المرفقات" },
                attachmentsJson = json.encodeToString(attachmentItems),
                timestampMs = System.currentTimeMillis()
            )
            messageDao.upsert(userMsg)

            executeAgentLoop(
                bot = bot,
                attachCurrentScreenSnapshot = attachCurrentScreenSnapshot || bot.liveVisionEnabled,
                speakResponse = speakResponseOverride ?: bot.voiceRepliesEnabled
            )
        }
    }

    fun retryMessage(botId: String, message: ChatMessageEntity) {
        currentTaskJob?.cancel()
        currentTaskJob = scope.launch {
            val bot = database.botDao().getById(botId) ?: return@launch
            val messageDao = database.chatMessageDao()

            if (message.role == "user") {
                val atts = try {
                    json.decodeFromString<List<AttachmentItem>>(message.attachmentsJson)
                } catch (_: Exception) {
                    emptyList()
                }
                if (atts.isNotEmpty()) {
                    _state.value = _state.value.copy(
                        uploadingAttachmentIds = atts.associate { it.id to "جاري إعادة الإرسال..." }
                    )
                }
                val clonedUser = message.copy(
                    id = UUID.randomUUID().toString(),
                    timestampMs = System.currentTimeMillis()
                )
                messageDao.upsert(clonedUser)
                executeAgentLoop(
                    bot = bot,
                    attachCurrentScreenSnapshot = bot.liveVisionEnabled,
                    speakResponse = bot.voiceRepliesEnabled
                )
            } else {
                messageDao.deleteById(message.id)
                executeAgentLoop(
                    bot = bot,
                    attachCurrentScreenSnapshot = bot.liveVisionEnabled,
                    speakResponse = bot.voiceRepliesEnabled
                )
            }
        }
    }

    fun startDirectVoiceCommand(botId: String) {
        voiceManager.startListening(
            onFinalResult = { spokenText ->
                sendUserPrompt(
                    botId = botId,
                    userText = spokenText,
                    attachCurrentScreenSnapshot = true,
                    speakResponseOverride = true
                )
            },
            onError = { errMsg ->
                _state.value = _state.value.copy(statusText = errMsg)
            }
        )
    }

    fun analyzeCurrentScreenImmediately(botId: String) {
        sendUserPrompt(
            botId = botId,
            userText = "شاهد الشاشة الحالية فوراً وأخبرني ما يحدث أو نفّذ ما يلزم إذا كان هناك خطأ أو مهمة واضحة.",
            attachCurrentScreenSnapshot = true,
            speakResponseOverride = true
        )
    }

    fun cancelCurrentRun() {
        currentTaskJob?.cancel()
        currentTaskJob = null
        voiceManager.stopListening()
        voiceManager.stopSpeaking()
        AgentForegroundService.stop(context)
        _state.value = _state.value.copy(
            isRunning = false,
            statusText = "تم الإيقاف",
            liveThoughtsText = "",
            liveAnswerText = "",
            liveToolLogs = emptyList(),
            uploadingAttachmentIds = emptyMap()
        )
    }

    private fun updateLiveStatus(text: String) {
        _state.value = _state.value.copy(statusText = text)
        AgentForegroundService.startOrUpdate(context, text)
    }

    private suspend fun executeAgentLoop(
        bot: BotEntity,
        attachCurrentScreenSnapshot: Boolean,
        speakResponse: Boolean
    ) {
        val messageDao = database.chatMessageDao()
        _state.value = _state.value.copy(
            isRunning = true,
            activeBotId = bot.id,
            statusText = "جاري تحضير السياق...",
            liveThoughtsText = "",
            liveAnswerText = "",
            liveToolLogs = emptyList()
        )
        AgentForegroundService.startOrUpdate(context, "بدأ العمل: ${bot.name}")

        try {
            val history = messageDao.getForBotOnce(bot.id)
            val anyValidKey = database.apiKeyDao().getAllOnce()
                .firstOrNull { k -> k.status != "INVALID" }?.apiKey

            val contentsMutable = geminiClient.convertHistoryToContents(
                history = history,
                currentApiKey = anyValidKey,
                contextTokenLimit = bot.contextTokenLimit,
                onUploadProgress = { attId, statusLabel ->
                    val currentMap = _state.value.uploadingAttachmentIds.toMutableMap()
                    if (statusLabel == "تم") {
                        currentMap.remove(attId)
                    } else {
                        currentMap[attId] = statusLabel
                    }
                    _state.value = _state.value.copy(uploadingAttachmentIds = currentMap)
                }
            ).toMutableList()

            _state.value = _state.value.copy(uploadingAttachmentIds = emptyMap())

            val accService = BotAccessibilityService.instance
            if ((attachCurrentScreenSnapshot || bot.liveVisionEnabled) && accService != null && contentsMutable.isNotEmpty()) {
                val now = System.currentTimeMillis()
                val screenB64: String?
                val hierarchy: String?

                if (latestLiveScreenWebPBase64 != null && now - latestLiveCapturedAt < 2500L) {
                    screenB64 = latestLiveScreenWebPBase64
                    hierarchy = latestLiveHierarchy
                } else {
                    updateLiveStatus("يرى الشاشة لحظياً...")
                    val bmp = accService.captureScreenBitmap()
                    screenB64 = bmp?.let {
                        val enc = bitmapToUltraCompactWebPBase64(it)
                        it.recycle()
                        enc
                    }
                    hierarchy = accService.dumpScreenHierarchyText()
                    latestLiveScreenWebPBase64 = screenB64
                    latestLiveHierarchy = hierarchy
                    latestLiveCapturedAt = System.currentTimeMillis()
                }

                if (screenB64 != null || !hierarchy.isNullOrBlank()) {
                    val lastUserObj = contentsMutable.last().jsonObject
                    val existingParts = lastUserObj["parts"]?.jsonArray?.toMutableList() ?: mutableListOf()
                    if (screenB64 != null) {
                        existingParts.add(buildJsonObject {
                            put("inlineData", buildJsonObject {
                                put("mimeType", "image/webp")
                                put("data", screenB64)
                            })
                        })
                    }
                    if (!hierarchy.isNullOrBlank()) {
                        existingParts.add(buildJsonObject {
                            put("text", "[الشاشة اللحظية الآن]\n$hierarchy")
                        })
                    }
                    contentsMutable[contentsMutable.lastIndex] = buildJsonObject {
                        put("role", lastUserObj["role"]?.jsonPrimitive?.content ?: "user")
                        put("parts", JsonArray(existingParts))
                    }
                }
            }

            val functionDeclarations = buildToolDeclarations(bot)
            val accumulatedToolLogs = mutableListOf<ToolExecutionLog>()
            val accumulatedThoughts = StringBuilder()
            val accumulatedSources = mutableListOf<GroundingSource>()
            val generatedAttachments = mutableListOf<AttachmentItem>()

            var activeModelId = bot.modelId
            var fallbackNoticeAdded = false
            var finalAnswerText = ""
            var lastRawParts = "[]"

            val maxAgentSteps = if (bot.phoneControlEnabled) 2500 else 60
            var emptyAfterToolsNudges = 0

            for (step in 1..maxAgentSteps) {
                updateLiveStatus(
                    if (step == 1) "جاري التفكير والبث الحي..." else "الخطوة #$step من المهمة..."
                )

                val compactedContents = compactAndPruneWorkingContext(contentsMutable, accumulatedToolLogs)
                val priorThoughts = accumulatedThoughts.toString()
                val activeBotForStep = if (activeModelId == bot.modelId) bot else bot.copy(modelId = activeModelId)

                val (turn, usedModelId) = executeStepWithSmartRecovery(
                    bot = activeBotForStep,
                    contents = compactedContents,
                    functionDeclarations = functionDeclarations,
                    priorThoughts = priorThoughts,
                    alreadyWrittenAnswer = ""
                )

                if (!usedModelId.equals(activeModelId, ignoreCase = true)) {
                    activeModelId = usedModelId
                    if (!fallbackNoticeAdded) {
                        fallbackNoticeAdded = true
                        accumulatedToolLogs.add(
                            ToolExecutionLog(
                                toolName = "auto_fallback",
                                summary = "تحويل تلقائي إلى ($usedModelId) بسبب الضغط المؤقت على (${bot.modelId})",
                                success = true
                            )
                        )
                        _state.value = _state.value.copy(liveToolLogs = accumulatedToolLogs.toList())
                    }
                }

                _state.value = _state.value.copy(lastUsedKeyLabel = turn.usedKeyLabel)

                if (!turn.thoughtsText.isNullOrBlank()) {
                    if (accumulatedThoughts.isNotEmpty()) accumulatedThoughts.append("\n\n")
                    accumulatedThoughts.append(turn.thoughtsText)
                    _state.value = _state.value.copy(liveThoughtsText = accumulatedThoughts.toString())
                }
                if (turn.groundingSources.isNotEmpty()) {
                    accumulatedSources.addAll(turn.groundingSources)
                }
                lastRawParts = turn.rawModelPartsJson

                if (turn.functionCalls.isEmpty()) {
                    if (turn.text.isBlank() && accumulatedToolLogs.isNotEmpty() && emptyAfterToolsNudges < 2) {
                        emptyAfterToolsNudges++
                        contentsMutable.add(buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray {
                                add(buildJsonObject {
                                    put("text", "قدّم الآن الإجابة النهائية الكاملة والواضحة للمستخدم بناءً على نتائج الخطوات والأدوات السابقة.")
                                })
                            })
                        })
                        continue
                    }

                    val activeBotForCont = if (activeModelId == bot.modelId) bot else bot.copy(modelId = activeModelId)
                    finalAnswerText = completeLongOrInterruptedAnswer(
                        bot = activeBotForCont,
                        baseContents = compactedContents,
                        firstTurn = turn,
                        accumulatedThoughts = accumulatedThoughts,
                        accumulatedSources = accumulatedSources
                    )
                    break
                }

                val modelPartsArray = json.parseToJsonElement(turn.rawModelPartsJson).jsonArray
                contentsMutable.add(buildJsonObject {
                    put("role", "model")
                    put("parts", modelPartsArray)
                })

                val responseParts = mutableListOf<JsonObject>()
                var pendingVisualCaptureB64: String? = null

                for (call in turn.functionCalls) {
                    val actionDesc = describeToolAction(call.name)
                    updateLiveStatus(actionDesc)

                    val execResult = executeSingleTool(
                        bot = bot,
                        name = call.name,
                        args = call.args,
                        generatedAttachments = generatedAttachments
                    )

                    val logEntry = ToolExecutionLog(
                        toolName = call.name,
                        summary = execResult.summary,
                        success = execResult.success
                    )
                    accumulatedToolLogs.add(logEntry)
                    _state.value = _state.value.copy(liveToolLogs = accumulatedToolLogs.toList())

                    if (execResult.freshScreenBase64 != null) {
                        pendingVisualCaptureB64 = execResult.freshScreenBase64
                    }

                    responseParts.add(buildJsonObject {
                        put("functionResponse", buildJsonObject {
                            put("name", call.name)
                            if (!call.id.isNullOrBlank()) {
                                put("id", call.id)
                            }
                            put("response", buildJsonObject {
                                put("success", execResult.success)
                                put("output", execResult.outputForModel)
                            })
                        })
                    })
                }

                if (pendingVisualCaptureB64 != null) {
                    responseParts.add(buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", "image/webp")
                            put("data", pendingVisualCaptureB64)
                        })
                    })
                }

                contentsMutable.add(buildJsonObject {
                    put("role", "user")
                    put("parts", JsonArray(responseParts))
                })

                if (step == maxAgentSteps && finalAnswerText.isBlank()) {
                    finalAnswerText = buildString {
                        append("تم تنفيذ ${accumulatedToolLogs.size} خطوة متتالية بنجاح. ملخص التنفيذ:\n")
                        accumulatedToolLogs.takeLast(25).forEachIndexed { idx, l ->
                            append("${idx + 1}. ${if (l.success) "✓" else "✕"} ${l.summary}\n")
                        }
                    }.trim()
                }
            }

            val finalText = finalAnswerText.ifBlank {
                if (accumulatedToolLogs.isNotEmpty()) {
                    "اكتملت المهمة (${accumulatedToolLogs.size} خطوة):\n" +
                        accumulatedToolLogs.joinToString("\n") { "• ${if (it.success) "✓" else "✕"} ${it.summary}" }
                } else {
                    "تم تنفيذ طلبك."
                }
            }

            val assistantMsg = ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                role = "model",
                text = finalText,
                thoughtsText = accumulatedThoughts.toString().trim().takeIf { it.isNotEmpty() },
                attachmentsJson = json.encodeToString(generatedAttachments),
                groundingSourcesJson = json.encodeToString(accumulatedSources.distinctBy { it.uri }),
                toolLogsJson = json.encodeToString(accumulatedToolLogs),
                rawModelPartsJson = lastRawParts,
                timestampMs = System.currentTimeMillis()
            )
            messageDao.upsert(assistantMsg)

            if (speakResponse && assistantMsg.text.isNotBlank()) {
                voiceManager.speak(assistantMsg.text)
            }

            AgentForegroundService.notifyTaskFinished(context, bot.name, assistantMsg.text)

            _state.value = _state.value.copy(
                isRunning = false,
                statusText = "جاهز",
                liveThoughtsText = "",
                liveAnswerText = "",
                liveToolLogs = emptyList(),
                uploadingAttachmentIds = emptyMap()
            )
        } catch (ce: CancellationException) {
            _state.value = _state.value.copy(
                isRunning = false,
                statusText = "تم الإيقاف",
                liveThoughtsText = "",
                liveAnswerText = "",
                liveToolLogs = emptyList(),
                uploadingAttachmentIds = emptyMap()
            )
            throw ce
        } catch (e: Exception) {
            val cleanErr = e.message?.trim().orEmpty().ifEmpty { "خطأ غير متوقع أثناء الاتصال." }
            val errMessage = ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                role = "model",
                text = cleanErr,
                timestampMs = System.currentTimeMillis()
            )
            messageDao.upsert(errMessage)
            AgentForegroundService.notifyTaskFinished(context, bot.name, cleanErr)
            _state.value = _state.value.copy(
                isRunning = false,
                statusText = "خطأ",
                liveThoughtsText = "",
                liveAnswerText = "",
                liveToolLogs = emptyList(),
                uploadingAttachmentIds = emptyMap()
            )
        } finally {
            AgentForegroundService.stop(context)
        }
    }

    private suspend fun executeStepWithSmartRecovery(
        bot: BotEntity,
        contents: JsonArray,
        functionDeclarations: JsonArray?,
        priorThoughts: String,
        alreadyWrittenAnswer: String
    ): Pair<GeminiGenerationResult, String> {
        val primaryRes = executeSingleModelWithNetworkRetry(
            bot = bot,
            contents = contents,
            functionDeclarations = functionDeclarations,
            priorThoughts = priorThoughts,
            alreadyWrittenAnswer = alreadyWrittenAnswer
        )

        if (primaryRes.isSuccess) {
            return primaryRes.getOrThrow() to bot.modelId
        }

        val primaryErr = primaryRes.exceptionOrNull()
        if (isFallbackEligibleError(primaryErr)) {
            val fallbackModels = buildFallbackModelChain(bot.modelId)
            for (altModel in fallbackModels) {
                updateLiveStatus("ضغط مرتفع على ${bot.modelId.removePrefix("models/")} — تحويل تلقائي إلى $altModel...")
                val altBot = bot.copy(modelId = altModel)
                val altRes = executeSingleModelWithNetworkRetry(
                    bot = altBot,
                    contents = contents,
                    functionDeclarations = functionDeclarations,
                    priorThoughts = priorThoughts,
                    alreadyWrittenAnswer = alreadyWrittenAnswer,
                    maxTransientNetRetries = 1
                )
                if (altRes.isSuccess) {
                    return altRes.getOrThrow() to altModel
                }
            }
        }

        throw (primaryErr ?: IllegalStateException("فشل الاتصال بالخادم"))
    }

    private suspend fun executeSingleModelWithNetworkRetry(
        bot: BotEntity,
        contents: JsonArray,
        functionDeclarations: JsonArray?,
        priorThoughts: String,
        alreadyWrittenAnswer: String,
        maxTransientNetRetries: Int = 2
    ): Result<GeminiGenerationResult> {
        var lastErr: Throwable? = null
        for (netTry in 0..maxTransientNetRetries) {
            val res = geminiClient.generateTurnStreaming(
                bot = bot,
                contents = contents,
                functionDeclarations = functionDeclarations,
                enableNativeSearch = bot.webSearchEnabled,
                systemInstructionText = buildDynamicSystemInstruction(bot),
                onStatusUpdate = { statusMsg -> updateLiveStatus(statusMsg) }
            ) { liveStepThoughts, liveStepAnswer ->
                val combinedThoughts = if (priorThoughts.isNotEmpty() && liveStepThoughts.isNotEmpty()) {
                    "$priorThoughts\n\n$liveStepThoughts"
                } else {
                    priorThoughts.ifEmpty { liveStepThoughts }
                }
                val combinedAns = if (alreadyWrittenAnswer.isNotEmpty()) {
                    "$alreadyWrittenAnswer$liveStepAnswer"
                } else {
                    liveStepAnswer
                }
                _state.value = _state.value.copy(
                    liveThoughtsText = combinedThoughts,
                    liveAnswerText = combinedAns
                )
            }

            if (res.isSuccess) return res
            lastErr = res.exceptionOrNull()
            val msg = lastErr?.message.orEmpty().lowercase()
            val isTransientNetwork = msg.contains("timeout") ||
                msg.contains("reset") ||
                msg.contains("eof") ||
                msg.contains("انقطع") ||
                msg.contains("broken pipe") ||
                msg.contains("unable to resolve")
            if (!isTransientNetwork || netTry == maxTransientNetRetries) break
            updateLiveStatus("إعادة تثبيت الاتصال بالشبكة...")
            delay(1600L * (netTry + 1))
        }
        return Result.failure(lastErr ?: IllegalStateException("فشل الاتصال بالشبكة"))
    }

    private fun isFallbackEligibleError(err: Throwable?): Boolean {
        if (err == null) return false
        val code = (err as? GeminiApiException)?.httpCode ?: 0
        if (code == 503 || code == 500 || code == 502 || code == 504 || code == 429) return true
        val lower = err.message.orEmpty().lowercase()
        return lower.contains("high demand") ||
            lower.contains("unavailable") ||
            lower.contains("overloaded") ||
            lower.contains("limit: 0") ||
            lower.contains("طلبًا مرتفعًا") ||
            lower.contains("ضغطاً مؤقتاً") ||
            lower.contains("429") ||
            lower.contains("503")
    }

    private suspend fun buildFallbackModelChain(primaryModelId: String): List<String> {
        val primaryClean = primaryModelId.removePrefix("models/").trim()
        val catalog = runCatching { database.geminiModelDao().getAllOnce() }.getOrDefault(emptyList())
        val catalogIds = catalog.map { it.modelId.removePrefix("models/") }

        val preferredFreeModels = listOf(
            "gemini-3.8-flash",
            "gemini-4-hydrogen",
            "gemini-3.6-flash",
            "gemini-3-flash-preview",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite"
        )

        val result = mutableListOf<String>()

        if (catalogIds.isNotEmpty()) {
            for (pref in preferredFreeModels) {
                if (!pref.equals(primaryClean, ignoreCase = true)) {
                    val match = catalogIds.firstOrNull { it.equals(pref, ignoreCase = true) }
                    if (match != null) result.add(match)
                }
            }
            for (id in catalogIds) {
                val low = id.lowercase()
                if (!id.equals(primaryClean, ignoreCase = true) &&
                    result.none { it.equals(id, ignoreCase = true) } &&
                    (low.contains("flash") || low.contains("hydrogen")) &&
                    !low.contains("image") &&
                    !low.contains("-tts") &&
                    !low.contains("live") &&
                    !low.contains("transcribe") &&
                    !low.contains("embedding") &&
                    !low.contains("robotics") &&
                    !low.contains("gemini-2.0") &&
                    !low.contains("gemini-2.5")
                ) {
                    result.add(id)
                }
            }
        }

        if (result.isEmpty()) {
            for (pref in preferredFreeModels) {
                if (!pref.equals(primaryClean, ignoreCase = true)) {
                    result.add(pref)
                }
            }
        }

        return result.distinct().take(3)
    }

    private suspend fun completeLongOrInterruptedAnswer(
        bot: BotEntity,
        baseContents: JsonArray,
        firstTurn: GeminiGenerationResult,
        accumulatedThoughts: StringBuilder,
        accumulatedSources: MutableList<GroundingSource>
    ): String {
        val stitched = StringBuilder(firstTurn.text)
        var currentTurn = firstTurn
        val workingContents = baseContents.toMutableList()

        for (contIdx in 1..8) {
            val reason = currentTurn.finishReason ?: "STOP"
            val needsContinuation = reason == "MAX_TOKENS" || reason == "INCOMPLETE_STREAM"
            if (!needsContinuation || stitched.isBlank()) break

            updateLiveStatus("متابعة كتابة الرد الطويل (${contIdx})...")
            val tailSnippet = stitched.toString().takeLast(160)

            workingContents.add(buildJsonObject {
                put("role", "model")
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", stitched.toString()) })
                })
            })
            workingContents.add(buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put(
                            "text",
                            "انقطع ردك مباشرة بعد:\n\"$tailSnippet\"\nأكمل فوراً من بعد آخر حرف توقفت عنده دون تكرار أي كلمة أو كود سبق كتابته، وأغلق أي كتل كود ``` مفتوحة في النهاية."
                        )
                    })
                })
            })

            val nextTurn = executeSingleModelWithNetworkRetry(
                bot = bot,
                contents = JsonArray(workingContents),
                functionDeclarations = null,
                priorThoughts = accumulatedThoughts.toString(),
                alreadyWrittenAnswer = stitched.toString(),
                maxTransientNetRetries = 1
            ).getOrNull() ?: break

            if (!nextTurn.thoughtsText.isNullOrBlank()) {
                if (accumulatedThoughts.isNotEmpty()) accumulatedThoughts.append("\n\n")
                accumulatedThoughts.append(nextTurn.thoughtsText)
            }
            if (nextTurn.groundingSources.isNotEmpty()) {
                accumulatedSources.addAll(nextTurn.groundingSources)
            }

            if (nextTurn.text.isBlank()) break
            stitched.append(nextTurn.text)
            _state.value = _state.value.copy(liveAnswerText = stitched.toString())
            currentTurn = nextTurn
        }

        return stitched.toString().trim()
    }

    private fun compactAndPruneWorkingContext(
        contents: List<JsonElement>,
        toolLogs: List<ToolExecutionLog>
    ): JsonArray {
        val compactedList: List<JsonElement> = if (contents.size > 28) {
            val head = contents.take(2)
            val tail = contents.takeLast(18)
            val compactedCount = toolLogs.size - 9
            val summaryText = if (compactedCount > 0) {
                val recentDigest = toolLogs.take(compactedCount).takeLast(25)
                    .joinToString(" -> ") { "${if (it.success) "✓" else "✕"} ${it.summary}" }
                "[ملخص التقدم التراكمي للخطوات السابقة (إجمالي ${toolLogs.size} خطوة حتى الآن): $recentDigest]"
            } else {
                "[تمت معالجة الخطوات السابقة بنجاح]"
            }
            val bridgeTurn = buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray { add(buildJsonObject { put("text", summaryText) }) })
            }
            head + bridgeTurn + tail
        } else {
            contents
        }

        val keepImagesFromIdx = (compactedList.size - 3).coerceAtLeast(0)
        val result = compactedList.mapIndexed { idx, el ->
            if (idx >= keepImagesFromIdx) {
                el
            } else {
                val obj = el.jsonObject
                val role = obj["role"]?.jsonPrimitive?.content ?: "user"
                val parts = obj["parts"]?.jsonArray
                if (role == "user" && parts != null && parts.any { it.jsonObject["inlineData"] != null }) {
                    val filteredParts = parts.map { part ->
                        val pObj = part.jsonObject
                        val inlineMime = pObj["inlineData"]?.jsonObject?.get("mimeType")?.jsonPrimitive?.content
                        if (inlineMime == "image/webp") {
                            buildJsonObject { put("text", "[لقطة شاشة سابقة تم تحليلها]") }
                        } else {
                            part
                        }
                    }
                    buildJsonObject {
                        put("role", role)
                        put("parts", JsonArray(filteredParts))
                    }
                } else {
                    el
                }
            }
        }
        return JsonArray(result)
    }

    private data class ToolExecOutput(
        val success: Boolean,
        val summary: String,
        val outputForModel: String,
        val freshScreenBase64: String? = null
    )

    private suspend fun executeSingleTool(
        bot: BotEntity,
        name: String,
        args: JsonObject,
        generatedAttachments: MutableList<AttachmentItem>
    ): ToolExecOutput {
        val acc = BotAccessibilityService.instance

        return when (name) {
            "capture_and_see_screen" -> {
                if (acc == null) return noAccessibilityError()
                val bmp = acc.captureScreenBitmap()
                val b64 = bmp?.let {
                    val enc = bitmapToUltraCompactWebPBase64(it)
                    it.recycle()
                    enc
                }
                val tree = acc.dumpScreenHierarchyText()
                ToolExecOutput(true, "رؤية الشاشة الحالية", tree, b64)
            }

            "tap_coordinates" -> {
                if (acc == null) return noAccessibilityError()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val ok = acc.tap(x, y)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "نقر على (${x.toInt()}, ${y.toInt()})", "نتيجة النقر: $ok\n$tree", b64)
            }

            "tap_normalized" -> {
                if (acc == null) return noAccessibilityError()
                val xNorm = args["x"]?.jsonPrimitive?.floatOrNull ?: 500f
                val yNorm = args["y"]?.jsonPrimitive?.floatOrNull ?: 500f
                val (ok, realPt) = acc.tapNormalized(xNorm, yNorm)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(
                    ok,
                    "نقر دقيق على (${realPt.first}, ${realPt.second})",
                    "نتيجة النقر عند (${realPt.first}, ${realPt.second}): $ok\n$tree",
                    b64
                )
            }

            "double_tap" -> {
                if (acc == null) return noAccessibilityError()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val ok = acc.doubleTap(x, y)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "نقر مزدوج (${x.toInt()}, ${y.toInt()})", "النتيجة: $ok\n$tree", b64)
            }

            "long_press" -> {
                if (acc == null) return noAccessibilityError()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val ok = acc.longPress(x, y)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "ضغط مطول (${x.toInt()}, ${y.toInt()})", "النتيجة: $ok\n$tree", b64)
            }

            "swipe_screen" -> {
                if (acc == null) return noAccessibilityError()
                val sx = args["start_x"]?.jsonPrimitive?.floatOrNull ?: 540f
                val sy = args["start_y"]?.jsonPrimitive?.floatOrNull ?: 1600f
                val ex = args["end_x"]?.jsonPrimitive?.floatOrNull ?: 540f
                val ey = args["end_y"]?.jsonPrimitive?.floatOrNull ?: 600f
                val dur = args["duration_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 340L
                val ok = acc.swipe(sx, sy, ex, ey, dur)
                delay(220L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "سحب الشاشة", "نتيجة السحب: $ok\n$tree", b64)
            }

            "click_by_text" -> {
                if (acc == null) return noAccessibilityError()
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val resMsg = acc.clickByText(text)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(resMsg.contains("نجاح") || resMsg.contains("الإحداثيات"), "نقر على: $text", "$resMsg\n$tree", b64)
            }

            "input_text" -> {
                if (acc == null) return noAccessibilityError()
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val replace = args["replace_existing"]?.jsonPrimitive?.booleanOrNull ?: true
                val submit = args["submit_enter"]?.jsonPrimitive?.booleanOrNull ?: false
                val resMsg = acc.inputText(text, replace, submit)
                delay(220L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(resMsg.contains("بنجاح"), "كتابة نص", "$resMsg\n$tree", b64)
            }

            "scroll_screen" -> {
                if (acc == null) return noAccessibilityError()
                val dir = args["direction"]?.jsonPrimitive?.content ?: "down"
                val ok = acc.scrollDirection(dir)
                delay(220L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "تمرير للـ $dir", "النتيجة: $ok\n$tree", b64)
            }

            "open_app" -> {
                if (acc == null) return noAccessibilityError()
                val appName = args["app_name"]?.jsonPrimitive?.content.orEmpty()
                val resMsg = acc.openAppByName(appName)
                delay(680L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(!resMsg.startsWith("لم أجد"), "فتح تطبيق: $appName", "$resMsg\n$tree", b64)
            }

            "list_installed_apps" -> {
                if (acc == null) return noAccessibilityError()
                val filter = args["filter_query"]?.jsonPrimitive?.content.orEmpty()
                val apps = acc.getInstalledLaunchableApps().filter {
                    filter.isBlank() ||
                        it.appName.contains(filter, ignoreCase = true) ||
                        it.packageName.contains(filter, ignoreCase = true)
                }.take(80)
                val txt = apps.joinToString("\n") { "${it.appName} -> ${it.packageName}" }
                ToolExecOutput(true, "قائمة التطبيقات (${apps.size})", txt.ifEmpty { "لا توجد نتائج" })
            }

            "global_action" -> {
                if (acc == null) return noAccessibilityError()
                val action = args["action"]?.jsonPrimitive?.content.orEmpty()
                val ok = acc.executeGlobalActionName(action)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "أمر النظام: $action", "النتيجة: $ok\n$tree", b64)
            }

            "wait_seconds" -> {
                val sec = (args["seconds"]?.jsonPrimitive?.intOrNull ?: 2).coerceIn(1, 20)
                delay(sec * 1000L)
                val (b64, tree) = if (acc != null) grabAfterAction(acc) else null to ""
                ToolExecOutput(true, "انتظار $sec ثانية", tree.ifEmpty { "انتهى الانتظار" }, b64)
            }

            "run_terminal_command" -> {
                val cmd = args["command"]?.jsonPrimitive?.content.orEmpty()
                val timeoutSec = args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 20
                val res = terminalExecutor.runShellCommand(cmd, timeoutSec)
                val outputStr = buildString {
                    append("ExitCode: ${res.exitCode}\n")
                    if (res.stdout.isNotBlank()) append("STDOUT:\n${res.stdout}\n")
                    if (res.stderr.isNotBlank()) append("STDERR:\n${res.stderr}\n")
                }.trim()
                ToolExecOutput(
                    res.exitCode == 0 && !res.timedOut,
                    "طرفية: ${cmd.take(40)}",
                    outputStr.ifEmpty { "تم التنفيذ (ExitCode 0)" }
                )
            }

            "run_javascript_eval" -> {
                val code = args["code"]?.jsonPrimitive?.content.orEmpty()
                val res = googleSearcher.executeJavaScript(code)
                res.fold(
                    onSuccess = { out -> ToolExecOutput(true, "تنفيذ كود JavaScript", out) },
                    onFailure = { err -> ToolExecOutput(false, "خطأ في تنفيذ JS", err.message ?: "خطأ") }
                )
            }

            "workspace_write_file" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val content = args["content"]?.jsonPrimitive?.content.orEmpty()
                val append = args["append"]?.jsonPrimitive?.booleanOrNull ?: false
                val res = terminalExecutor.writeWorkspaceFile(path, content, append)
                res.fold(
                    onSuccess = { f ->
                        ToolExecOutput(true, "كتابة ملف مشروع: $path", "تم حفظ الملف (${f.length()} بايت) في مساحة العمل: $path")
                    },
                    onFailure = { err ->
                        ToolExecOutput(false, "فشل حفظ الملف", err.message ?: "خطأ")
                    }
                )
            }

            "workspace_read_file" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val startLine = args["start_line"]?.jsonPrimitive?.intOrNull ?: 1
                val endLine = args["end_line"]?.jsonPrimitive?.intOrNull ?: 350
                val res = terminalExecutor.readWorkspaceFile(path, startLine, endLine)
                res.fold(
                    onSuccess = { content -> ToolExecOutput(true, "قراءة ملف: $path", content) },
                    onFailure = { err -> ToolExecOutput(false, "فشل قراءة الملف", err.message ?: "خطأ") }
                )
            }

            "workspace_list_files" -> {
                val subDir = args["sub_dir"]?.jsonPrimitive?.content.orEmpty()
                val files = terminalExecutor.listWorkspaceFiles(subDir)
                val rootPath = terminalExecutor.workspaceRoot.canonicalPath
                val listing = files.joinToString("\n") { f ->
                    val rel = f.canonicalPath.removePrefix(rootPath).trimStart('/')
                    "$rel (${f.length()} bytes)"
                }
                ToolExecOutput(true, "فحص ملفات مساحة العمل (${files.size})", listing.ifEmpty { "مساحة العمل فارغة حالياً." })
            }

            "workspace_send_file_to_chat" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val srcFile = terminalExecutor.resolveWorkspaceFile(path)
                if (srcFile == null || !srcFile.exists() || !srcFile.isFile) {
                    ToolExecOutput(false, "ملف غير موجود", "لم أجد الملف $path في مساحة العمل.")
                } else {
                    val id = UUID.randomUUID().toString()
                    val destFile = File(FileUtils.attachmentsDir(context), "${id}_${srcFile.name}")
                    srcFile.copyTo(destFile, overwrite = true)
                    val mime = FileUtils.guessMimeType(srcFile.name)
                    generatedAttachments.add(
                        AttachmentItem(
                            id = id,
                            localPath = destFile.absolutePath,
                            displayName = srcFile.name,
                            mimeType = mime,
                            sizeBytes = destFile.length(),
                            isImage = mime.startsWith("image/")
                        )
                    )
                    ToolExecOutput(true, "إرسال ملف من مساحة العمل: ${srcFile.name}", "تم إرسال ${srcFile.name} للمستخدم في المحادثة بنجاح.")
                }
            }

            "plan_task_steps" -> {
                val goal = args["goal"]?.jsonPrimitive?.content.orEmpty()
                val steps = args["steps"]?.jsonArray?.joinToString("\n") { "• ${it.jsonPrimitive.content}" }.orEmpty()
                ToolExecOutput(true, "تخطيط المهمة: ${goal.take(40)}", "تم تسجيل الخطة الهندسية:\n$steps")
            }

            "web_search" -> {
                val query = args["query"]?.jsonPrimitive?.content.orEmpty()
                val res = geminiClient.groundedWebSearch(query, bot.modelId)
                res.fold(
                    onSuccess = { (ans, sources) ->
                        val srcTxt = sources.joinToString("\n") { "- ${it.title}: ${it.uri}" }
                        ToolExecOutput(true, "بحث جوجل: $query", "$ans\n\nالمصادر:\n$srcTxt")
                    },
                    onFailure = { err ->
                        ToolExecOutput(false, "فشل البحث", err.message ?: "خطأ")
                    }
                )
            }

            "fetch_webpage" -> {
                val url = args["url"]?.jsonPrimitive?.content.orEmpty()
                val res = geminiClient.fetchWebpageText(url)
                res.fold(
                    onSuccess = { content -> ToolExecOutput(true, "قراءة رابط ويب", content) },
                    onFailure = { err -> ToolExecOutput(false, "فشل فتح الرابط", err.message ?: "خطأ") }
                )
            }

            "create_and_send_file" -> {
                val rawFilename = args["filename"]?.jsonPrimitive?.content ?: "document_${System.currentTimeMillis()}.txt"
                val content = args["content"]?.jsonPrimitive?.content.orEmpty()
                val format = args["format"]?.jsonPrimitive?.content?.lowercase()
                    ?: rawFilename.substringAfterLast('.', "txt").lowercase()

                val safeName = rawFilename.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
                val finalName = if (safeName.contains('.')) safeName else "$safeName.$format"
                val id = UUID.randomUUID().toString()
                val outFile = File(FileUtils.attachmentsDir(context), "${id}_$finalName")

                if (format == "pdf") {
                    FileUtils.createPdfFromText(context, finalName.substringBeforeLast('.'), content, outFile)
                } else {
                    outFile.writeText(content)
                }

                val mime = FileUtils.guessMimeType(finalName)
                generatedAttachments.add(
                    AttachmentItem(
                        id = id,
                        localPath = outFile.absolutePath,
                        displayName = finalName,
                        mimeType = mime,
                        sizeBytes = outFile.length(),
                        isImage = false
                    )
                )
                ToolExecOutput(true, "إنشاء وإرسال ملف: $finalName", "تم إنشاء الملف $finalName وإرفاقه بنجاح للمستخدم.")
            }

            "generate_and_send_image" -> {
                val prompt = args["prompt"]?.jsonPrimitive?.content.orEmpty()
                val id = UUID.randomUUID().toString()
                val fileName = "monolith_img_${System.currentTimeMillis()}.png"
                val outFile = File(FileUtils.attachmentsDir(context), "${id}_$fileName")
                val res = geminiClient.generateImageToFile(prompt, outFile)
                res.fold(
                    onSuccess = { file ->
                        generatedAttachments.add(
                            AttachmentItem(
                                id = id,
                                localPath = file.absolutePath,
                                displayName = fileName,
                                mimeType = "image/png",
                                sizeBytes = file.length(),
                                isImage = true
                            )
                        )
                        ToolExecOutput(true, "توليد وإرسال صورة", "تم توليد الصورة وإرفاقها في المحادثة بنجاح.")
                    },
                    onFailure = { err ->
                        ToolExecOutput(false, "فشل توليد الصورة", err.message ?: "تعذر توليد الصورة")
                    }
                )
            }

            "download_and_send_file" -> {
                val url = args["url"]?.jsonPrimitive?.content.orEmpty()
                val rawName = args["filename"]?.jsonPrimitive?.content ?: "download_${System.currentTimeMillis()}"
                val safeName = rawName.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
                val id = UUID.randomUUID().toString()
                val outFile = File(FileUtils.attachmentsDir(context), "${id}_$safeName")
                val res = geminiClient.downloadUrlToFile(url, outFile)
                res.fold(
                    onSuccess = { (file, mime) ->
                        generatedAttachments.add(
                            AttachmentItem(
                                id = id,
                                localPath = file.absolutePath,
                                displayName = safeName,
                                mimeType = mime,
                                sizeBytes = file.length(),
                                isImage = mime.startsWith("image/")
                            )
                        )
                        ToolExecOutput(true, "تنزيل وإرسال ملف: $safeName", "تم تنزيل الملف وإرساله للمستخدم بنجاح ($mime).")
                    },
                    onFailure = { err ->
                        ToolExecOutput(false, "فشل التنزيل", err.message ?: "خطأ")
                    }
                )
            }

            else -> ToolExecOutput(false, "أداة غير معروفة: $name", "الأداة غير مدعومة.")
        }
    }

    private suspend fun grabAfterAction(acc: BotAccessibilityService): Pair<String?, String> {
        val bmp = acc.captureScreenBitmap()
        val b64 = bmp?.let {
            val enc = bitmapToUltraCompactWebPBase64(it)
            it.recycle()
            enc
        }
        val tree = acc.dumpScreenHierarchyText()
        latestLiveScreenWebPBase64 = b64
        latestLiveHierarchy = tree
        latestLiveCapturedAt = System.currentTimeMillis()
        return b64 to tree
    }

    private fun noAccessibilityError(): ToolExecOutput {
        return ToolExecOutput(
            success = false,
            summary = "خدمة إمكانية الوصول غير مفعلة",
            outputForModel = "لا يمكن تنفيذ الإجراء لأن المستخدم لم يفعّل خدمة إمكانية الوصول (Monolith BOT) من إعدادات أندرويد بعد."
        )
    }

    private fun bitmapToUltraCompactWebPBase64(bitmap: Bitmap): String {
        val maxDim = 640
        val w = bitmap.width
        val h = bitmap.height
        val scaled = if (w > maxDim || h > maxDim) {
            val ratio = maxDim.toFloat() / maxOf(w, h).toFloat()
            Bitmap.createScaledBitmap(bitmap, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 48, out)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun buildDynamicSystemInstruction(bot: BotEntity): String {
        val accActive = BotAccessibilityService.isRunning.value
        val dm = context.resources.displayMetrics
        return buildString {
            append(bot.systemPrompt.trim())
            append("\n\n[بيئة التشغيل والقدرات الكاملة]")
            append("\n• الجهاز: Realme GT Master Edition • Android 13 | دقة الشاشة: ${dm.widthPixels}x${dm.heightPixels}")
            append("\n• التحكم بالهاتف: ${if (accActive) "نشط وجاهز (يدعم آلاف الحركات المتسلسلة، click_by_text، tap_coordinates بالدقة الأصلية، tap_normalized 0..1000)" else "غير مفعل"}")
            if (bot.codingToolsEnabled) {
                append("\n• أدوات المطورين: الطرفية (`run_terminal_command`)، منفذ JavaScript (`run_javascript_eval`)، ومساحة عمل المشاريع (`workspace_*`)، والتخطيط (`plan_task_steps`).")
            }
            if (bot.webSearchEnabled) {
                append("\n• البحث عبر الإنترنت وحساب Google: استخدم `web_search` للبحث في Google العالمي مباشرة واستخدم `fetch_webpage` لقراءة الروابط.")
            }
            append("\n• تنسيق الأكواد والنتائج: ضع أي كود داخل ```lang ... ``` مفصولاً عن النص، وعند إتمام أي مهمة اشرح بوضوح الخطوات المنفذة والنتائج.")
        }
    }

    private fun describeToolAction(name: String): String {
        return when (name) {
            "capture_and_see_screen" -> "يلتقط ويرى الشاشة لحظياً..."
            "tap_coordinates", "tap_normalized", "double_tap", "long_press" -> "ينقر على الشاشة..."
            "swipe_screen", "scroll_screen" -> "يمرر الشاشة..."
            "click_by_text" -> "ينقر على العنصر المطلوب..."
            "input_text" -> "يكتب النص على الهاتف..."
            "open_app" -> "يفتح التطبيق..."
            "list_installed_apps" -> "يفحص التطبيقات المثبتة..."
            "global_action" -> "ينفذ زر النظام..."
            "run_terminal_command" -> "ينفذ أمراً في الطرفية..."
            "run_javascript_eval" -> "يشغّل كود JavaScript..."
            "workspace_write_file", "workspace_read_file", "workspace_list_files" -> "يدير ملفات المشروع..."
            "workspace_send_file_to_chat" -> "يرسل ملف المشروع..."
            "plan_task_steps" -> "يضع خطة التنفيذ..."
            "web_search", "fetch_webpage" -> "يبحث ويتصفح Google..."
            "create_and_send_file" -> "ينشئ ويرسل ملفاً..."
            "generate_and_send_image" -> "يولّد ويرسل صورة..."
            "download_and_send_file" -> "ينزّل ويرسل ملفاً..."
            else -> "ينفذ أداة..."
        }
    }

    private fun buildToolDeclarations(bot: BotEntity): JsonArray {
        val list = mutableListOf<JsonObject>()

        if (bot.phoneControlEnabled) {
            list += toolSchema("capture_and_see_screen", "يلتقط لقطة شاشة لحظية ويقرأ عناصر الواجهة الحالية على الهاتف.")
            list += toolSchema(
                "tap_coordinates",
                "ينقر بإحداثيات الشاشة الأصلية الحقيقية (x, y) بالبكسل كما تظهر في center=(x,y).",
                props = mapOf("x" to "NUMBER", "y" to "NUMBER"),
                required = listOf("x", "y")
            )
            list += toolSchema(
                "tap_normalized",
                "ينقر بإحداثيات نسبية من 0 إلى 1000 نسبةً لأبعاد الصورة المرئية ويتم تحويلها تلقائياً لدقة الشاشة الأصلية.",
                props = mapOf("x" to "NUMBER", "y" to "NUMBER"),
                required = listOf("x", "y")
            )
            list += toolSchema(
                "double_tap",
                "نقر مزدوج على إحداثيات (x, y) بالشاشة الأصلية.",
                props = mapOf("x" to "NUMBER", "y" to "NUMBER"),
                required = listOf("x", "y")
            )
            list += toolSchema(
                "long_press",
                "ضغط مطول على إحداثيات (x, y) بالشاشة الأصلية.",
                props = mapOf("x" to "NUMBER", "y" to "NUMBER"),
                required = listOf("x", "y")
            )
            list += toolSchema(
                "swipe_screen",
                "سحب أو تمرير من نقطة إلى أخرى على الشاشة الأصلية.",
                props = mapOf(
                    "start_x" to "NUMBER",
                    "start_y" to "NUMBER",
                    "end_x" to "NUMBER",
                    "end_y" to "NUMBER",
                    "duration_ms" to "INTEGER"
                ),
                required = listOf("start_x", "start_y", "end_x", "end_y")
            )
            list += toolSchema(
                "click_by_text",
                "يبحث عن عنصر يحتوي على النص أو الوصف الظاهر وينقر عليه.",
                props = mapOf("text" to "STRING"),
                required = listOf("text")
            )
            list += toolSchema(
                "input_text",
                "يكتب نصاً داخل حقل الإدخال المفعّل على الشاشة.",
                props = mapOf(
                    "text" to "STRING",
                    "replace_existing" to "BOOLEAN",
                    "submit_enter" to "BOOLEAN"
                ),
                required = listOf("text")
            )
            list += toolSchema(
                "scroll_screen",
                "يمرر الشاشة: up أو down أو left أو right.",
                props = mapOf("direction" to "STRING"),
                required = listOf("direction")
            )
            list += toolSchema(
                "open_app",
                "يفتح أي تطبيق مثبت على الهاتف بالاسم العربي أو الإنجليزي أو اسم الحزمة.",
                props = mapOf("app_name" to "STRING"),
                required = listOf("app_name")
            )
            list += toolSchema(
                "list_installed_apps",
                "يعرض قائمة التطبيقات المثبتة على الهاتف.",
                props = mapOf("filter_query" to "STRING")
            )
            list += toolSchema(
                "global_action",
                "ينفذ أزرار النظام: back, home, recents, notifications, quick_settings.",
                props = mapOf("action" to "STRING"),
                required = listOf("action")
            )
            list += toolSchema(
                "wait_seconds",
                "ينتظر عدداً من الثواني ثم يعيد قراءة الشاشة.",
                props = mapOf("seconds" to "INTEGER"),
                required = listOf("seconds")
            )
        }

        if (bot.codingToolsEnabled) {
            list += toolSchema(
                "run_terminal_command",
                "ينفذ أوامر Linux/Android Shell داخل مساحة عمل التطبيق ويعيد المخرجات ورمز الخروج.",
                props = mapOf("command" to "STRING", "timeout_seconds" to "INTEGER"),
                required = listOf("command")
            )
            list += toolSchema(
                "run_javascript_eval",
                "يشغّل كود JavaScript حقيقي في محرك V8 لاختبار الخوارزميات والرياضيات ومعالجة البيانات ويعيد المخرجات.",
                props = mapOf("code" to "STRING"),
                required = listOf("code")
            )
            list += toolSchema(
                "workspace_write_file",
                "ينشئ أو يعدّل ملفاً برمجياً أو مستنداً داخل مساحة عمل المشاريع.",
                props = mapOf("path" to "STRING", "content" to "STRING", "append" to "BOOLEAN"),
                required = listOf("path", "content")
            )
            list += toolSchema(
                "workspace_read_file",
                "يقرأ سطوراً محددة من ملف داخل مساحة عمل المشاريع.",
                props = mapOf("path" to "STRING", "start_line" to "INTEGER", "end_line" to "INTEGER"),
                required = listOf("path")
            )
            list += toolSchema(
                "workspace_list_files",
                "يسرد جميع الملفات الموجودة في مساحة عمل المشاريع.",
                props = mapOf("sub_dir" to "STRING")
            )
            list += toolSchema(
                "workspace_send_file_to_chat",
                "يرسل أي ملف تم إنشاؤه في مساحة العمل مباشرة إلى المستخدم داخل المحادثة.",
                props = mapOf("path" to "STRING"),
                required = listOf("path")
            )
            list += toolSchema(
                "plan_task_steps",
                "يُنظّم خطة العمل متعددة الخطوات قبل تنفيذ المهام الكبيرة.",
                props = mapOf("goal" to "STRING", "steps" to "ARRAY"),
                required = listOf("goal", "steps")
            )
        }

        if (bot.webSearchEnabled) {
            list += toolSchema(
                "web_search",
                "يبحث في محرك بحث Google العالمي باستخدام حساب المستخدم ويعيد أحدث النتائج والروابط.",
                props = mapOf("query" to "STRING"),
                required = listOf("query")
            )
            list += toolSchema(
                "fetch_webpage",
                "يقرأ النص الكامل لأي صفحة أو رابط ويب.",
                props = mapOf("url" to "STRING"),
                required = listOf("url")
            )
            list += toolSchema(
                "download_and_send_file",
                "ينزّل ملفاً أو صورة من رابط إنترنت ويرسلها للمستخدم في المحادثة.",
                props = mapOf("url" to "STRING", "filename" to "STRING"),
                required = listOf("url", "filename")
            )
        }

        list += toolSchema(
            "create_and_send_file",
            "ينشئ ملفاً حقيقياً (txt, md, json, csv, html, pdf) ويرسله للمستخدم في المحادثة.",
            props = mapOf("filename" to "STRING", "content" to "STRING", "format" to "STRING"),
            required = listOf("filename", "content")
        )
        list += toolSchema(
            "generate_and_send_image",
            "يولّد صورة احترافية من وصف نصي ويرسلها للمستخدم في المحادثة.",
            props = mapOf("prompt" to "STRING"),
            required = listOf("prompt")
        )

        return JsonArray(list)
    }

    private fun toolSchema(
        name: String,
        description: String,
        props: Map<String, String> = emptyMap(),
        required: List<String> = emptyList()
    ): JsonObject {
        return buildJsonObject {
            put("name", name)
            put("description", description)
            if (props.isNotEmpty()) {
                put("parameters", buildJsonObject {
                    put("type", "OBJECT")
                    put("properties", buildJsonObject {
                        props.forEach { (k, typeStr) ->
                            if (typeStr == "ARRAY") {
                                put(k, buildJsonObject {
                                    put("type", "ARRAY")
                                    put("items", buildJsonObject { put("type", "STRING") })
                                })
                            } else {
                                put(k, buildJsonObject { put("type", typeStr) })
                            }
                        }
                    })
                    if (required.isNotEmpty()) {
                        put("required", JsonArray(required.map { JsonPrimitive(it) }))
                    }
                })
            }
        }
    }
}
