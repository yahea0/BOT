package com.yahea.bot.automation

import android.content.Context
import android.util.Base64
import com.yahea.bot.data.AttachmentItem
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ChatMessageEntity
import com.yahea.bot.data.GroundingSource
import com.yahea.bot.data.PendingAttachment
import com.yahea.bot.data.ToolExecutionLog
import com.yahea.bot.network.FunctionCallPart
import com.yahea.bot.network.GeminiApiClient
import com.yahea.bot.utils.FileUtils
import com.yahea.bot.voice.VoiceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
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
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class AgentUiState(
    val isRunning: Boolean = false,
    val activeBotId: String? = null,
    val statusText: String = "",
    val stepIndex: Int = 0,
    val liveWatchActive: Boolean = false
)

class AgentEngine(
    private val context: Context,
    private val database: BotDatabase,
    private val geminiClient: GeminiApiClient,
    private val voiceManager: VoiceManager,
    private val json: Json
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _uiState = MutableStateFlow(AgentUiState())
    val uiState = _uiState.asStateFlow()

    private val _selectedBotId = MutableStateFlow("default-monolith-agent")
    val selectedBotId = _selectedBotId.asStateFlow()

    private var activeTaskJob: Job? = null
    private var liveWatchJob: Job? = null
    private var lastAutoVisionAtMs: Long = 0L

    fun setSelectedBotId(botId: String) {
        _selectedBotId.value = botId
    }

    fun stopCurrentTask() {
        activeTaskJob?.cancel()
        activeTaskJob = null
        _uiState.value = _uiState.value.copy(isRunning = false, statusText = "", stepIndex = 0)
        voiceManager.markIdleIfNotInCall()
    }

    /**
     * تفعيل/إيقاف مراقبة الشاشة اللحظية التلقائية للتصرف الفوري
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun setLiveVisionWatcher(enabled: Boolean, botId: String) {
        liveWatchJob?.cancel()
        liveWatchJob = null
        _uiState.value = _uiState.value.copy(liveWatchActive = enabled)

        if (!enabled) return

        liveWatchJob = scope.launch {
            BotAccessibilityService.screenSignals
                .debounce(1800L)
                .collectLatest { signal ->
                    val bot = database.botDao().getById(botId) ?: return@collectLatest
                    if (!bot.liveVisionEnabled) return@collectLatest
                    if (_uiState.value.isRunning) return@collectLatest
                    if (signal.packageName == context.packageName) return@collectLatest

                    val now = System.currentTimeMillis()
                    if (now - lastAutoVisionAtMs < 6500L) return@collectLatest
                    lastAutoVisionAtMs = now

                    inspectScreenProactively(bot)
                }
        }
    }

    private suspend fun inspectScreenProactively(bot: BotEntity) {
        val service = BotAccessibilityService.instance.value ?: return
        val hierarchy = service.dumpScreenHierarchyText()
        val bmp = service.captureScreenBitmap()
        val parts = mutableListOf<JsonElement>()

        if (bmp != null) {
            val baos = ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, baos)
            bmp.recycle()
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            parts.add(buildJsonObject {
                put("inlineData", buildJsonObject {
                    put("mimeType", "image/jpeg")
                    put("data", b64)
                })
            })
        }

        val recentMessages = database.chatMessageDao().getForBotOnce(bot.id).takeLast(6)
        val contextSummary = recentMessages.joinToString("\n") {
            "${if (it.role == "model") "المساعد" else "المستخدم"}: ${it.text.take(180)}"
        }

        parts.add(buildJsonObject {
            put(
                "text",
                """
                [وضع الرؤية اللحظية التلقائية نشط]
                آخر سياق حديث بينكما:
                $contextSummary

                عناصر الشاشة الحالية:
                $hierarchy

                إذا كان يوجد على الشاشة شيء يرتبط بمهمة طلبها المستخدم للتو أو نافذة منبثقة/إذن/مشكلة تتطلب تصرفاً مباشراً أو تنبيهاً مفيداً، نفّذ الأداة المناسبة أو أخبر المستخدم بإيجاز. أما إذا كانت الشاشة طبيعية ولا تتطلب تدخلاً فورياً فأجب بالكلمة الدقيقة فقط: NO_ACTION
                """.trimIndent()
            )
        })

        val res = geminiClient.generateTurn(
            bot = bot,
            contents = buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", JsonArray(parts))
                })
            },
            functionDeclarations = if (bot.phoneControlEnabled) buildToolDeclarations(bot) else null,
            enableNativeSearch = false,
            systemInstructionText = bot.systemPrompt
        )

        val turn = res.getOrNull() ?: return
        if (turn.functionCalls.isNotEmpty()) {
            // تنفيذ المهمة الفورية مباشرة عبر تدفق كامل
            runAgentLoopForExistingPrompt(
                bot = bot,
                initialContents = buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", JsonArray(parts))
                    })
                },
                speakResult = bot.voiceRepliesEnabled
            )
        } else if (turn.text.isNotBlank() && !turn.text.trim().equals("NO_ACTION", ignoreCase = true)) {
            val botMsg = ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                role = "model",
                text = "👁️ [رؤية لحظية]\n${turn.text}",
                thoughtsText = turn.thoughtsText,
                rawModelPartsJson = turn.rawModelPartsJson,
                timestampMs = System.currentTimeMillis()
            )
            database.chatMessageDao().upsert(botMsg)
            if (bot.voiceRepliesEnabled) {
                voiceManager.speak(turn.text) {
                    voiceManager.resumeHandsFreeListeningIfActive()
                }
            }
        }
    }

    fun submitUserMessage(
        botId: String,
        userText: String,
        pendingAttachments: List<PendingAttachment>,
        fromVoice: Boolean = false
    ) {
        if (userText.isBlank() && pendingAttachments.isEmpty()) return
        activeTaskJob?.cancel()

        activeTaskJob = scope.launch {
            val bot = database.botDao().getById(botId) ?: return@launch
            _uiState.value = _uiState.value.copy(
                isRunning = true,
                activeBotId = bot.id,
                statusText = "يجهز السياق والمفاتيح...",
                stepIndex = 0
            )

            val attachments = pendingAttachments.map {
                AttachmentItem(
                    id = it.id,
                    localPath = it.localPath,
                    displayName = it.displayName,
                    mimeType = it.mimeType,
                    sizeBytes = it.sizeBytes,
                    isImage = it.isImage
                )
            }

            val userMsg = ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                botId = bot.id,
                role = "user",
                text = userText.trim(),
                attachmentsJson = json.encodeToString(attachments),
                timestampMs = System.currentTimeMillis()
            )
            database.chatMessageDao().upsert(userMsg)

            try {
                val history = database.chatMessageDao().getForBotOnce(bot.id)
                val uploadKey = geminiClient.let {
                    database.apiKeyDao().getAllOnce()
                        .firstOrNull { k -> k.status != "INVALID" }?.apiKey
                }

                val contentsList = geminiClient.convertHistoryToContents(history, uploadKey).toMutableList()

                // حقن رؤية الشاشة الحالية فوراً إذا كانت الرؤية اللحظية نشطة والخدمة متصلة
                val a11y = BotAccessibilityService.instance.value
                if (bot.liveVisionEnabled && a11y != null && contentsList.isNotEmpty()) {
                    _uiState.value = _uiState.value.copy(statusText = "يلتقط الشاشة لحظياً...")
                    val screenBmp = a11y.captureScreenBitmap()
                    val screenTree = a11y.dumpScreenHierarchyText()
                    val lastUserObj = contentsList.last().jsonObject
                    val oldParts = lastUserObj["parts"]?.jsonArray?.toMutableList() ?: mutableListOf()

                    if (screenBmp != null) {
                        val baos = ByteArrayOutputStream()
                        screenBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, baos)
                        screenBmp.recycle()
                        oldParts.add(buildJsonObject {
                            put("inlineData", buildJsonObject {
                                put("mimeType", "image/jpeg")
                                put("data", Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                            })
                        })
                    }
                    oldParts.add(buildJsonObject {
                        put("text", "\n[لقطة الشاشة الحالية لحظياً]:\n$screenTree")
                    })
                    contentsList[contentsList.lastIndex] = buildJsonObject {
                        put("role", "user")
                        put("parts", JsonArray(oldParts))
                    }
                }

                runAgentLoopForExistingPrompt(
                    bot = bot,
                    initialContents = JsonArray(contentsList),
                    speakResult = fromVoice || bot.voiceRepliesEnabled
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                saveErrorAssistantMessage(bot.id, e.message ?: "حدث خطأ غير متوقع")
                _uiState.value = _uiState.value.copy(isRunning = false, statusText = "")
                voiceManager.markIdleIfNotInCall()
            }
        }
    }

    private suspend fun runAgentLoopForExistingPrompt(
        bot: BotEntity,
        initialContents: JsonArray,
        speakResult: Boolean
    ) {
        val conversation = initialContents.toMutableList()
        val toolLogs = mutableListOf<ToolExecutionLog>()
        val generatedAttachments = mutableListOf<AttachmentItem>()
        val collectedSources = mutableListOf<GroundingSource>()
        val thoughtsAccum = StringBuilder()

        val declarations = buildToolDeclarations(bot)
        val systemPrompt = buildEffectiveSystemInstruction(bot)

        val maxSteps = 24
        var finalReplyText = ""
        var lastRawParts = "[]"

        for (step in 1..maxSteps) {
            _uiState.value = _uiState.value.copy(
                isRunning = true,
                activeBotId = bot.id,
                stepIndex = step,
                statusText = if (step == 1) "يفكر ويحلل الطلب..." else "الخطوة $step • يخطط للإجراء التالي..."
            )

            val turnResult = geminiClient.generateTurn(
                bot = bot,
                contents = JsonArray(conversation),
                functionDeclarations = declarations,
                enableNativeSearch = bot.webSearchEnabled,
                systemInstructionText = systemPrompt
            )

            val turn = turnResult.getOrElse { err ->
                saveErrorAssistantMessage(bot.id, err.message ?: "تعذر الاتصال بـ Gemini")
                _uiState.value = _uiState.value.copy(isRunning = false, statusText = "")
                if (speakResult) {
                    voiceManager.speak("حدث خطأ: ${err.message}") {
                        voiceManager.resumeHandsFreeListeningIfActive()
                    }
                } else {
                    voiceManager.markIdleIfNotInCall()
                }
                return
            }

            if (!turn.thoughtsText.isNullOrBlank()) {
                if (thoughtsAccum.isNotEmpty()) thoughtsAccum.append("\n---\n")
                thoughtsAccum.append(turn.thoughtsText)
            }
            collectedSources.addAll(turn.groundingSources)
            lastRawParts = turn.rawModelPartsJson

            if (turn.functionCalls.isEmpty()) {
                finalReplyText = turn.text.ifBlank {
                    if (generatedAttachments.isNotEmpty()) "تم تجهيز وإرسال الملف المطلوب." else "تم التنفيذ."
                }
                break
            }

            // الحفاظ على الجزء الخام للنموذج بالكامل (متضمناً thoughtSignature!)
            val rawModelParts = json.parseToJsonElement(turn.rawModelPartsJson).jsonArray
            conversation.add(buildJsonObject {
                put("role", "model")
                put("parts", rawModelParts)
            })

            val functionResponseParts = mutableListOf<JsonElement>()
            var attachLatestScreenAfterActions = false

            for (call in turn.functionCalls) {
                _uiState.value = _uiState.value.copy(
                    statusText = "ينفذ: ${describeToolArabic(call.name)}"
                )
                val execResult = executeSingleTool(
                    call = call,
                    bot = bot,
                    generatedAttachments = generatedAttachments,
                    collectedSources = collectedSources
                )
                toolLogs.add(execResult.log)
                if (execResult.requiresScreenRefresh) {
                    attachLatestScreenAfterActions = true
                }

                functionResponseParts.add(buildJsonObject {
                    put("functionResponse", buildJsonObject {
                        put("name", call.name)
                        if (!call.id.isNullOrBlank()) {
                            put("id", call.id)
                        }
                        put("response", execResult.responseJson)
                    })
                })
            }

            // بعد نقرة أو سحب أو فتح تطبيق، التقط شاشة جديدة تلقائياً حتى يرى المساعد النتيجة فوراً!
            if (attachLatestScreenAfterActions) {
                delay(450L)
                val a11y = BotAccessibilityService.instance.value
                if (a11y != null) {
                    val bmp = a11y.captureScreenBitmap()
                    if (bmp != null) {
                        val baos = ByteArrayOutputStream()
                        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, baos)
                        bmp.recycle()
                        functionResponseParts.add(buildJsonObject {
                            put("inlineData", buildJsonObject {
                                put("mimeType", "image/jpeg")
                                put("data", Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                            })
                        })
                    }
                    functionResponseParts.add(buildJsonObject {
                        put("text", "حالة الشاشة بعد التنفيذ:\n${a11y.dumpScreenHierarchyText()}")
                    })
                }
            }

            conversation.add(buildJsonObject {
                put("role", "user")
                put("parts", JsonArray(functionResponseParts))
            })
        }

        if (finalReplyText.isBlank()) {
            finalReplyText = "اكتملت خطوات التنفيذ (${toolLogs.size} إجراء)."
        }

        val modelMsg = ChatMessageEntity(
            id = UUID.randomUUID().toString(),
            botId = bot.id,
            role = "model",
            text = finalReplyText,
            thoughtsText = thoughtsAccum.toString().trim().takeIf { it.isNotEmpty() },
            attachmentsJson = json.encodeToString(generatedAttachments),
            groundingSourcesJson = json.encodeToString(collectedSources.distinctBy { it.uri }),
            toolLogsJson = json.encodeToString(toolLogs),
            rawModelPartsJson = lastRawParts,
            timestampMs = System.currentTimeMillis()
        )
        database.chatMessageDao().upsert(modelMsg)
        database.botDao().upsert(bot.copy(updatedAt = System.currentTimeMillis()))

        _uiState.value = _uiState.value.copy(isRunning = false, statusText = "", stepIndex = 0)

        if (speakResult) {
            voiceManager.speak(finalReplyText) {
                voiceManager.resumeHandsFreeListeningIfActive()
            }
        } else {
            voiceManager.markIdleIfNotInCall()
        }
    }

    private data class ToolExecOutcome(
        val responseJson: JsonObject,
        val log: ToolExecutionLog,
        val requiresScreenRefresh: Boolean = false
    )

    private suspend fun executeSingleTool(
        call: FunctionCallPart,
        bot: BotEntity,
        generatedAttachments: MutableList<AttachmentItem>,
        collectedSources: MutableList<GroundingSource>
    ): ToolExecOutcome {
        val args = call.args
        val a11y = BotAccessibilityService.instance.value

        fun needAccessibilityOutcome(): ToolExecOutcome {
            return ToolExecOutcome(
                responseJson = buildJsonObject {
                    put("ok", false)
                    put("error", "خدمة إمكانية الوصول (Accessibility) غير مفعلة حالياً على الهاتف. اطلب من المستخدم تفعيلها من زر الصلاحيات.")
                },
                log = ToolExecutionLog(call.name, "يتطلب تفعيل خدمة التحكم بالشاشة", success = false)
            )
        }

        return when (call.name) {
            "get_screen_state" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val tree = a11y.dumpScreenHierarchyText()
                ToolExecOutcome(
                    responseJson = buildJsonObject {
                        put("ok", true)
                        put("screenTree", tree)
                    },
                    log = ToolExecutionLog(call.name, "فحص الشاشة والعناصر الحالية"),
                    requiresScreenRefresh = true
                )
            }

            "tap_element" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val query = args["query"]?.jsonPrimitive?.content.orEmpty()
                val matchIdx = args["match_index"]?.jsonPrimitive?.intOrNull ?: 0
                val (ok, msg) = a11y.tapElementByQuery(query, matchIdx)
                ToolExecOutcome(
                    responseJson = buildJsonObject {
                        put("ok", ok)
                        put("message", msg)
                    },
                    log = ToolExecutionLog(call.name, msg, ok),
                    requiresScreenRefresh = ok
                )
            }

            "tap_coordinates" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val norm = args["normalized_1000"]?.jsonPrimitive?.booleanOrNull ?: false
                val ok = a11y.tapAt(x, y, norm)
                val msg = "نقر عند ($x, $y) [norm=$norm]"
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok); put("message", msg) },
                    log = ToolExecutionLog(call.name, msg, ok),
                    requiresScreenRefresh = ok
                )
            }

            "double_tap" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val norm = args["normalized_1000"]?.jsonPrimitive?.booleanOrNull ?: false
                val ok = a11y.doubleTapAt(x, y, norm)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok) },
                    log = ToolExecutionLog(call.name, "نقر مزدوج عند ($x, $y)", ok),
                    requiresScreenRefresh = ok
                )
            }

            "long_press" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                val dur = args["duration_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 750L
                val norm = args["normalized_1000"]?.jsonPrimitive?.booleanOrNull ?: false
                val ok = a11y.longPressAt(x, y, dur, norm)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok) },
                    log = ToolExecutionLog(call.name, "ضغطة مطولة عند ($x, $y)", ok),
                    requiresScreenRefresh = ok
                )
            }

            "swipe" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val sx = args["start_x"]?.jsonPrimitive?.floatOrNull ?: 500f
                val sy = args["start_y"]?.jsonPrimitive?.floatOrNull ?: 700f
                val ex = args["end_x"]?.jsonPrimitive?.floatOrNull ?: 500f
                val ey = args["end_y"]?.jsonPrimitive?.floatOrNull ?: 300f
                val dur = args["duration_ms"]?.jsonPrimitive?.intOrNull?.toLong() ?: 380L
                val norm = args["normalized_1000"]?.jsonPrimitive?.booleanOrNull ?: true
                val ok = a11y.swipePoints(sx, sy, ex, ey, dur, norm)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok) },
                    log = ToolExecutionLog(call.name, "سحب الشاشة", ok),
                    requiresScreenRefresh = ok
                )
            }

            "scroll_screen" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val dir = args["direction"]?.jsonPrimitive?.content ?: "DOWN"
                val ok = a11y.scrollDirection(dir)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok); put("direction", dir) },
                    log = ToolExecutionLog(call.name, "تمرير للاتجاه $dir", ok),
                    requiresScreenRefresh = ok
                )
            }

            "type_text" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val enter = args["press_enter"]?.jsonPrimitive?.booleanOrNull ?: false
                val clear = args["clear_first"]?.jsonPrimitive?.booleanOrNull ?: false
                val (ok, msg) = a11y.typeTextSmart(text, enter, clear)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok); put("message", msg) },
                    log = ToolExecutionLog(call.name, msg, ok),
                    requiresScreenRefresh = ok
                )
            }

            "global_action" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val action = args["action"]?.jsonPrimitive?.content ?: "BACK"
                val ok = a11y.executeGlobalActionName(action)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok); put("action", action) },
                    log = ToolExecutionLog(call.name, "إجراء نظام: $action", ok),
                    requiresScreenRefresh = ok
                )
            }

            "open_app" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val target = args["app_name_or_package"]?.jsonPrimitive?.content.orEmpty()
                val (ok, msg) = a11y.openApp(target)
                delay(750L)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", ok); put("message", msg) },
                    log = ToolExecutionLog(call.name, msg, ok),
                    requiresScreenRefresh = ok
                )
            }

            "list_installed_apps" -> {
                if (a11y == null) return needAccessibilityOutcome()
                val filter = args["filter"]?.jsonPrimitive?.content.orEmpty()
                val appsText = a11y.listLaunchableApps(filter)
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", true); put("apps", appsText) },
                    log = ToolExecutionLog(call.name, "جلب قائمة التطبيقات المثبتة", true)
                )
            }

            "wait_ms" -> {
                val ms = (args["milliseconds"]?.jsonPrimitive?.intOrNull ?: 1000).coerceIn(200, 8000)
                delay(ms.toLong())
                ToolExecOutcome(
                    responseJson = buildJsonObject { put("ok", true); put("waitedMs", ms) },
                    log = ToolExecutionLog(call.name, "انتظار ${ms}ms", true),
                    requiresScreenRefresh = true
                )
            }

            "web_search_fallback" -> {
                val query = args["query"]?.jsonPrimitive?.content.orEmpty()
                val res = geminiClient.groundedWebSearch(query, bot.modelId)
                res.fold(
                    onSuccess = { (ans, srcs) ->
                        collectedSources.addAll(srcs)
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", true); put("answer", ans) },
                            log = ToolExecutionLog(call.name, "بحث إنترنت: $query", true)
                        )
                    },
                    onFailure = { e ->
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", false); put("error", e.message ?: "فشل البحث") },
                            log = ToolExecutionLog(call.name, "فشل البحث: ${e.message}", false)
                        )
                    }
                )
            }

            "fetch_webpage" -> {
                val url = args["url"]?.jsonPrimitive?.content.orEmpty()
                val res = geminiClient.fetchWebpageText(url)
                res.fold(
                    onSuccess = { txt ->
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", true); put("content", txt) },
                            log = ToolExecutionLog(call.name, "قراءة رابط: $url", true)
                        )
                    },
                    onFailure = { e ->
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", false); put("error", e.message ?: "خطأ") },
                            log = ToolExecutionLog(call.name, "فشل قراءة الرابط", false)
                        )
                    }
                )
            }

            "generate_and_send_image" -> {
                val prompt = args["prompt"]?.jsonPrimitive?.content.orEmpty()
                val id = UUID.randomUUID().toString()
                val fileName = "ai_image_${System.currentTimeMillis()}.png"
                val targetFile = File(FileUtils.attachmentsDir(context), "${id}_$fileName")
                val res = geminiClient.generateImageToFile(prompt, targetFile)
                res.fold(
                    onSuccess = { f ->
                        generatedAttachments.add(
                            AttachmentItem(
                                id = id,
                                localPath = f.absolutePath,
                                displayName = fileName,
                                mimeType = "image/png",
                                sizeBytes = f.length(),
                                isImage = true
                            )
                        )
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", true); put("filename", fileName) },
                            log = ToolExecutionLog(call.name, "تم توليد وإرسال صورة للمستخدم", true)
                        )
                    },
                    onFailure = { e ->
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", false); put("error", e.message ?: "تعذر التوليد") },
                            log = ToolExecutionLog(call.name, "فشل توليد الصورة: ${e.message}", false)
                        )
                    }
                )
            }

            "download_and_send_file" -> {
                val url = args["url"]?.jsonPrimitive?.content.orEmpty()
                val requestedName = args["filename"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: "download_${System.currentTimeMillis()}.bin"
                val safeName = requestedName.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
                val id = UUID.randomUUID().toString()
                val targetFile = File(FileUtils.attachmentsDir(context), "${id}_$safeName")

                val res = geminiClient.downloadUrlToFile(url, targetFile)
                res.fold(
                    onSuccess = { (f, mime) ->
                        val resolvedMime = if (mime == "application/octet-stream") FileUtils.guessMimeType(safeName) else mime
                        generatedAttachments.add(
                            AttachmentItem(
                                id = id,
                                localPath = f.absolutePath,
                                displayName = safeName,
                                mimeType = resolvedMime,
                                sizeBytes = f.length(),
                                isImage = resolvedMime.startsWith("image/")
                            )
                        )
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", true); put("filename", safeName) },
                            log = ToolExecutionLog(call.name, "تم تنزيل وإرسال $safeName", true)
                        )
                    },
                    onFailure = { e ->
                        ToolExecOutcome(
                            responseJson = buildJsonObject { put("ok", false); put("error", e.message ?: "فشل التنزيل") },
                            log = ToolExecutionLog(call.name, "فشل التنزيل: ${e.message}", false)
                        )
                    }
                )
            }

            "create_and_send_document" -> {
                val rawName = args["filename"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "document.txt"
                val asPdf = args["as_pdf"]?.jsonPrimitive?.booleanOrNull ?: rawName.endsWith(".pdf", true)
                val finalName = if (asPdf && !rawName.endsWith(".pdf", true)) "$rawName.pdf" else rawName
                val safeName = finalName.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
                val title = args["title"]?.jsonPrimitive?.content.orEmpty()
                val content = args["content"]?.jsonPrimitive?.content.orEmpty()

                val id = UUID.randomUUID().toString()
                val targetFile = File(FileUtils.attachmentsDir(context), "${id}_$safeName")
                try {
                    if (asPdf) {
                        FileUtils.createPdfFromText(context, title, content, targetFile)
                    } else {
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeText(content)
                    }
                    val mime = if (asPdf) "application/pdf" else FileUtils.guessMimeType(safeName)
                    generatedAttachments.add(
                        AttachmentItem(
                            id = id,
                            localPath = targetFile.absolutePath,
                            displayName = safeName,
                            mimeType = mime,
                            sizeBytes = targetFile.length(),
                            isImage = false
                        )
                    )
                    ToolExecOutcome(
                        responseJson = buildJsonObject { put("ok", true); put("filename", safeName) },
                        log = ToolExecutionLog(call.name, "تم إنشاء وإرسال ملف $safeName", true)
                    )
                } catch (e: Exception) {
                    ToolExecOutcome(
                        responseJson = buildJsonObject { put("ok", false); put("error", e.message ?: "خطأ إنشاء") },
                        log = ToolExecutionLog(call.name, "فشل إنشاء الملف", false)
                    )
                }
            }

            else -> ToolExecOutcome(
                responseJson = buildJsonObject { put("ok", false); put("error", "أداة غير معروفة: ${call.name}") },
                log = ToolExecutionLog(call.name, "أداة غير معروفة", false)
            )
        }
    }

    private fun buildEffectiveSystemInstruction(bot: BotEntity): String {
        val a11y = BotAccessibilityService.instance.value
        val screenDim = a11y?.getScreenDimensions() ?: (1080 to 2400)
        return buildString {
            append(bot.systemPrompt.trim())
            append("\n\n--- قدراتك التنفيذية الحقيقية الآن ---\n")
            append("• حالة خدمة التحكم بالهاتف (Accessibility): ${if (a11y != null) "مفعّلة ونشطة" else "غير مفعّلة حالياً"}.\n")
            append("• أبعاد الشاشة الحقيقية: ${screenDim.first}x${screenDim.second} بكسل.\n")
            append("• إذا أردت النقر على زر أو عنصر، فضّل استخدام tap_element بالنص أو الوصف، وإذا لم يكن له نص فاستخدم tap_coordinates.\n")
            append("• يمكنك إنشاء وإرسال صور حقيقية عبر generate_and_send_image أو ملفات PDF/نصوص/برمجيات عبر create_and_send_document أو تنزيل ملفات عبر download_and_send_file.\n")
            append("• إذا احتجت محتوى أي رابط إنترنت استخدم fetch_webpage أو البحث المدمج.\n")
        }
    }

    private fun buildToolDeclarations(bot: BotEntity): JsonArray = buildJsonArray {
        if (bot.phoneControlEnabled) {
            add(fn("get_screen_state", "التقاط صورة للشاشة الحالية وقراءة شجرة العناصر وإحداثياتها.") {
                prop("include_screenshot", "boolean", "إرفاق صورة الشاشة")
            })
            add(fn("tap_element", "النقر على زر أو عنصر في الشاشة عبر نصه أو وصفه أو معرّفه.") {
                prop("query", "string", "النص الظاهر أو الوصف أو جزء من المعرف", required = true)
                prop("match_index", "integer", "رقم التطابق بدءاً من 0")
            })
            add(fn("tap_coordinates", "النقر على إحداثيات دقيقة على الشاشة.") {
                prop("x", "number", "الإحداثي الأفقي X", required = true)
                prop("y", "number", "الإحداثي العمودي Y", required = true)
                prop("normalized_1000", "boolean", "true إذا كانت الإحداثيات مقياسية من 0 إلى 1000")
            })
            add(fn("double_tap", "نقر مزدوج على إحداثيات محددة.") {
                prop("x", "number", "X", required = true)
                prop("y", "number", "Y", required = true)
                prop("normalized_1000", "boolean", "مقياس 0-1000")
            })
            add(fn("long_press", "ضغطة مطولة على نقطة في الشاشة.") {
                prop("x", "number", "X", required = true)
                prop("y", "number", "Y", required = true)
                prop("duration_ms", "integer", "المدة بالملي ثانية")
                prop("normalized_1000", "boolean", "مقياس 0-1000")
            })
            add(fn("swipe", "سحب من نقطة إلى أخرى (مقياس 0 إلى 1000 افتراضياً).") {
                prop("start_x", "number", "بداية X", required = true)
                prop("start_y", "number", "بداية Y", required = true)
                prop("end_x", "number", "نهاية X", required = true)
                prop("end_y", "number", "نهاية Y", required = true)
                prop("duration_ms", "integer", "المدة")
                prop("normalized_1000", "boolean", "مقياس 0-1000")
            })
            add(fn("scroll_screen", "تمرير الشاشة للأعلى أو الأسفل أو اليمين أو اليسار.") {
                prop("direction", "string", "DOWN أو UP أو LEFT أو RIGHT", required = true)
            })
            add(fn("type_text", "كتابة نص داخل حقل الإدخال النشط على الشاشة.") {
                prop("text", "string", "النص المراد كتابته", required = true)
                prop("press_enter", "boolean", "الضغط على زر الإرسال/الإدخال بعد الكتابة")
                prop("clear_first", "boolean", "مسح النص السابق قبل الكتابة")
            })
            add(fn("global_action", "تنفيذ أزرار النظام مثل الرجوع أو الرئيسية أو الإشعارات.") {
                prop("action", "string", "BACK أو HOME أو RECENTS أو NOTIFICATIONS أو QUICK_SETTINGS", required = true)
            })
            add(fn("open_app", "فتح أي تطبيق على الهاتف بالاسم أو الحزمة.") {
                prop("app_name_or_package", "string", "اسم التطبيق بالعربية أو الإنجليزية أو package name", required = true)
            })
            add(fn("list_installed_apps", "جلب قائمة التطبيقات المثبتة على الهاتف.") {
                prop("filter", "string", "كلمة تصفية اختيارية")
            })
            add(fn("wait_ms", "الانتظار المؤقت لإتمام تحميل صفحة أو حركة.") {
                prop("milliseconds", "integer", "المدة بالملي ثانية", required = true)
            })
        }

        if (bot.webSearchEnabled) {
            add(fn("web_search_fallback", "إجراء بحث مباشر على الويب والحصول على مصادر موثوقة.") {
                prop("query", "string", "عبارة البحث", required = true)
            })
            add(fn("fetch_webpage", "قراءة محتوى صفحة ويب من رابط URL مباشر.") {
                prop("url", "string", "رابط الصفحة الكامل", required = true)
            })
        }

        add(fn("generate_and_send_image", "توليد صورة حقيقية بالذكاء الاصطناعي وإرسالها للمستخدم في المحادثة.") {
            prop("prompt", "string", "وصف دقيق بالصيغة المطلوبة للصورة", required = true)
        })
        add(fn("create_and_send_document", "إنشاء ملف نصي أو PDF أو برمجي وإرساله للمستخدم في المحادثة.") {
            prop("filename", "string", "اسم الملف مع الامتداد مثل report.pdf أو notes.txt", required = true)
            prop("title", "string", "عنوان المستند")
            prop("content", "string", "محتوى الملف الكامل", required = true)
            prop("as_pdf", "boolean", "true لإنشاء PDF")
        })
        add(fn("download_and_send_file", "تنزيل صورة أو ملف من رابط إنترنت وإرساله للمستخدم.") {
            prop("url", "string", "رابط التنزيل المباشر", required = true)
            prop("filename", "string", "اسم الملف المحفوظ", required = true)
        })
    }

    private class SchemaBuilder {
        val props = mutableMapOf<String, JsonObject>()
        val requiredList = mutableListOf<String>()
        fun prop(name: String, type: String, description: String, required: Boolean = false) {
            props[name] = buildJsonObject {
                put("type", type)
                put("description", description)
            }
            if (required) requiredList.add(name)
        }
    }

    private fun fn(name: String, description: String, block: SchemaBuilder.() -> Unit): JsonObject {
        val sb = SchemaBuilder().apply(block)
        return buildJsonObject {
            put("name", name)
            put("description", description)
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    sb.props.forEach { (k, v) -> put(k, v) }
                })
                if (sb.requiredList.isNotEmpty()) {
                    put("required", JsonArray(sb.requiredList.map { JsonPrimitive(it) }))
                }
            })
        }
    }

    private suspend fun saveErrorAssistantMessage(botId: String, errorText: String) {
        database.chatMessageDao().upsert(
            ChatMessageEntity(
                id = UUID.randomUUID().toString(),
                botId = botId,
                role = "model",
                text = "تعذر إتمام الطلب: $errorText",
                timestampMs = System.currentTimeMillis()
            )
        )
    }

    private fun describeToolArabic(name: String): String {
        return when (name) {
            "get_screen_state" -> "فحص الشاشة"
            "tap_element" -> "النقر على عنصر"
            "tap_coordinates" -> "النقر على إحداثيات"
            "double_tap" -> "نقر مزدوج"
            "long_press" -> "ضغطة مطولة"
            "swipe" -> "سحب الشاشة"
            "scroll_screen" -> "تمرير الشاشة"
            "type_text" -> "كتابة نص"
            "global_action" -> "زر النظام"
            "open_app" -> "فتح تطبيق"
            "list_installed_apps" -> "فحص التطبيقات"
            "wait_ms" -> "انتظار"
            "web_search_fallback" -> "البحث في الإنترنت"
            "fetch_webpage" -> "قراءة صفحة ويب"
            "generate_and_send_image" -> "توليد صورة وإرسالها"
            "create_and_send_document" -> "إنشاء ملف وإرساله"
            "download_and_send_file" -> "تنزيل ملف وإرساله"
            else -> name
        }
    }
}
