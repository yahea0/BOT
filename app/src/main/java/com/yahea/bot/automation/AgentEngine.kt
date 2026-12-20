package com.yahea.bot.automation

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ChatMessageEntity
import com.yahea.bot.data.GroundingSource
import com.yahea.bot.data.PendingAttachment
import com.yahea.bot.data.ToolExecutionLog
import com.yahea.bot.network.GeminiApiClient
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
import kotlinx.serialization.json.longOrNull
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
    val uploadingAttachmentIds: Map<String, String> = emptyMap(),
    val canResume: Boolean = false,
    val resumeErrorMessage: String? = null,
    val resumeBotId: String? = null,
    val isThinkingPhase: Boolean = false,
    val elapsedSeconds: Long = 0L
)

class AgentEngine(
    private val context: Context,
    private val database: BotDatabase,
    private val geminiClient: GeminiApiClient,
    private val voiceManager: VoiceManager,
    private val terminalExecutor: TerminalWorkspaceExecutor,
    private val termuxBridge: TermuxBridgeManager,
    private val workspaceTools: WorkspaceToolExecutor,
    private val pyodideEngine: PyodidePythonEngine,
    private val memoryAndTaskEngine: MemoryAndTaskEngine,
    private val googleSearcher: GoogleWebViewSearcher,
    private val json: Json
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkpointPrefs = context.getSharedPreferences("monolith_checkpoints", Context.MODE_PRIVATE)
    private var currentTaskJob: Job? = null
    private var liveVisionWatcherJob: Job? = null
    private var elapsedTickerJob: Job? = null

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

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun formatArabicDuration(elapsedMs: Long): String {
        val totalSec = (elapsedMs / 1000L).coerceAtLeast(1L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return buildString {
            if (hours > 0) append("$hours س ")
            if (mins > 0) append("$mins د ")
            append("$secs ث")
        }.trim()
    }

    private fun saveCheckpoint(
        botId: String,
        thoughts: String,
        answer: String,
        toolLogs: List<ToolExecutionLog>,
        contents: List<JsonElement>,
        elapsedMs: Long,
        errorMsg: String?,
        speakResponse: Boolean
    ) {
        try {
            val payload = buildJsonObject {
                put("botId", botId)
                put("thoughts", thoughts)
                put("answer", answer)
                put("toolLogsJson", json.encodeToString(toolLogs))
                put("contentsJson", JsonArray(contents).toString())
                put("elapsedMs", elapsedMs)
                put("errorMsg", errorMsg ?: "")
                put("speakResponse", speakResponse)
                put("savedAtMs", System.currentTimeMillis())
            }.toString()
            checkpointPrefs.edit().putString("active_checkpoint", payload).apply()
        } catch (_: Exception) {
        }
    }

    private fun clearCheckpoint() {
        checkpointPrefs.edit().remove("active_checkpoint").apply()
    }

    private fun loadCheckpoint(botId: String): JsonObject? {
        return try {
            val raw = checkpointPrefs.getString("active_checkpoint", null) ?: return null
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj["botId"]?.jsonPrimitive?.content == botId) obj else null
        } catch (_: Exception) {
            null
        }
    }

    fun resumeInterruptedTask(botId: String) {
        if (_state.value.isRunning) return
        val cp = loadCheckpoint(botId)
        currentTaskJob?.cancel()
        currentTaskJob = scope.launch {
            val bot = database.botDao().getById(botId) ?: return@launch
            executeAgentLoop(
                bot = bot,
                attachCurrentScreenSnapshot = false,
                speakResponse = cp?.get("speakResponse")?.jsonPrimitive?.booleanOrNull ?: bot.voiceRepliesEnabled,
                resumedCheckpoint = cp
            )
        }
    }

    fun cancelCurrentRun() {
        elapsedTickerJob?.cancel()
        elapsedTickerJob = null
        currentTaskJob?.cancel()
        currentTaskJob = null
        clearCheckpoint()
        voiceManager.stopListening()
        voiceManager.stopSpeaking()
        AgentForegroundService.stop(context)
        _state.value = _state.value.copy(
            isRunning = false,
            statusText = "تم الإيقاف",
            liveThoughtsText = "",
            liveAnswerText = "",
            liveToolLogs = emptyList(),
            uploadingAttachmentIds = emptyMap(),
            canResume = false,
            resumeErrorMessage = null,
            isThinkingPhase = false
        )
    }

    private fun updateLiveStatus(text: String, isThinking: Boolean = _state.value.isThinkingPhase) {
        _state.value = _state.value.copy(statusText = text, isThinkingPhase = isThinking)
        AgentForegroundService.startOrUpdate(context, text)
    }

    private suspend fun executeAgentLoop(
        bot: BotEntity,
        attachCurrentScreenSnapshot: Boolean,
        speakResponse: Boolean,
        resumedCheckpoint: JsonObject? = null
    ) {
        val messageDao = database.chatMessageDao()
        val priorElapsedMs = resumedCheckpoint?.get("elapsedMs")?.jsonPrimitive?.longOrNull ?: 0L
        val loopStartWallMs = System.currentTimeMillis()
        fun totalElapsedMs(): Long = priorElapsedMs + (System.currentTimeMillis() - loopStartWallMs)

        elapsedTickerJob?.cancel()
        elapsedTickerJob = scope.launch {
            while (isActive) {
                _state.value = _state.value.copy(elapsedSeconds = totalElapsedMs() / 1000L)
                delay(1000L)
            }
        }

        _state.value = _state.value.copy(
            isRunning = true,
            activeBotId = bot.id,
            statusText = if (resumedCheckpoint != null) "جاري استكمال العمل من النقطة التي توقف عندها..." else "أنا أعمل حالياً على تحضير السياق...",
            liveThoughtsText = resumedCheckpoint?.get("thoughts")?.jsonPrimitive?.content.orEmpty(),
            liveAnswerText = resumedCheckpoint?.get("answer")?.jsonPrimitive?.content.orEmpty(),
            liveToolLogs = emptyList(),
            canResume = false,
            resumeErrorMessage = null,
            isThinkingPhase = true,
            elapsedSeconds = priorElapsedMs / 1000L
        )
        AgentForegroundService.startOrUpdate(context, if (resumedCheckpoint != null) "استكمال العمل: ${bot.name}" else "بدأ العمل: ${bot.name}")

        var contentsForCheckpoint: List<JsonElement> = emptyList()
        var thoughtsForCheckpoint = StringBuilder()
        var toolLogsForCheckpoint = mutableListOf<ToolExecutionLog>()
        var answerForCheckpoint = ""

        try {
            val contentsMutable: MutableList<JsonElement> = if (resumedCheckpoint != null) {
                val restoredRaw = resumedCheckpoint["contentsJson"]?.jsonPrimitive?.content.orEmpty()
                val restoredList = runCatching {
                    json.parseToJsonElement(restoredRaw).jsonArray.toMutableList()
                }.getOrNull()
                if (!restoredList.isNullOrEmpty()) {
                    restoredList.apply {
                        add(buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray {
                                add(buildJsonObject {
                                    put("text", "[استكمال تلقائي] انقطع الاتصال مؤقتاً وعاد الآن. استكمل العمل مباشرة من النقطة التي توقفت عندها دون إعادة الخطوات أو النصوص المكتوبة مسبقاً.")
                                })
                            })
                        })
                    }
                } else {
                    val history = messageDao.getForBotOnce(bot.id)
                    val anyValidKey = database.apiKeyDao().getAllOnce().firstOrNull { k -> k.status != "INVALID" }?.apiKey
                    geminiClient.convertHistoryToContents(history, anyValidKey, bot.contextTokenLimit).toMutableList()
                }
            } else {
                val history = messageDao.getForBotOnce(bot.id)
                val anyValidKey = database.apiKeyDao().getAllOnce().firstOrNull { k -> k.status != "INVALID" }?.apiKey
                geminiClient.convertHistoryToContents(
                    history = history,
                    currentApiKey = anyValidKey,
                    contextTokenLimit = bot.contextTokenLimit,
                    onUploadProgress = { attId, statusLabel ->
                        val currentMap = _state.value.uploadingAttachmentIds.toMutableMap()
                        if (statusLabel == "تم") currentMap.remove(attId) else currentMap[attId] = statusLabel
                        _state.value = _state.value.copy(uploadingAttachmentIds = currentMap)
                    }
                ).toMutableList()
            }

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
                        existingParts.add(buildJsonObject { put("text", "[الشاشة اللحظية الآن]\n$hierarchy") })
                    }
                    contentsMutable[contentsMutable.lastIndex] = buildJsonObject {
                        put("role", lastUserObj["role"]?.jsonPrimitive?.content ?: "user")
                        put("parts", JsonArray(existingParts))
                    }
                }
            }

            val functionDeclarations = buildToolDeclarations(bot, includeSubAgent = true)
            val restoredLogs = resumedCheckpoint?.get("toolLogsJson")?.jsonPrimitive?.content?.let { raw ->
                runCatching { json.decodeFromString<List<ToolExecutionLog>>(raw) }.getOrNull()
            }.orEmpty()
            val accumulatedToolLogs = restoredLogs.toMutableList()
            val accumulatedThoughts = StringBuilder(resumedCheckpoint?.get("thoughts")?.jsonPrimitive?.content.orEmpty())
            val accumulatedSources = mutableListOf<GroundingSource>()
            val generatedAttachments = mutableListOf<AttachmentItem>()

            thoughtsForCheckpoint = accumulatedThoughts
            toolLogsForCheckpoint = accumulatedToolLogs
            contentsForCheckpoint = contentsMutable

            var finalAnswerText = resumedCheckpoint?.get("answer")?.jsonPrimitive?.content.orEmpty()
            answerForCheckpoint = finalAnswerText
            var lastRawParts = "[]"

            _state.value = _state.value.copy(
                liveToolLogs = accumulatedToolLogs.toList(),
                liveThoughtsText = accumulatedThoughts.toString(),
                liveAnswerText = finalAnswerText
            )

            val maxAgentSteps = if (bot.phoneControlEnabled) 2500 else 120
            var emptyAfterToolsNudges = 0
            val staticSystemPrompt = buildDynamicSystemInstruction(bot)

            for (step in 1..maxAgentSteps) {
                saveCheckpoint(bot.id, accumulatedThoughts.toString(), finalAnswerText, accumulatedToolLogs, contentsMutable, totalElapsedMs(), null, speakResponse)
                updateLiveStatus(
                    if (step == 1 && resumedCheckpoint == null) "جاري التفكير..." else "أنا أعمل حالياً على الخطوة #$step من المهمة...",
                    isThinking = true
                )

                val compactedContents = compactAndPruneWorkingContext(contentsMutable, accumulatedToolLogs)
                val priorThoughts = accumulatedThoughts.toString()

                val turn = executeStepWithSmartRecovery(
                    bot = bot,
                    contents = compactedContents,
                    functionDeclarations = functionDeclarations,
                    priorThoughts = priorThoughts,
                    alreadyWrittenAnswer = "",
                    systemInstructionText = staticSystemPrompt
                )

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

                    finalAnswerText = completeLongOrInterruptedAnswer(
                        bot = bot,
                        baseContents = compactedContents,
                        firstTurn = turn,
                        accumulatedThoughts = accumulatedThoughts,
                        accumulatedSources = accumulatedSources,
                        systemInstructionText = staticSystemPrompt
                    )
                    break
                }

                val modelPartsArray = json.parseToJsonElement(turn.rawModelPartsJson).jsonArray
                contentsMutable.add(buildJsonObject {
                    put("role", "model")
                    put("parts", modelPartsArray)
                })

                val responseParts = mutableListOf<JsonObject>()
                val pendingInlineMedia = mutableListOf<Pair<String, String>>()

                for (call in turn.functionCalls) {
                    updateLiveStatus(describeToolAction(call.name))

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

                    if (execResult.extraInlineMedia.isNotEmpty()) {
                        pendingInlineMedia.addAll(execResult.extraInlineMedia)
                    }

                    responseParts.add(buildJsonObject {
                        put("functionResponse", buildJsonObject {
                            put("name", call.name)
                            if (!call.id.isNullOrBlank()) put("id", call.id)
                            put("response", buildJsonObject {
                                put("success", execResult.success)
                                put("output", execResult.outputForModel)
                            })
                        })
                    })
                }

                pendingInlineMedia.take(4).forEach { (mime, b64) ->
                    responseParts.add(buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", mime)
                            put("data", b64)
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

            val durationLabel = formatArabicDuration(totalElapsedMs())
            val rawFinalText = finalAnswerText.ifBlank {
                if (accumulatedToolLogs.isNotEmpty()) {
                    "اكتملت المهمة (${accumulatedToolLogs.size} خطوة):\n" +
                        accumulatedToolLogs.joinToString("\n") { "• ${if (it.success) "✓" else "✕"} ${it.summary}" }
                } else {
                    "تم تنفيذ طلبك."
                }
            }
            val finalText = "$rawFinalText\n\n⏱ استغرقت المهمة: $durationLabel"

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
            clearCheckpoint()

            if (speakResponse && rawFinalText.isNotBlank()) {
                voiceManager.speak(rawFinalText)
            }

            AgentForegroundService.notifyTaskFinished(context, bot.name, "⏱ $durationLabel • $rawFinalText")

            elapsedTickerJob?.cancel()
            elapsedTickerJob = null
            _state.value = _state.value.copy(
                isRunning = false,
                statusText = "اكتملت المهمة خلال $durationLabel",
                liveThoughtsText = "",
                liveAnswerText = "",
                liveToolLogs = emptyList(),
                uploadingAttachmentIds = emptyMap(),
                canResume = false,
                resumeErrorMessage = null,
                isThinkingPhase = false
            )
        } catch (ce: CancellationException) {
            elapsedTickerJob?.cancel()
            elapsedTickerJob = null
            _state.value = _state.value.copy(
                isRunning = false,
                statusText = "تم الإيقاف",
                liveThoughtsText = "",
                liveAnswerText = "",
                liveToolLogs = emptyList(),
                uploadingAttachmentIds = emptyMap(),
                isThinkingPhase = false
            )
            throw ce
        } catch (e: Exception) {
            elapsedTickerJob?.cancel()
            elapsedTickerJob = null
            val durationLabel = formatArabicDuration(totalElapsedMs())
            val cleanErr = e.message?.trim().orEmpty().ifEmpty { "انقطع الاتصال مؤقتاً — يمكنك الضغط على (استكمال العمل) للمتابعة من حيث توقفت." }
            saveCheckpoint(
                botId = bot.id,
                thoughts = thoughtsForCheckpoint.toString(),
                answer = _state.value.liveAnswerText.ifBlank { answerForCheckpoint },
                toolLogs = toolLogsForCheckpoint,
                contents = contentsForCheckpoint,
                elapsedMs = totalElapsedMs(),
                errorMsg = cleanErr,
                speakResponse = speakResponse
            )
            val errMessage = ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                role = "model",
                text = "توقفت المهمة مؤقتاً ($durationLabel): $cleanErr\n\nاضغط على زر **استكمال العمل** بالأسفل لإكمالها من نفس النقطة دون إعادة.",
                thoughtsText = thoughtsForCheckpoint.toString().trim().takeIf { it.isNotEmpty() },
                toolLogsJson = json.encodeToString(toolLogsForCheckpoint),
                timestampMs = System.currentTimeMillis()
            )
            messageDao.upsert(errMessage)
            AgentForegroundService.notifyTaskFinished(context, bot.name, "توقفت مؤقتاً (اضغط استكمال العمل): $cleanErr")
            _state.value = _state.value.copy(
                isRunning = false,
                statusText = "توقفت مؤقتاً — جاهز للاستكمال",
                liveThoughtsText = "",
                liveAnswerText = "",
                liveToolLogs = emptyList(),
                uploadingAttachmentIds = emptyMap(),
                canResume = true,
                resumeErrorMessage = cleanErr,
                resumeBotId = bot.id,
                isThinkingPhase = false
            )
        } finally {
            elapsedTickerJob?.cancel()
            elapsedTickerJob = null
            AgentForegroundService.stop(context)
        }
    }

    private suspend fun executeStepWithSmartRecovery(
        bot: BotEntity,
        contents: JsonArray,
        functionDeclarations: JsonArray?,
        priorThoughts: String,
        alreadyWrittenAnswer: String,
        systemInstructionText: String
    ): GeminiGenerationResult {
        val primaryRes = executeSingleModelWithNetworkRetry(
            bot = bot,
            contents = contents,
            functionDeclarations = functionDeclarations,
            priorThoughts = priorThoughts,
            alreadyWrittenAnswer = alreadyWrittenAnswer,
            systemInstructionText = systemInstructionText
        )
        if (primaryRes.isSuccess) return primaryRes.getOrThrow()
        throw (primaryRes.exceptionOrNull() ?: IllegalStateException("فشل الاتصال بالخادم"))
    }

    private suspend fun executeSingleModelWithNetworkRetry(
        bot: BotEntity,
        contents: JsonArray,
        functionDeclarations: JsonArray?,
        priorThoughts: String,
        alreadyWrittenAnswer: String,
        systemInstructionText: String,
        maxTransientNetRetries: Int = 5,
        emitToMainLiveUi: Boolean = true
    ): Result<GeminiGenerationResult> {
        val retryDelaysMs = longArrayOf(3_000L, 6_000L, 12_000L, 22_000L, 35_000L)
        var lastErr: Throwable? = null
        for (netTry in 0..maxTransientNetRetries) {
            var offlineWaitedSec = 0
            while (!isNetworkAvailable() && offlineWaitedSec < 90) {
                updateLiveStatus("انقطع الإنترنت — أنتظر عودة الاتصال تلقائياً (${offlineWaitedSec}ث)...", isThinking = true)
                delay(3_000L)
                offlineWaitedSec += 3
            }

            val res = geminiClient.generateTurnStreaming(
                bot = bot,
                contents = contents,
                functionDeclarations = functionDeclarations,
                enableNativeSearch = bot.webSearchEnabled,
                systemInstructionText = systemInstructionText,
                onStatusUpdate = { statusMsg -> updateLiveStatus(statusMsg) }
            ) { liveStepThoughts, liveStepAnswer ->
                if (emitToMainLiveUi) {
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
            val waitMs = retryDelaysMs[netTry.coerceIn(0, retryDelaysMs.lastIndex)]
            updateLiveStatus("تعذّر الاتصال — سأحاول مجدداً خلال ${waitMs / 1000L}ث (${netTry + 1}/$maxTransientNetRetries)...", isThinking = true)
            delay(waitMs)
        }
        return Result.failure(lastErr ?: IllegalStateException("فشل الاتصال بالشبكة"))
    }

    private suspend fun completeLongOrInterruptedAnswer(
        bot: BotEntity,
        baseContents: JsonArray,
        firstTurn: GeminiGenerationResult,
        accumulatedThoughts: StringBuilder,
        accumulatedSources: MutableList<GroundingSource>,
        systemInstructionText: String
    ): String {
        val stitched = StringBuilder(firstTurn.text)
        var currentTurn = firstTurn
        val workingContents = baseContents.toMutableList()

        for (contIdx in 1..8) {
            val reason = currentTurn.finishReason ?: "STOP"
            val needsContinuation = reason == "MAX_TOKENS" || reason == "INCOMPLETE_STREAM"
            if (!needsContinuation || stitched.isBlank()) break

            updateLiveStatus("متابعة كتابة الرد الطويل ($contIdx)...")
            val tailSnippet = stitched.toString().takeLast(160)

            workingContents.add(buildJsonObject {
                put("role", "model")
                put("parts", buildJsonArray { add(buildJsonObject { put("text", stitched.toString()) }) })
            })
            workingContents.add(buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put("text", "انقطع ردك مباشرة بعد:\n\"$tailSnippet\"\nأكمل فوراً من بعد آخر حرف توقفت عنده دون تكرار، وأغلق أي كتل كود ``` مفتوحة.")
                    })
                })
            })

            val nextTurn = executeSingleModelWithNetworkRetry(
                bot = bot,
                contents = JsonArray(workingContents),
                functionDeclarations = null,
                priorThoughts = accumulatedThoughts.toString(),
                alreadyWrittenAnswer = stitched.toString(),
                systemInstructionText = systemInstructionText,
                maxTransientNetRetries = 1
            ).getOrNull() ?: break

            if (!nextTurn.thoughtsText.isNullOrBlank()) {
                if (accumulatedThoughts.isNotEmpty()) accumulatedThoughts.append("\n\n")
                accumulatedThoughts.append(nextTurn.thoughtsText)
            }
            if (nextTurn.groundingSources.isNotEmpty()) accumulatedSources.addAll(nextTurn.groundingSources)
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
                "[ملخص التقدم التراكمي للخطوات السابقة (إجمالي ${toolLogs.size} خطوة): $recentDigest]"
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
            if (idx >= keepImagesFromIdx) el
            else {
                val obj = el.jsonObject
                val role = obj["role"]?.jsonPrimitive?.content ?: "user"
                val parts = obj["parts"]?.jsonArray
                if (role == "user" && parts != null && parts.any { it.jsonObject["inlineData"] != null }) {
                    val filteredParts = parts.map { part ->
                        val inlineMime = part.jsonObject["inlineData"]?.jsonObject?.get("mimeType")?.jsonPrimitive?.content.orEmpty()
                        if (inlineMime.startsWith("image/") || inlineMime.startsWith("audio/")) {
                            buildJsonObject { put("text", "[وسائط سابقة تم فحصها]") }
                        } else part
                    }
                    buildJsonObject {
                        put("role", role)
                        put("parts", JsonArray(filteredParts))
                    }
                } else el
            }
        }
        return JsonArray(result)
    }

    private data class ToolExecOutput(
        val success: Boolean,
        val summary: String,
        val outputForModel: String,
        val extraInlineMedia: List<Pair<String, String>> = emptyList()
    )

    private suspend fun executeSingleTool(
        bot: BotEntity,
        name: String,
        args: JsonObject,
        generatedAttachments: MutableList<AttachmentItem>
    ): ToolExecOutput {
        val acc = BotAccessibilityService.instance

        return when (name) {
            // === أدوات جسر Termux الكامل والترسانة الجديدة ===
            "termux_status" -> {
                val (ok, report) = termuxBridge.getStatusAndToolsReport()
                ToolExecOutput(ok, if (ok) "فحص جسر Termux ✓" else "Termux غير جاهز", report)
            }

            "termux_exec" -> {
                val cmd = args["command"]?.jsonPrimitive?.content.orEmpty()
                val timeoutSec = args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 90
                val workdir = args["workdir"]?.jsonPrimitive?.content
                val stdin = args["stdin"]?.jsonPrimitive?.content
                val openUi = args["open_in_termux_ui"]?.jsonPrimitive?.booleanOrNull ?: false
                val reset = args["reset_session"]?.jsonPrimitive?.booleanOrNull ?: false
                if (reset) termuxBridge.resetSession()
                val (ok, out) = termuxBridge.execPersistent(cmd, timeoutSec, workdir, stdin, openUi)
                ToolExecOutput(ok, "Termux: ${cmd.take(38)}", out)
            }

            "termux_fs" -> {
                val action = args["action"]?.jsonPrimitive?.content.orEmpty()
                val path = args["path"]?.jsonPrimitive?.content ?: "~"
                val destPath = args["dest_path"]?.jsonPrimitive?.content.orEmpty()
                val content = args["content"]?.jsonPrimitive?.content.orEmpty()
                val oldText = args["old_text"]?.jsonPrimitive?.content.orEmpty()
                val newText = args["new_text"]?.jsonPrimitive?.content.orEmpty()
                val pattern = args["pattern"]?.jsonPrimitive?.content.orEmpty()
                val startLine = args["start_line"]?.jsonPrimitive?.intOrNull ?: 1
                val endLine = args["end_line"]?.jsonPrimitive?.intOrNull ?: 350
                val maxDepth = args["max_depth"]?.jsonPrimitive?.intOrNull ?: 4
                val mode = args["mode"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = termuxBridge.fileSystemAction(action, path, destPath, content, oldText, newText, pattern, startLine, endLine, maxDepth, mode)
                ToolExecOutput(ok, "ملفات Termux ($action): $path", out)
            }

            "termux_transfer" -> {
                val direction = args["direction"]?.jsonPrimitive?.content ?: "workspace_to_termux"
                val wsPath = args["workspace_path"]?.jsonPrimitive?.content.orEmpty()
                val tmPath = args["termux_path"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = termuxBridge.transferFile(direction, wsPath, tmPath, terminalExecutor.workspaceRoot)
                ToolExecOutput(ok, "نقل ملف Termux ($direction)", out)
            }

            "termux_background" -> {
                val action = args["action"]?.jsonPrimitive?.content.orEmpty()
                val cmd = args["command"]?.jsonPrimitive?.content.orEmpty()
                val pid = args["process_id"]?.jsonPrimitive?.content.orEmpty()
                val tail = args["tail_lines"]?.jsonPrimitive?.intOrNull ?: 80
                val (ok, out) = termuxBridge.manageBackground(action, cmd, pid, tail)
                ToolExecOutput(ok, "خلفية Termux: $action", out)
            }

            "termux_setup_tools" -> {
                val suite = args["suite"]?.jsonPrimitive?.content ?: "core"
                val (ok, out) = termuxBridge.installSuite(suite)
                ToolExecOutput(ok, "تثبيت حزمة Termux: $suite", out)
            }

            "git_tool" -> {
                val gitArgs = args["args"]?.jsonPrimitive?.content.orEmpty()
                val targetDir = args["target_dir"]?.jsonPrimitive?.content.orEmpty()
                val timeoutSec = args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 120
                val (ok, out) = termuxBridge.runGit(gitArgs, targetDir, timeoutSec)
                ToolExecOutput(ok, "Git: ${gitArgs.take(36)}", out)
            }

            "run_esbuild_bundle" -> {
                val entry = args["entry_file"]?.jsonPrimitive?.content.orEmpty()
                val output = args["output_file"]?.jsonPrimitive?.content.orEmpty()
                val minify = args["minify"]?.jsonPrimitive?.booleanOrNull ?: true
                val format = args["format"]?.jsonPrimitive?.content ?: "iife"
                val runtime = args["runtime"]?.jsonPrimitive?.content?.lowercase() ?: "wasm"
                if (runtime == "termux") {
                    val tmpIn = "${TermuxBridgeManager.TERMUX_HOME}/.monolith_esb_proj"
                    val (tOk, tMsg) = termuxBridge.transferFile("workspace_to_termux", entry, "$tmpIn/${File(entry).name}", terminalExecutor.workspaceRoot)
                    if (!tOk) ToolExecOutput(false, "esbuild Termux", tMsg)
                    else {
                        val outRemote = "$tmpIn/${File(output).name}"
                        val minFlag = if (minify) "--minify" else ""
                        val (bOk, bOut) = termuxBridge.execPersistent("esbuild '$tmpIn/${File(entry).name}' --bundle $minFlag --format=$format --outfile='$outRemote'", 90)
                        if (!bOk) ToolExecOutput(false, "esbuild Termux", bOut)
                        else {
                            val (pOk, pMsg) = termuxBridge.transferFile("termux_to_workspace", output, outRemote, terminalExecutor.workspaceRoot)
                            ToolExecOutput(pOk, "تحزيم esbuild (Termux)", "$bOut\n$pMsg")
                        }
                    }
                } else {
                    val esbDir = File(workspaceTools.toolsDir(), "runtime/esbuild")
                    val (ok, report) = googleSearcher.runEsbuildBundle(entry, output, terminalExecutor.workspaceRoot, esbDir, minify, format)
                    ToolExecOutput(ok, "تحزيم esbuild-wasm", report)
                }
            }

            "media_ocr_tool" -> {
                val tool = args["tool"]?.jsonPrimitive?.content.orEmpty()
                val inputPath = args["input_path"]?.jsonPrimitive?.content.orEmpty()
                val outputPath = args["output_path"]?.jsonPrimitive?.content.orEmpty()
                val extraArgs = args["args"]?.jsonPrimitive?.content.orEmpty()
                val langs = args["ocr_langs"]?.jsonPrimitive?.content ?: "ara+eng"
                val isTm = args["is_termux_path"]?.jsonPrimitive?.booleanOrNull ?: false
                val (ok, out) = termuxBridge.runMediaOrOcr(tool, inputPath, outputPath, extraArgs, langs, isTm, terminalExecutor.workspaceRoot)
                ToolExecOutput(ok, "وسائط/OCR ($tool)", out)
            }

            "android_apk_build" -> {
                val projDir = args["project_dir"]?.jsonPrimitive?.content.orEmpty()
                val apkName = args["output_apk_name"]?.jsonPrimitive?.content ?: "app-debug.apk"
                val sendToChat = args["send_to_chat"]?.jsonPrimitive?.booleanOrNull ?: true
                val (ok, out) = termuxBridge.buildAndroidApkInTermux(projDir, apkName)
                if (ok && sendToChat) {
                    val readyPath = Regex("APK_READY=([^\\r\\n]+)").find(out)?.groupValues?.get(1)?.trim()
                    if (!readyPath.isNullOrBlank()) {
                        val relWs = "_apks/${File(readyPath).name}"
                        val (pOk, _) = termuxBridge.transferFile("termux_to_workspace", relWs, readyPath, terminalExecutor.workspaceRoot)
                        if (pOk) {
                            val srcFile = File(terminalExecutor.workspaceRoot, relWs)
                            if (srcFile.isFile) {
                                val id = UUID.randomUUID().toString()
                                val destFile = File(FileUtils.attachmentsDir(context), "${id}_${srcFile.name}")
                                srcFile.copyTo(destFile, overwrite = true)
                                generatedAttachments.add(
                                    AttachmentItem(
                                        id = id,
                                        localPath = destFile.absolutePath,
                                        displayName = srcFile.name,
                                        mimeType = "application/vnd.android.package-archive",
                                        sizeBytes = destFile.length(),
                                        isImage = false
                                    )
                                )
                            }
                        }
                    }
                }
                ToolExecOutput(ok, "بناء وتوقيع APK: $apkName", out)
            }

            "adb_tool" -> {
                val adbArgs = args["args"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = termuxBridge.runAdb(adbArgs)
                ToolExecOutput(ok, "ADB: ${adbArgs.take(36)}", out)
            }

            "code_lint_format" -> {
                val tool = args["tool"]?.jsonPrimitive?.content.orEmpty()
                val targetPath = args["target_path"]?.jsonPrimitive?.content.orEmpty()
                val fix = args["fix"]?.jsonPrimitive?.booleanOrNull ?: false
                val isTm = args["is_termux_path"]?.jsonPrimitive?.booleanOrNull ?: false
                val (ok, out) = termuxBridge.runLinterOrFormatter(tool, targetPath, fix, isTm, terminalExecutor.workspaceRoot)
                ToolExecOutput(ok, "فحص/تنسيق ($tool): $targetPath", out)
            }

            "browser_automate" -> {
                val urlOrPath = args["url_or_path"]?.jsonPrimitive?.content.orEmpty()
                val actions = args["actions"]?.jsonArray
                val vw = args["viewport_width"]?.jsonPrimitive?.intOrNull ?: 720
                val vh = args["viewport_height"]?.jsonPrimitive?.intOrNull ?: 1280
                val shot = args["capture_screenshot"]?.jsonPrimitive?.booleanOrNull ?: true
                val timeoutSec = args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 45
                val (ok, report, images) = googleSearcher.automateBrowserWebView(
                    urlOrRelativePath = urlOrPath,
                    actionsJsonArray = actions,
                    workspaceRoot = terminalExecutor.workspaceRoot,
                    viewportWidth = vw,
                    viewportHeight = vh,
                    captureScreenshot = shot,
                    timeoutSeconds = timeoutSec
                )
                ToolExecOutput(ok, "أتمتة المتصفح: ${urlOrPath.take(32)}", report, images)
            }

            // === أدوات التحكم بالهاتف ===
            "capture_and_see_screen" -> {
                if (acc == null) return noAccessibilityError()
                val bmp = acc.captureScreenBitmap()
                val b64 = bmp?.let {
                    val enc = bitmapToUltraCompactWebPBase64(it)
                    it.recycle()
                    enc
                }
                val tree = acc.dumpScreenHierarchyText()
                ToolExecOutput(true, "رؤية الشاشة الحالية", tree, listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "tap_coordinates" -> {
                if (acc == null) return noAccessibilityError()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val ok = acc.tap(x, y)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "نقر على (${x.toInt()}, ${y.toInt()})", "نتيجة النقر: $ok\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "tap_normalized" -> {
                if (acc == null) return noAccessibilityError()
                val xNorm = args["x"]?.jsonPrimitive?.floatOrNull ?: 500f
                val yNorm = args["y"]?.jsonPrimitive?.floatOrNull ?: 500f
                val (ok, realPt) = acc.tapNormalized(xNorm, yNorm)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "نقر دقيق على (${realPt.first}, ${realPt.second})", "نتيجة النقر عند (${realPt.first}, ${realPt.second}): $ok\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "double_tap" -> {
                if (acc == null) return noAccessibilityError()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val ok = acc.doubleTap(x, y)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "نقر مزدوج (${x.toInt()}, ${y.toInt()})", "النتيجة: $ok\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "long_press" -> {
                if (acc == null) return noAccessibilityError()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val ok = acc.longPress(x, y)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "ضغط مطول (${x.toInt()}, ${y.toInt()})", "النتيجة: $ok\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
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
                ToolExecOutput(ok, "سحب الشاشة", "نتيجة السحب: $ok\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "click_by_text" -> {
                if (acc == null) return noAccessibilityError()
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val resMsg = acc.clickByText(text)
                delay(240L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(resMsg.contains("نجاح") || resMsg.contains("الإحداثيات"), "نقر على: $text", "$resMsg\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "input_text" -> {
                if (acc == null) return noAccessibilityError()
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val replace = args["replace_existing"]?.jsonPrimitive?.booleanOrNull ?: true
                val submit = args["submit_enter"]?.jsonPrimitive?.booleanOrNull ?: false
                val resMsg = acc.inputText(text, replace, submit)
                delay(220L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(resMsg.contains("بنجاح"), "كتابة نص", "$resMsg\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "scroll_screen" -> {
                if (acc == null) return noAccessibilityError()
                val dir = args["direction"]?.jsonPrimitive?.content ?: "down"
                val ok = acc.scrollDirection(dir)
                delay(220L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(ok, "تمرير للـ $dir", "النتيجة: $ok\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "open_app" -> {
                if (acc == null) return noAccessibilityError()
                val appName = args["app_name"]?.jsonPrimitive?.content.orEmpty()
                val resMsg = acc.openAppByName(appName)
                delay(680L)
                val (b64, tree) = grabAfterAction(acc)
                ToolExecOutput(!resMsg.startsWith("لم أجد"), "فتح تطبيق: $appName", "$resMsg\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "list_installed_apps" -> {
                if (acc == null) return noAccessibilityError()
                val filter = args["filter_query"]?.jsonPrimitive?.content.orEmpty()
                val apps = acc.getInstalledLaunchableApps().filter {
                    filter.isBlank() || it.appName.contains(filter, ignoreCase = true) || it.packageName.contains(filter, ignoreCase = true)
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
                ToolExecOutput(ok, "أمر النظام: $action", "النتيجة: $ok\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "wait_seconds" -> {
                val sec = (args["seconds"]?.jsonPrimitive?.intOrNull ?: 2).coerceIn(1, 20)
                delay(sec * 1000L)
                val (b64, tree) = if (acc != null) grabAfterAction(acc) else null to ""
                ToolExecOutput(true, "انتظار $sec ثانية", tree.ifEmpty { "انتهى الانتظار" }, listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "clipboard_get" -> {
                val (ok, out) = BotAccessibilityService.getClipboardText(context)
                ToolExecOutput(ok, "قراءة الحافظة", out)
            }

            "clipboard_set" -> {
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = BotAccessibilityService.setClipboardText(context, text)
                ToolExecOutput(ok, "نسخ إلى الحافظة", out)
            }

            "launch_intent" -> {
                val actionType = args["action_type"]?.jsonPrimitive?.content ?: "url"
                val target = args["target"]?.jsonPrimitive?.content.orEmpty()
                val extraText = args["extra_text"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = BotAccessibilityService.launchSystemIntent(context, actionType, target, extraText)
                delay(550L)
                val (b64, tree) = if (acc != null) grabAfterAction(acc) else null to ""
                ToolExecOutput(ok, "Intent: $target", "$out\n$tree", listOfNotNull(b64?.let { "image/webp" to it }))
            }

            "get_notifications" -> {
                if (!BotAccessibilityService.isRunning.value) return noAccessibilityError()
                val limit = args["limit"]?.jsonPrimitive?.intOrNull ?: 20
                val pkgFilter = args["package_filter"]?.jsonPrimitive?.content.orEmpty()
                val clearAfter = args["clear_after"]?.jsonPrimitive?.booleanOrNull ?: false
                val items = BotAccessibilityService.getCapturedNotifications(limit, pkgFilter)
                if (clearAfter) BotAccessibilityService.clearCapturedNotifications()
                val textOut = if (items.isEmpty()) "لا توجد إشعارات مسجلة حتى الآن." else {
                    items.joinToString("\n\n") { n ->
                        "[${n.packageName} • ${FileUtils.formatDateTime(n.timestampMs)}]\n${n.title}\n${n.text}".trim()
                    }
                }
                ToolExecOutput(true, "قراءة الإشعارات (${items.size})", textOut)
            }

            // === أدوات الطرفية ومساحة العمل الداخلية ===
            "run_terminal_command" -> {
                val cmd = args["command"]?.jsonPrimitive?.content.orEmpty()
                val timeoutSec = args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 25
                val resetSession = args["reset_session"]?.jsonPrimitive?.booleanOrNull ?: false
                if (resetSession) terminalExecutor.resetShellSession()
                val res = terminalExecutor.runShellCommand(cmd, timeoutSec)
                val outputStr = buildString {
                    append("CWD: ${terminalExecutor.getCurrentWorkingDirPath()} | ExitCode: ${res.exitCode}\n")
                    if (res.stdout.isNotBlank()) append("STDOUT:\n${res.stdout}\n")
                    if (res.stderr.isNotBlank()) append("STDERR:\n${res.stderr}\n")
                }.trim()
                ToolExecOutput(res.exitCode == 0 && !res.timedOut, "طرفية: ${cmd.take(40)}", outputStr.ifEmpty { "تم التنفيذ (ExitCode 0)" })
            }

            "run_terminal_background" -> {
                val action = args["action"]?.jsonPrimitive?.content.orEmpty()
                val cmd = args["command"]?.jsonPrimitive?.content.orEmpty()
                val procId = args["process_id"]?.jsonPrimitive?.content.orEmpty()
                val tailLines = args["tail_lines"]?.jsonPrimitive?.intOrNull ?: 60
                val (ok, out) = terminalExecutor.manageBackgroundProcess(action, cmd, procId, tailLines)
                ToolExecOutput(ok, "عملية خلفية: $action", out)
            }

            "run_python" -> {
                val code = args["code"]?.jsonPrimitive?.content.orEmpty()
                val pkgs = args["packages"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }.orEmpty()
                val resetSession = args["reset_session"]?.jsonPrimitive?.booleanOrNull ?: false
                val timeoutSec = args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 60
                val runtime = args["runtime"]?.jsonPrimitive?.content?.lowercase() ?: "pyodide"

                if (runtime == "termux") {
                    val tmpPy = "${TermuxBridgeManager.TERMUX_HOME}/.monolith_tmp/run_${System.currentTimeMillis()}.py"
                    val (wOk, wMsg) = termuxBridge.fileSystemAction("write", tmpPy, content = code)
                    if (!wOk) {
                        ToolExecOutput(false, "Python (Termux)", wMsg)
                    } else {
                        val (ok, out) = termuxBridge.execPersistent("python3 '$tmpPy'; __EC=\$?; rm -f '$tmpPy'; exit \$__EC", timeoutSec)
                        ToolExecOutput(ok, "تنفيذ Python 3 (Termux)", out)
                    }
                } else {
                    val res = pyodideEngine.executePython(
                        code = code,
                        packages = pkgs,
                        workspaceRoot = terminalExecutor.workspaceRoot,
                        resetSession = resetSession,
                        timeoutSeconds = timeoutSec
                    )
                    ToolExecOutput(res.success, if (res.success) "تنفيذ Python 3 (Pyodide)" else "خطأ Python", res.output, res.generatedImages)
                }
            }

            "run_javascript_eval" -> {
                val code = args["code"]?.jsonPrimitive?.content.orEmpty()
                val res = googleSearcher.executeJavaScript(code, terminalExecutor.workspaceRoot)
                res.fold(
                    onSuccess = { out -> ToolExecOutput(true, "تنفيذ كود JavaScript", out) },
                    onFailure = { err -> ToolExecOutput(false, "خطأ في تنفيذ JS", err.message ?: "خطأ") }
                )
            }

            "run_typescript_check" -> {
                val entryOrCode = args["entry_or_code"]?.jsonPrimitive?.content.orEmpty()
                val emitJs = args["emit_js"]?.jsonPrimitive?.booleanOrNull ?: false
                val cachedTs = File(workspaceTools.toolsDir(), "runtime/typescript.js")
                val (ok, report) = googleSearcher.runTypeScriptCheck(entryOrCode, terminalExecutor.workspaceRoot, cachedTs, emitJs)
                ToolExecOutput(ok, "فحص TypeScript", report)
            }

            "webview_test_render" -> {
                val relPath = args["relative_path"]?.jsonPrimitive?.content
                val htmlContent = args["html_content"]?.jsonPrimitive?.content
                val testScript = args["test_script"]?.jsonPrimitive?.content
                val waitMs = args["wait_ms"]?.jsonPrimitive?.longOrNull ?: 1800L
                val vw = args["viewport_width"]?.jsonPrimitive?.intOrNull ?: 720
                val vh = args["viewport_height"]?.jsonPrimitive?.intOrNull ?: 1280
                val (ok, report, shotB64) = googleSearcher.renderAndTestHtmlInWebView(htmlContent, relPath, terminalExecutor.workspaceRoot, waitMs, testScript, vw, vh)
                ToolExecOutput(ok, "اختبار تصيير WebView (${relPath ?: "HTML"})", report, listOfNotNull(shotB64?.let { "image/webp" to it }))
            }

            "workspace_write_file" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val content = args["content"]?.jsonPrimitive?.content.orEmpty()
                val append = args["append"]?.jsonPrimitive?.booleanOrNull ?: false
                val res = terminalExecutor.writeWorkspaceFile(path, content, append)
                res.fold(
                    onSuccess = { f -> ToolExecOutput(true, "كتابة ملف مشروع: $path", "تم حفظ الملف (${f.length()} بايت) في مساحة العمل: $path") },
                    onFailure = { err -> ToolExecOutput(false, "فشل حفظ الملف", err.message ?: "خطأ") }
                )
            }

            "workspace_patch_file" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val editsList = args["edits"]?.jsonArray?.mapNotNull { el ->
                    val o = el.jsonObject
                    val oldT = o["old_text"]?.jsonPrimitive?.content
                    val newT = o["new_text"]?.jsonPrimitive?.content
                    if (oldT != null && newT != null) oldT to newT else null
                }.orEmpty()
                val startLine = args["start_line"]?.jsonPrimitive?.intOrNull
                val endLine = args["end_line"]?.jsonPrimitive?.intOrNull
                val replacement = args["replacement"]?.jsonPrimitive?.content
                val (ok, out) = workspaceTools.patchFile(path, editsList, startLine, endLine, replacement)
                ToolExecOutput(ok, "تعديل دقيق: $path", out)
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

            "workspace_grep" -> {
                val pattern = args["pattern"]?.jsonPrimitive?.content.orEmpty()
                val subDir = args["sub_dir"]?.jsonPrimitive?.content.orEmpty()
                val glob = args["file_glob"]?.jsonPrimitive?.content.orEmpty()
                val caseSensitive = args["case_sensitive"]?.jsonPrimitive?.booleanOrNull ?: false
                val ctxLines = args["context_lines"]?.jsonPrimitive?.intOrNull ?: 1
                val maxRes = args["max_results"]?.jsonPrimitive?.intOrNull ?: 80
                val (ok, out) = workspaceTools.grepWorkspace(pattern, subDir, glob, caseSensitive, ctxLines, maxRes)
                ToolExecOutput(ok, "بحث Grep: $pattern", out)
            }

            "workspace_tree" -> {
                val subDir = args["sub_dir"]?.jsonPrimitive?.content.orEmpty()
                val maxDepth = args["max_depth"]?.jsonPrimitive?.intOrNull ?: 5
                val (ok, out) = workspaceTools.getWorkspaceTree(subDir, maxDepth)
                ToolExecOutput(ok, "شجرة ملفات المشروع", out)
            }

            "workspace_manage" -> {
                val action = args["action"]?.jsonPrimitive?.content.orEmpty()
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val destPath = args["dest_path"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = workspaceTools.manageWorkspaceFiles(action, path, destPath)
                ToolExecOutput(ok, "إدارة ملفات ($action): $path", out)
            }

            "workspace_list_files" -> {
                val subDir = args["sub_dir"]?.jsonPrimitive?.content.orEmpty()
                val files = terminalExecutor.listWorkspaceFiles(subDir)
                val rootPath = terminalExecutor.workspaceRoot.canonicalPath
                val listing = files.joinToString("\n") { f -> "${f.canonicalPath.removePrefix(rootPath).trimStart('/')} (${f.length()} bytes)" }
                ToolExecOutput(true, "فحص ملفات مساحة العمل (${files.size})", listing.ifEmpty { "مساحة العمل فارغة حالياً." })
            }

            "workspace_send_file_to_chat" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val srcFile = workspaceTools.resolveReadableExternalOrWorkspace(path)
                if (srcFile == null || !srcFile.exists() || !srcFile.isFile) {
                    ToolExecOutput(false, "ملف غير موجود", "لم أجد الملف $path.")
                } else {
                    val id = UUID.randomUUID().toString()
                    val destFile = File(FileUtils.attachmentsDir(context), "${id}_${srcFile.name}")
                    srcFile.copyTo(destFile, overwrite = true)
                    val mime = FileUtils.guessMimeType(srcFile.name)
                    generatedAttachments.add(AttachmentItem(id, destFile.absolutePath, srcFile.name, mime, destFile.length(), mime.startsWith("image/")))
                    ToolExecOutput(true, "إرسال ملف من مساحة العمل: ${srcFile.name}", "تم إرسال ${srcFile.name} للمستخدم في المحادثة بنجاح.")
                }
            }

            "workspace_snapshot_diff" -> {
                val action = args["action"]?.jsonPrimitive?.content.orEmpty()
                val message = args["message"]?.jsonPrimitive?.content.orEmpty()
                val snapId = args["snapshot_id"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = workspaceTools.snapshotVersionControl(action, message, snapId)
                ToolExecOutput(ok, "إصدارات المشروع ($action)", out)
            }

            "sqlite_query" -> {
                val dbPath = args["db_path"]?.jsonPrimitive?.content.orEmpty()
                val sql = args["sql"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = workspaceTools.querySqlite(dbPath, sql)
                ToolExecOutput(ok, "SQLite: $dbPath", out)
            }

            "json_query" -> {
                val target = args["target_or_raw"]?.jsonPrimitive?.content.orEmpty()
                val expr = args["expression"]?.jsonPrimitive?.content ?: "."
                val (ok, out) = workspaceTools.queryJson(target, expr)
                ToolExecOutput(ok, "استعلام JSON", out)
            }

            "parse_document" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val pStart = args["page_start"]?.jsonPrimitive?.intOrNull ?: 1
                val pEnd = args["page_end"]?.jsonPrimitive?.intOrNull ?: 3
                val renderPdf = args["render_pdf_pages"]?.jsonPrimitive?.booleanOrNull ?: true
                val (ok, textOut, images) = workspaceTools.parseDocument(path, pStart, pEnd, renderPdf)
                ToolExecOutput(ok, "تحليل مستند: $path", textOut, images)
            }

            "github_tool" -> {
                val (ok, out) = workspaceTools.githubApiAction(
                    action = args["action"]?.jsonPrimitive?.content.orEmpty(),
                    owner = args["owner"]?.jsonPrimitive?.content.orEmpty(),
                    repo = args["repo"]?.jsonPrimitive?.content.orEmpty(),
                    path = args["path"]?.jsonPrimitive?.content.orEmpty(),
                    query = args["query"]?.jsonPrimitive?.content.orEmpty(),
                    ref = args["ref"]?.jsonPrimitive?.content.orEmpty(),
                    content = args["content"]?.jsonPrimitive?.content.orEmpty(),
                    commitMessage = args["commit_message"]?.jsonPrimitive?.content.orEmpty(),
                    token = args["token"]?.jsonPrimitive?.content.orEmpty()
                )
                ToolExecOutput(ok, "GitHub: ${args["action"]?.jsonPrimitive?.content.orEmpty()}", out)
            }

            "setup_dev_tools" -> {
                val action = args["action"]?.jsonPrimitive?.content ?: "inspect"
                val (ok, out) = workspaceTools.setupAndInspectToolchain(action)
                ToolExecOutput(ok, "تجهيز الأدوات: $action", out)
            }

            "plan_task_steps" -> {
                val goal = args["goal"]?.jsonPrimitive?.content.orEmpty()
                val steps = args["steps"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }.orEmpty()
                val (ok, out) = memoryAndTaskEngine.handleTaskTracker("create", bot.id, goal, steps)
                ToolExecOutput(ok, "تخطيط المهمة: ${goal.take(40)}", out)
            }

            "task_tracker" -> {
                val (ok, out) = memoryAndTaskEngine.handleTaskTracker(
                    action = args["action"]?.jsonPrimitive?.content ?: "get_status",
                    botId = bot.id,
                    goal = args["goal"]?.jsonPrimitive?.content.orEmpty(),
                    steps = args["steps"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content }.orEmpty(),
                    stepIndex = args["step_index"]?.jsonPrimitive?.intOrNull,
                    status = args["status"]?.jsonPrimitive?.content.orEmpty(),
                    notes = args["notes"]?.jsonPrimitive?.content.orEmpty()
                )
                ToolExecOutput(ok, "تتبع الخطة", out)
            }

            "memory_save" -> {
                val title = args["title"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = memoryAndTaskEngine.saveMemory(
                    botId = bot.id,
                    title = title,
                    content = args["content"]?.jsonPrimitive?.content.orEmpty(),
                    category = args["category"]?.jsonPrimitive?.content ?: "fact",
                    tags = args["tags"]?.jsonPrimitive?.content.orEmpty(),
                    importance = args["importance"]?.jsonPrimitive?.intOrNull ?: 5
                )
                ToolExecOutput(ok, "حفظ في الذاكرة الدائمة: $title", out)
            }

            "memory_search" -> {
                val query = args["query"]?.jsonPrimitive?.content.orEmpty()
                val (ok, out) = memoryAndTaskEngine.searchMemory(
                    query = query,
                    category = args["category"]?.jsonPrimitive?.content.orEmpty(),
                    limit = args["limit"]?.jsonPrimitive?.intOrNull ?: 12
                )
                ToolExecOutput(ok, "بحث الذاكرة: ${query.ifBlank { "الأحدث" }}", out)
            }

            "memory_delete" -> {
                val memId = args["memory_id"]?.jsonPrimitive?.longOrNull ?: -1L
                val (ok, out) = memoryAndTaskEngine.deleteMemory(memId)
                ToolExecOutput(ok, "حذف ذاكرة #$memId", out)
            }

            "spawn_subagent" -> {
                val role = args["role"]?.jsonPrimitive?.content ?: "specialist_analyst"
                val taskPrompt = args["task_prompt"]?.jsonPrimitive?.content.orEmpty()
                val allowWeb = args["allow_web"]?.jsonPrimitive?.booleanOrNull ?: false
                val modelOverride = args["model_override"]?.jsonPrimitive?.content.orEmpty()
                runSubAgent(bot, role, taskPrompt, allowWeb, modelOverride)
            }

            "web_search" -> {
                val query = args["query"]?.jsonPrimitive?.content.orEmpty()
                val res = geminiClient.groundedWebSearch(query, bot.modelId)
                res.fold(
                    onSuccess = { (ans, sources) ->
                        val srcTxt = sources.joinToString("\n") { "- ${it.title}: ${it.uri}" }
                        ToolExecOutput(true, "بحث ويب: $query", "$ans\n\nالمصادر:\n$srcTxt")
                    },
                    onFailure = { err -> ToolExecOutput(false, "فشل البحث", err.message ?: "خطأ") }
                )
            }

            "fetch_webpage" -> {
                val url = args["url"]?.jsonPrimitive?.content.orEmpty()
                geminiClient.fetchWebpageText(url).fold(
                    onSuccess = { content -> ToolExecOutput(true, "قراءة رابط ويب", content) },
                    onFailure = { err -> ToolExecOutput(false, "فشل فتح الرابط", err.message ?: "خطأ") }
                )
            }

            "fetch_rendered_webpage" -> {
                val url = args["url"]?.jsonPrimitive?.content.orEmpty()
                val waitMs = args["wait_ms"]?.jsonPrimitive?.longOrNull ?: 2200L
                googleSearcher.fetchRenderedWebpage(url, waitMs).fold(
                    onSuccess = { content -> ToolExecOutput(true, "متصفح WebView المصيّر", content) },
                    onFailure = { err -> ToolExecOutput(false, "فشل تصيير الصفحة", err.message ?: "خطأ") }
                )
            }

            "inspect_image" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val (ok, info, imgPair) = memoryAndTaskEngine.inspectImageFile(path, terminalExecutor.workspaceRoot)
                ToolExecOutput(ok, "فحص صورة بصرياً: $path", info, listOfNotNull(imgPair))
            }

            "inspect_media" -> {
                val path = args["path"]?.jsonPrimitive?.content.orEmpty()
                val frames = args["frame_count"]?.jsonPrimitive?.intOrNull ?: 3
                val (ok, info, mediaList) = memoryAndTaskEngine.inspectMediaFile(path, terminalExecutor.workspaceRoot, frames)
                ToolExecOutput(ok, "فحص وسائط: $path", info, mediaList)
            }

            "create_and_send_file" -> {
                val rawFilename = args["filename"]?.jsonPrimitive?.content ?: "document_${System.currentTimeMillis()}.txt"
                val content = args["content"]?.jsonPrimitive?.content.orEmpty()
                val format = args["format"]?.jsonPrimitive?.content?.lowercase() ?: rawFilename.substringAfterLast('.', "txt").lowercase()
                val safeName = rawFilename.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
                val finalName = if (safeName.contains('.')) safeName else "$safeName.$format"
                val id = UUID.randomUUID().toString()
                val outFile = File(FileUtils.attachmentsDir(context), "${id}_$finalName")
                if (format == "pdf") FileUtils.createPdfFromText(context, finalName.substringBeforeLast('.'), content, outFile) else outFile.writeText(content)
                val mime = FileUtils.guessMimeType(finalName)
                generatedAttachments.add(AttachmentItem(id, outFile.absolutePath, finalName, mime, outFile.length(), false))
                ToolExecOutput(true, "إنشاء وإرسال ملف: $finalName", "تم إنشاء الملف $finalName وإرفاقه بنجاح للمستخدم.")
            }

            "generate_and_send_image" -> {
                val prompt = args["prompt"]?.jsonPrimitive?.content.orEmpty()
                val id = UUID.randomUUID().toString()
                val fileName = "monolith_img_${System.currentTimeMillis()}.png"
                val outFile = File(FileUtils.attachmentsDir(context), "${id}_$fileName")
                geminiClient.generateImageToFile(prompt, outFile).fold(
                    onSuccess = { file ->
                        generatedAttachments.add(AttachmentItem(id, file.absolutePath, fileName, "image/png", file.length(), true))
                        ToolExecOutput(true, "توليد وإرسال صورة", "تم توليد الصورة وإرفاقها في المحادثة بنجاح.")
                    },
                    onFailure = { err -> ToolExecOutput(false, "فشل توليد الصورة", err.message ?: "تعذر توليد الصورة") }
                )
            }

            "download_and_send_file" -> {
                val url = args["url"]?.jsonPrimitive?.content.orEmpty()
                val rawName = args["filename"]?.jsonPrimitive?.content ?: "download_${System.currentTimeMillis()}"
                val safeName = rawName.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
                val id = UUID.randomUUID().toString()
                val outFile = File(FileUtils.attachmentsDir(context), "${id}_$safeName")
                geminiClient.downloadUrlToFile(url, outFile).fold(
                    onSuccess = { (file, mime) ->
                        generatedAttachments.add(AttachmentItem(id, file.absolutePath, safeName, mime, file.length(), mime.startsWith("image/")))
                        ToolExecOutput(true, "تنزيل وإرسال ملف: $safeName", "تم تنزيل الملف وإرساله للمستخدم بنجاح ($mime).")
                    },
                    onFailure = { err -> ToolExecOutput(false, "فشل التنزيل", err.message ?: "خطأ") }
                )
            }

            else -> ToolExecOutput(false, "أداة غير معروفة: $name", "الأداة غير مدعومة.")
        }
    }

    private suspend fun runSubAgent(
        parentBot: BotEntity,
        role: String,
        taskPrompt: String,
        allowWeb: Boolean,
        modelOverride: String
    ): ToolExecOutput {
        if (taskPrompt.isBlank()) return ToolExecOutput(false, "وكيل فرعي فارغ", "يرجى تمرير task_prompt.")
        val subModelId = modelOverride.trim().removePrefix("models/").ifEmpty { parentBot.modelId }
        val subBot = parentBot.copy(modelId = subModelId, webSearchEnabled = allowWeb, phoneControlEnabled = false, codingToolsEnabled = true)
        val subTools = buildSubAgentTools(allowWeb)
        val subSysPrompt = """
            أنت وكيل فرعي متخصص (الدور: $role) تعمل بسياق معزول لمساعدة الوكيل الرئيسي.
            نفّذ التحليل بدقة باستخدام الأدوات المتاحة (بما في ذلك Termux وworkspace ومتصفح الأتمتة)، ثم أعد تقريراً هندسياً مركزاً وموثقاً بأسماء الملفات وأرقام الأسطر والنتائج.
        """.trimIndent()

        val subContents = mutableListOf<JsonElement>(
            buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray { add(buildJsonObject { put("text", taskPrompt) }) })
            }
        )

        val dummyAttachments = mutableListOf<AttachmentItem>()
        for (subStep in 1..8) {
            updateLiveStatus("الوكيل الفرعي ($role) • خطوة $subStep...")
            val turn = executeSingleModelWithNetworkRetry(
                bot = subBot,
                contents = JsonArray(subContents),
                functionDeclarations = subTools,
                priorThoughts = "",
                alreadyWrittenAnswer = "",
                systemInstructionText = subSysPrompt,
                maxTransientNetRetries = 1,
                emitToMainLiveUi = false
            ).getOrElse { err ->
                return ToolExecOutput(false, "فشل الوكيل الفرعي ($role)", err.message ?: "خطأ")
            }

            if (turn.functionCalls.isEmpty()) {
                return ToolExecOutput(true, "تقرير الوكيل الفرعي ($role)", turn.text.ifBlank { "أنهى الوكيل الفرعي دون نص." })
            }

            subContents.add(buildJsonObject {
                put("role", "model")
                put("parts", json.parseToJsonElement(turn.rawModelPartsJson).jsonArray)
            })

            val respParts = mutableListOf<JsonObject>()
            val media = mutableListOf<Pair<String, String>>()
            for (call in turn.functionCalls) {
                val execOut = executeSingleTool(subBot, call.name, call.args, dummyAttachments)
                media.addAll(execOut.extraInlineMedia)
                respParts.add(buildJsonObject {
                    put("functionResponse", buildJsonObject {
                        put("name", call.name)
                        if (!call.id.isNullOrBlank()) put("id", call.id)
                        put("response", buildJsonObject {
                            put("success", execOut.success)
                            put("output", execOut.outputForModel)
                        })
                    })
                })
            }
            media.take(3).forEach { (m, b) ->
                respParts.add(buildJsonObject {
                    put("inlineData", buildJsonObject { put("mimeType", m); put("data", b) })
                })
            }
            subContents.add(buildJsonObject {
                put("role", "user")
                put("parts", JsonArray(respParts))
            })
        }
        return ToolExecOutput(true, "وكيل فرعي ($role)", "استنفد الوكيل الفرعي الحد الأقصى للخطوات (8).")
    }

    private fun buildSubAgentTools(allowWeb: Boolean): JsonArray {
        val list = mutableListOf<JsonObject>()
        list += toolSchema("workspace_read_file", "قراءة أسطر ملف من مساحة العمل", mapOf("path" to "STRING", "start_line" to "INTEGER", "end_line" to "INTEGER"), listOf("path"))
        list += toolSchema("workspace_grep", "بحث regex عبر ملفات المشروع", mapOf("pattern" to "STRING", "sub_dir" to "STRING", "file_glob" to "STRING"), listOf("pattern"))
        list += toolSchema("workspace_tree", "عرض شجرة الملفات", mapOf("sub_dir" to "STRING", "max_depth" to "INTEGER"))
        list += toolSchema("termux_status", "فحص جاهزية جسر Termux والأدوات")
        list += toolSchema("termux_fs", "قراءة/بحث/تصفح ملفات Termux", mapOf("action" to "STRING", "path" to "STRING", "pattern" to "STRING", "start_line" to "INTEGER", "end_line" to "INTEGER"), listOf("action", "path"))
        list += toolSchema("sqlite_query", "استعلام SQL على قاعدة بيانات", mapOf("db_path" to "STRING", "sql" to "STRING"), listOf("db_path", "sql"))
        list += toolSchema("json_query", "فحص واستعلام JSON", mapOf("target_or_raw" to "STRING", "expression" to "STRING"), listOf("target_or_raw"))
        list += toolSchema("parse_document", "قراءة ملفات PDF/DOCX/XLSX/PPTX/ZIP", mapOf("path" to "STRING", "page_start" to "INTEGER", "page_end" to "INTEGER"), listOf("path"))
        list += toolSchema("run_python", "تشغيل Python 3 للتحليل والاختبار", mapOf("code" to "STRING", "runtime" to "STRING"), listOf("code"))
        list += toolSchema("run_javascript_eval", "تشغيل JavaScript للتحليل", mapOf("code" to "STRING"), listOf("code"))
        list += toolSchema("run_typescript_check", "فحص أخطاء TypeScript (ES2022 + DOM)", mapOf("entry_or_code" to "STRING"), listOf("entry_or_code"))
        list += toolSchema("browser_automate", "أتمتة متصفح Chromium مع التقاط Console/Network", mapOf("url_or_path" to "STRING", "actions" to "ACTIONS_ARRAY"), listOf("url_or_path"))
        list += toolSchema("code_lint_format", "فحص الكود بـ ruff أو eslint أو prettier عبر Termux", mapOf("tool" to "STRING", "target_path" to "STRING"), listOf("tool", "target_path"))
        list += toolSchema("inspect_image", "فحص صورة بصرياً", mapOf("path" to "STRING"), listOf("path"))
        list += toolSchema("memory_search", "بحث في الذاكرة الدائمة", mapOf("query" to "STRING"))
        if (allowWeb) {
            list += toolSchema("web_search", "بحث ويب", mapOf("query" to "STRING"), listOf("query"))
            list += toolSchema("fetch_webpage", "قراءة رابط ويب", mapOf("url" to "STRING"), listOf("url"))
            list += toolSchema("fetch_rendered_webpage", "قراءة رابط ويب بعد تصيير JS", mapOf("url" to "STRING"), listOf("url"))
        }
        return JsonArray(list)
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
        return ToolExecOutput(false, "خدمة إمكانية الوصول غير مفعلة", "لا يمكن تنفيذ الإجراء لأن خدمة إمكانية الوصول (Monolith BOT) غير مفعلة.")
    }

    private fun bitmapToUltraCompactWebPBase64(bitmap: Bitmap): String {
        val maxDim = 640
        val w = bitmap.width
        val h = bitmap.height
        val scaled = if (w > maxDim || h > maxDim) {
            val ratio = maxDim.toFloat() / maxOf(w, h).toFloat()
            Bitmap.createScaledBitmap(bitmap, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
        } else bitmap
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 48, out)
        if (scaled !== bitmap) scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun buildDynamicSystemInstruction(bot: BotEntity): String {
        val accActive = BotAccessibilityService.isRunning.value
        val tmInstalled = termuxBridge.isTermuxInstalled()
        val tmPerm = termuxBridge.isRunCommandPermissionGranted()
        val dm = context.resources.displayMetrics
        return buildString {
            append(bot.systemPrompt.trim())
            append("\n\n[بيئة التشغيل والترسانة الهندسية الكاملة]")
            append("\n• الجهاز: Realme GT Master Edition • Android 13 (arm64-v8a) | الدقة: ${dm.widthPixels}x${dm.heightPixels} | راعِ ترشيد الـ RAM عند تشغيل المهام الثقيلة.")
            append("\n• التحكم بالهاتف: ${if (accActive) "نشط وجاهز (الإيماءات، الإشعارات، الحافظة، Intent)" else "غير مفعل"}")
            append("\n• جسر Termux الرسمي (RUN_COMMAND): ${when {
                tmInstalled && tmPerm -> "متصل ومصرح به ✓ (استخدم termux_status لفحص الأدوات المثبتة، وtermux_fs للوصول لكل ملفات ~/ و\$PREFIX/، وtermux_exec لأوامر Linux/ARM64، وtermux_transfer لنقل الملفات بين workspace وTermux!)"
                tmInstalled -> "مثبت لكن يحتاج منح صلاحية RUN_COMMAND وتفعيل allow-external-apps = true من شاشة الصلاحيات."
                else -> "غير مثبت."
            }}")
            if (bot.codingToolsEnabled) {
                append("\n• ترسانة التطوير والتحليل: `termux_exec`/`termux_fs`/`termux_transfer`/`termux_background`/`termux_setup_tools`، `git_tool` الحقيقي، `run_python` (يدعم Pyodide 3.12 المصلَح + termux الأصلي)، `run_typescript_check` (ES2022 + DOM كامل)، `run_esbuild_bundle` (esbuild-wasm أو Termux)، `media_ocr_tool` (FFmpeg/FFprobe/ImageMagick/Tesseract عربي+إنجليزي)، `android_apk_build` (aapt2+javac/ecj+d8/dx+zipalign+apksigner)، `adb_tool` (Wireless ADB)، `code_lint_format` (ruff/eslint/prettier)، `browser_automate` (أتمتة متصفح Chromium بالتفاعل المتتالي + التقاط Network/Console)، `webview_test_render`، `workspace_patch_file`/`grep`/`tree`/`snapshot_diff`، `sqlite_query`/`json_query`/`parse_document`، `github_tool`.")
            }
            if (bot.webSearchEnabled) {
                append("\n• الويب: `web_search` متعدد المصادر، `fetch_webpage`، و`fetch_rendered_webpage`.")
            }
            append("\n• التنظيم والذاكرة: ذاكرة دائمة FTS4 (`memory_save`/`memory_search`)، متتبع خطط (`task_tracker`)، ووكيل فرعي (`spawn_subagent`).")
            append("\n• قواعد العمل الذهبية: (1) إذا كان Termux متاحاً وفيه الأداة الأصلية (python3, git, rg, ffmpeg, esbuild, clang...) ففضّله للمهام الثقيلة لأنه يعمل خارج عملية التطبيق وبسرعة ARM64 أصلية. (2) عند تعديل الملفات استخدم `workspace_patch_file` أو `termux_fs(patch)` بدلاً من إعادة كتابة الملف كاملاً. (3) عند بناء صفحة أو تطبيق ويب اختبره عبر `browser_automate` أو `webview_test_render` للتحقق بصرياً ومن خلوه من أخطاء Console/Network قبل التسليم. (4) ضع الأكواد دائماً داخل ```lang ... ```.")
        }
    }

    private fun describeToolAction(name: String): String {
        return when (name) {
            "termux_status" -> "يفحص جسر Termux وأدوات Linux..."
            "termux_exec" -> "ينفّذ أمراً في بيئة Termux ARM64..."
            "termux_fs" -> "يتعامل مع ملفات Termux..."
            "termux_transfer" -> "ينقل ملفاً بين workspace وTermux..."
            "termux_background" -> "يدير عملية خلفية في Termux..."
            "termux_setup_tools" -> "يثبّت أدوات داخل Termux..."
            "git_tool" -> "ينفّذ أمر Git حقيقي..."
            "run_esbuild_bundle" -> "يحزّم المشروع بـ esbuild..."
            "media_ocr_tool" -> "يعالج الوسائط/يقرأ النص (FFmpeg/OCR)..."
            "android_apk_build" -> "يبني ويوقّع ملف APK عبر Termux..."
            "adb_tool" -> "يتواصل عبر Wireless ADB..."
            "code_lint_format" -> "يفحص/ينسّق الكود (ruff/eslint/prettier)..."
            "browser_automate" -> "ينفذ أتمتة المتصفح ويفحص Network/Console..."
            "capture_and_see_screen" -> "يلتقط ويرى الشاشة لحظياً..."
            "tap_coordinates", "tap_normalized", "double_tap", "long_press" -> "ينقر على الشاشة..."
            "swipe_screen", "scroll_screen" -> "يمرر الشاشة..."
            "click_by_text" -> "ينقر على العنصر المطلوب..."
            "input_text" -> "يكتب النص على الهاتف..."
            "open_app" -> "يفتح التطبيق..."
            "list_installed_apps" -> "يفحص التطبيقات المثبتة..."
            "global_action" -> "ينفذ زر النظام..."
            "clipboard_get", "clipboard_set" -> "يتعامل مع الحافظة..."
            "launch_intent" -> "يشغّل رابطاً أو شاشة نظام..."
            "get_notifications" -> "يقرأ الإشعارات..."
            "run_terminal_command", "run_terminal_background" -> "ينفذ في الطرفية الداخلية..."
            "run_python" -> "يشغّل محرك Python 3..."
            "run_javascript_eval" -> "يشغّل JavaScript + MonolithFS..."
            "run_typescript_check" -> "يفحص TypeScript (ES2022 + DOM)..."
            "webview_test_render" -> "يختبر الصفحة ويصوّرها في WebView..."
            "workspace_write_file", "workspace_patch_file", "workspace_read_file", "workspace_list_files", "workspace_tree", "workspace_manage" -> "يدير ملفات المشروع..."
            "workspace_grep" -> "يبحث داخل ملفات المشروع..."
            "workspace_snapshot_diff" -> "يدير لقطات الإصدارات..."
            "workspace_send_file_to_chat" -> "يرسل ملف المشروع..."
            "sqlite_query" -> "يستعلم قاعدة بيانات SQLite..."
            "json_query" -> "يستعلم بيانات JSON..."
            "parse_document" -> "يحلل المستند (PDF/Office)..."
            "github_tool" -> "يتصل بـ GitHub..."
            "setup_dev_tools" -> "يفحص/يجهّز أدوات التطوير..."
            "plan_task_steps", "task_tracker" -> "يدير خطة العمل..."
            "memory_save", "memory_search", "memory_delete" -> "يستخدم الذاكرة الدائمة..."
            "spawn_subagent" -> "يفوّض وكيلاً فرعياً..."
            "web_search", "fetch_webpage", "fetch_rendered_webpage" -> "يبحث ويتصفح الويب..."
            "inspect_image", "inspect_media" -> "يفحص الصورة/الوسائط..."
            "create_and_send_file" -> "ينشئ ويرسل ملفاً..."
            "generate_and_send_image" -> "يولّد ويرسل صورة..."
            "download_and_send_file" -> "ينزّل ويرسل ملفاً..."
            else -> "ينفذ أداة..."
        }
    }

    private fun buildToolDeclarations(bot: BotEntity, includeSubAgent: Boolean): JsonArray {
        val list = mutableListOf<JsonObject>()

        if (bot.phoneControlEnabled) {
            list += toolSchema("capture_and_see_screen", "يلتقط لقطة شاشة لحظية ويقرأ عناصر الواجهة الحالية.")
            list += toolSchema("tap_coordinates", "ينقر بإحداثيات الشاشة الحقيقية (x, y).", mapOf("x" to "NUMBER", "y" to "NUMBER"), listOf("x", "y"))
            list += toolSchema("tap_normalized", "ينقر بإحداثيات نسبية 0..1000.", mapOf("x" to "NUMBER", "y" to "NUMBER"), listOf("x", "y"))
            list += toolSchema("double_tap", "نقر مزدوج على (x, y).", mapOf("x" to "NUMBER", "y" to "NUMBER"), listOf("x", "y"))
            list += toolSchema("long_press", "ضغط مطول على (x, y).", mapOf("x" to "NUMBER", "y" to "NUMBER"), listOf("x", "y"))
            list += toolSchema("swipe_screen", "سحب من نقطة إلى أخرى.", mapOf("start_x" to "NUMBER", "start_y" to "NUMBER", "end_x" to "NUMBER", "end_y" to "NUMBER", "duration_ms" to "INTEGER"), listOf("start_x", "start_y", "end_x", "end_y"))
            list += toolSchema("click_by_text", "ينقر على عنصر بالنص أو الوصف.", mapOf("text" to "STRING"), listOf("text"))
            list += toolSchema("input_text", "يكتب نصاً داخل الحقل المفعّل.", mapOf("text" to "STRING", "replace_existing" to "BOOLEAN", "submit_enter" to "BOOLEAN"), listOf("text"))
            list += toolSchema("scroll_screen", "يمرر الشاشة: up, down, left, right.", mapOf("direction" to "STRING"), listOf("direction"))
            list += toolSchema("open_app", "يفتح تطبيقاً مثبتاً.", mapOf("app_name" to "STRING"), listOf("app_name"))
            list += toolSchema("list_installed_apps", "يسرد التطبيقات المثبتة.", mapOf("filter_query" to "STRING"))
            list += toolSchema("global_action", "أزرار النظام: back, home, recents, notifications, quick_settings.", mapOf("action" to "STRING"), listOf("action"))
            list += toolSchema("wait_seconds", "ينتظر ثواني ثم يقرأ الشاشة.", mapOf("seconds" to "INTEGER"), listOf("seconds"))
            list += toolSchema("clipboard_get", "يقرأ الحافظة.")
            list += toolSchema("clipboard_set", "ينسخ نصاً إلى الحافظة.", mapOf("text" to "STRING"), listOf("text"))
            list += toolSchema("launch_intent", "يفتح رابطاً عميقاً أو شاشة إعدادات (url|settings|dial|share_text).", mapOf("action_type" to "STRING", "target" to "STRING", "extra_text" to "STRING"), listOf("action_type", "target"))
            list += toolSchema("get_notifications", "يقرأ أحدث الإشعارات الملتقطة.", mapOf("limit" to "INTEGER", "package_filter" to "STRING", "clear_after" to "BOOLEAN"))
        }

        if (bot.codingToolsEnabled) {
            // === جسر Termux الكامل والأدوات الجديدة ===
            list += toolSchema("termux_status", "يفحص اتصال جسر Termux والصلاحية وتخزين ~/storage وجميع الأدوات المثبتة والمفقودة.")
            list += toolSchema("termux_exec", "ينفذ أوامر Linux/ARM64 الحقيقية داخل Termux بجلسة مستمرة تحفظ cd وexport وتحمي من حد Binder 100KB (يحفظ المخرجات الضخمة في ~/.monolith_logs/).", mapOf("command" to "STRING", "timeout_seconds" to "INTEGER", "workdir" to "STRING", "stdin" to "STRING", "open_in_termux_ui" to "BOOLEAN", "reset_session" to "BOOLEAN"), listOf("command"))
            list += toolSchema("termux_fs", "وصول كامل لجميع ملفات Termux (~/ و\$PREFIX/ و~/storage/): list, tree, stat, read, write, append, patch, grep (يفضّل rg), find (يفضّل fd), mkdir, delete, move, copy, chmod.", mapOf("action" to "STRING", "path" to "STRING", "dest_path" to "STRING", "content" to "STRING", "old_text" to "STRING", "new_text" to "STRING", "pattern" to "STRING", "start_line" to "INTEGER", "end_line" to "INTEGER", "max_depth" to "INTEGER", "mode" to "STRING"), listOf("action", "path"))
            list += toolSchema("termux_transfer", "ينقل أي ملف (نصي أو ثنائي) بين workspace وTermux مع تحقق SHA-256 (direction: workspace_to_termux | termux_to_workspace).", mapOf("direction" to "STRING", "workspace_path" to "STRING", "termux_path" to "STRING"), listOf("direction", "workspace_path", "termux_path"))
            list += toolSchema("termux_background", "يدير العمليات والخوادم الطويلة في خلفية Termux: start, list, read_log, stop.", mapOf("action" to "STRING", "command" to "STRING", "process_id" to "STRING", "tail_lines" to "INTEGER"), listOf("action"))
            list += toolSchema("termux_setup_tools", "يثبّت حزم الترسانة تلقائياً داخل Termux: core, dev, web, media, ocr (يشمل العربية ara.traineddata), android_build (يشمل android-33.jar), network (ssh/rsync/adb), search (rg/fd/ruff/eslint/prettier), all.", mapOf("suite" to "STRING"), listOf("suite"))
            list += toolSchema("git_tool", "ينفّذ أوامر Git الحقيقية محلياً عبر Termux (clone, status, diff, log, branch, commit, push, pull, rebase, stash...).", mapOf("args" to "STRING", "target_dir" to "STRING", "timeout_seconds" to "INTEGER"), listOf("args"))
            list += toolSchema("run_esbuild_bundle", "يحزّم ويصغّر مشاريع JS/TS/JSX/CSS بـ esbuild (runtime: wasm المدمج أو termux الأصلي).", mapOf("entry_file" to "STRING", "output_file" to "STRING", "minify" to "BOOLEAN", "format" to "STRING", "runtime" to "STRING"), listOf("entry_file", "output_file"))
            list += toolSchema("media_ocr_tool", "معالجة فيديو/صوت/صور وقراءة نصوص OCR عربي+إنجليزي عبر Termux (tool: ffmpeg | ffprobe | magick | ocr).", mapOf("tool" to "STRING", "input_path" to "STRING", "output_path" to "STRING", "args" to "STRING", "ocr_langs" to "STRING", "is_termux_path" to "BOOLEAN"), listOf("tool", "input_path"))
            list += toolSchema("android_apk_build", "يبني ويوقّع ملف APK كامل من مشروع Android/Java داخل Termux (aapt2 + javac/ecj + d8/dx + zipalign + apksigner) ويرسله للمحادثة.", mapOf("project_dir" to "STRING", "output_apk_name" to "STRING", "send_to_chat" to "BOOLEAN"), listOf("project_dir"))
            list += toolSchema("adb_tool", "يتعامل مع Wireless ADB عبر Termux android-tools (devices, pair, connect, shell logcat -d -t 80, install, dumpsys...).", mapOf("args" to "STRING"), listOf("args"))
            list += toolSchema("code_lint_format", "يفحص وينسّق الكود بـ ruff (Python) أو eslint/prettier (JS/TS/JSON/HTML/CSS) عبر Termux.", mapOf("tool" to "STRING", "target_path" to "STRING", "fix" to "BOOLEAN", "is_termux_path" to "BOOLEAN"), listOf("tool", "target_path"))
            list += toolSchema("browser_automate", "أتمتة متصفح Chromium كاملة بالتفاعل المتتالي (wait, wait_for, click, type, select, scroll, eval, goto, screenshot) مع التقاط مستمر لطلبات fetch/XHR وConsole وأخطاء JS وصورة الشاشة.", mapOf("url_or_path" to "STRING", "actions" to "ACTIONS_ARRAY", "viewport_width" to "INTEGER", "viewport_height" to "INTEGER", "capture_screenshot" to "BOOLEAN", "timeout_seconds" to "INTEGER"), listOf("url_or_path"))

            // === الأدوات الداخلية المصلحة ===
            list += toolSchema("run_terminal_command", "ينفذ أوامر Android Shell داخلية في جلسة مستمرة تحفظ cd وexport (دوال javac/dx محمية من خطأ SELinux 126).", mapOf("command" to "STRING", "timeout_seconds" to "INTEGER", "reset_session" to "BOOLEAN"), listOf("command"))
            list += toolSchema("run_terminal_background", "يدير العمليات في خلفية التطبيق: start, list, read_log, stop.", mapOf("action" to "STRING", "command" to "STRING", "process_id" to "STRING", "tail_lines" to "INTEGER"), listOf("action"))
            list += toolSchema("run_python", "يشغّل Python 3 — runtime='pyodide' (Pyodide 3.12 المصلَح + مزامنة workspace + صور matplotlib) أو runtime='termux' (Python ARM64 الأصلي السريع).", mapOf("code" to "STRING", "packages" to "ARRAY", "reset_session" to "BOOLEAN", "timeout_seconds" to "INTEGER", "runtime" to "STRING"), listOf("code"))
            list += toolSchema("run_javascript_eval", "يشغّل JavaScript (async/await) مع وصول كامل لملفات workspace عبر MonolithFS.", mapOf("code" to "STRING"), listOf("code"))
            list += toolSchema("run_typescript_check", "يفحص أخطاء TypeScript 5.6 ويترجمه مع تمرير كامل مكتبات ES2022 + DOM + Node shim.", mapOf("entry_or_code" to "STRING", "emit_js" to "BOOLEAN"), listOf("entry_or_code"))
            list += toolSchema("webview_test_render", "يختبر صفحة HTML/CSS/JS في WebView، يشغّل test_script، يجلب أخطاء Console، ويلتقط لقطة شاشة بصرية.", mapOf("relative_path" to "STRING", "html_content" to "STRING", "test_script" to "STRING", "wait_ms" to "INTEGER", "viewport_width" to "INTEGER", "viewport_height" to "INTEGER"))
            list += toolSchema("workspace_write_file", "يكتب أو يُنشئ ملفاً في مساحة العمل.", mapOf("path" to "STRING", "content" to "STRING", "append" to "BOOLEAN"), listOf("path", "content"))
            list += toolSchema("workspace_patch_file", "يعدّل أجزاء محددة من ملف دون إعادة كتابته كاملاً.", mapOf("path" to "STRING", "edits" to "PATCH_EDITS_ARRAY", "start_line" to "INTEGER", "end_line" to "INTEGER", "replacement" to "STRING"), listOf("path"))
            list += toolSchema("workspace_read_file", "يقرأ أسطراً مرقمة من ملف في مساحة العمل.", mapOf("path" to "STRING", "start_line" to "INTEGER", "end_line" to "INTEGER"), listOf("path"))
            list += toolSchema("workspace_grep", "يبحث بالـ Regex في ملفات المشروع.", mapOf("pattern" to "STRING", "sub_dir" to "STRING", "file_glob" to "STRING", "case_sensitive" to "BOOLEAN", "context_lines" to "INTEGER", "max_results" to "INTEGER"), listOf("pattern"))
            list += toolSchema("workspace_tree", "يعرض شجرة مجلدات وملفات المشروع.", mapOf("sub_dir" to "STRING", "max_depth" to "INTEGER"))
            list += toolSchema("workspace_manage", "إدارة ملفات المشروع: mkdir, delete, move, rename, copy, zip, unzip.", mapOf("action" to "STRING", "path" to "STRING", "dest_path" to "STRING"), listOf("action", "path"))
            list += toolSchema("workspace_list_files", "يسرد قائمة ملفات مساحة العمل.", mapOf("sub_dir" to "STRING"))
            list += toolSchema("workspace_send_file_to_chat", "يرسل ملفاً من مساحة العمل أو الجهاز في المحادثة.", mapOf("path" to "STRING"), listOf("path"))
            list += toolSchema("workspace_snapshot_diff", "نظام إصدارات محلي للمشروع (commit, status, diff, log, restore).", mapOf("action" to "STRING", "message" to "STRING", "snapshot_id" to "STRING"), listOf("action"))
            list += toolSchema("sqlite_query", "ينفذ استعلامات SQL على SQLite.", mapOf("db_path" to "STRING", "sql" to "STRING"), listOf("db_path", "sql"))
            list += toolSchema("json_query", "يفحص ويستعلم مسارات JSON.", mapOf("target_or_raw" to "STRING", "expression" to "STRING"), listOf("target_or_raw"))
            list += toolSchema("parse_document", "يستخرج النص والجداول/صور الصفحات من PDF, DOCX, XLSX, PPTX, ZIP.", mapOf("path" to "STRING", "page_start" to "INTEGER", "page_end" to "INTEGER", "render_pdf_pages" to "BOOLEAN"), listOf("path"))
            list += toolSchema("github_tool", "يتعامل مع GitHub API مباشرة.", mapOf("action" to "STRING", "owner" to "STRING", "repo" to "STRING", "path" to "STRING", "query" to "STRING", "ref" to "STRING", "content" to "STRING", "commit_message" to "STRING", "token" to "STRING"), listOf("action"))
            list += toolSchema("setup_dev_tools", "يفحص أو يثبّت الأدوات المدمجة: inspect, install_all, install_pyodide, install_typescript, install_esbuild, install_android_jar, install_ecj, install_dx.", mapOf("action" to "STRING"), listOf("action"))
        }

        list += toolSchema("plan_task_steps", "ينشئ خطة خطوات مرقمة.", mapOf("goal" to "STRING", "steps" to "ARRAY"), listOf("goal", "steps"))
        list += toolSchema("task_tracker", "يدير حالة خطوات المهمة.", mapOf("action" to "STRING", "goal" to "STRING", "steps" to "ARRAY", "step_index" to "INTEGER", "status" to "STRING", "notes" to "STRING"), listOf("action"))
        list += toolSchema("memory_save", "يحفظ معلومة في الذاكرة الدائمة SQLite FTS4.", mapOf("title" to "STRING", "content" to "STRING", "category" to "STRING", "tags" to "STRING", "importance" to "INTEGER"), listOf("title", "content"))
        list += toolSchema("memory_search", "يبحث في الذاكرة الدائمة (FTS4).", mapOf("query" to "STRING", "category" to "STRING", "limit" to "INTEGER"))
        list += toolSchema("memory_delete", "يحذف مدخلاً من الذاكرة الدائمة.", mapOf("memory_id" to "INTEGER"), listOf("memory_id"))

        if (includeSubAgent) {
            list += toolSchema("spawn_subagent", "يفوّض مهمة تحليل/مراجعة/اختبار لوكيل فرعي بسياق نظيف.", mapOf("role" to "STRING", "task_prompt" to "STRING", "allow_web" to "BOOLEAN", "model_override" to "STRING"), listOf("role", "task_prompt"))
        }

        if (bot.webSearchEnabled) {
            list += toolSchema("web_search", "يبحث في الويب عبر Google ومصادر متعددة.", mapOf("query" to "STRING"), listOf("query"))
            list += toolSchema("fetch_webpage", "يقرأ محتوى أي رابط ويب.", mapOf("url" to "STRING"), listOf("url"))
            list += toolSchema("fetch_rendered_webpage", "يقرأ رابط ويب بعد تصيير JavaScript في WebView.", mapOf("url" to "STRING", "wait_ms" to "INTEGER"), listOf("url"))
            list += toolSchema("download_and_send_file", "ينزّل ملفاً أو صورة من رابط ويرسله في المحادثة.", mapOf("url" to "STRING", "filename" to "STRING"), listOf("url", "filename"))
        }

        list += toolSchema("inspect_image", "يفحص أي صورة بصرياً بدقة عالية.", mapOf("path" to "STRING"), listOf("path"))
        list += toolSchema("inspect_media", "يحلل الصوت أو يستخرج إطارات الفيديو.", mapOf("path" to "STRING", "frame_count" to "INTEGER"), listOf("path"))
        list += toolSchema("create_and_send_file", "ينشئ ملفاً (txt, md, json, csv, html, pdf) ويرسله في المحادثة.", mapOf("filename" to "STRING", "content" to "STRING", "format" to "STRING"), listOf("filename", "content"))
        list += toolSchema("generate_and_send_image", "يولّد صورة من وصف نصي ويرسلها للمستخدم.", mapOf("prompt" to "STRING"), listOf("prompt"))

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
                            when (typeStr) {
                                "ARRAY" -> put(k, buildJsonObject {
                                    put("type", "ARRAY")
                                    put("items", buildJsonObject { put("type", "STRING") })
                                })
                                "PATCH_EDITS_ARRAY" -> put(k, buildJsonObject {
                                    put("type", "ARRAY")
                                    put("items", buildJsonObject {
                                        put("type", "OBJECT")
                                        put("properties", buildJsonObject {
                                            put("old_text", buildJsonObject { put("type", "STRING") })
                                            put("new_text", buildJsonObject { put("type", "STRING") })
                                        })
                                        put("required", buildJsonArray {
                                            add(JsonPrimitive("old_text"))
                                            add(JsonPrimitive("new_text"))
                                        })
                                    })
                                })
                                "ACTIONS_ARRAY" -> put(k, buildJsonObject {
                                    put("type", "ARRAY")
                                    put("items", buildJsonObject {
                                        put("type", "OBJECT")
                                        put("properties", buildJsonObject {
                                            put("type", buildJsonObject { put("type", "STRING") })
                                            put("url", buildJsonObject { put("type", "STRING") })
                                            put("selector", buildJsonObject { put("type", "STRING") })
                                            put("text", buildJsonObject { put("type", "STRING") })
                                            put("value", buildJsonObject { put("type", "STRING") })
                                            put("ms", buildJsonObject { put("type", "INTEGER") })
                                            put("timeout_ms", buildJsonObject { put("type", "INTEGER") })
                                            put("x", buildJsonObject { put("type", "NUMBER") })
                                            put("y", buildJsonObject { put("type", "NUMBER") })
                                            put("submit", buildJsonObject { put("type", "BOOLEAN") })
                                            put("script", buildJsonObject { put("type", "STRING") })
                                        })
                                        put("required", buildJsonArray { add(JsonPrimitive("type")) })
                                    })
                                })
                                else -> put(k, buildJsonObject { put("type", typeStr) })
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
