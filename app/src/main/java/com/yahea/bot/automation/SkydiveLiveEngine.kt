package com.yahea.bot.automation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ChatMessageEntity
import com.yahea.bot.network.GeminiApiClient
import com.yahea.bot.network.SmartKeyManager
import com.yahea.bot.overlay.FloatingHudService
import com.yahea.bot.voice.VoiceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class SkydiveState(
    val isActive: Boolean = false,
    val isConnected: Boolean = false,
    val isLiveWebSocket: Boolean = false,
    val isPaused: Boolean = false,
    val micMuted: Boolean = false,
    val speakerMuted: Boolean = false,
    val modelId: String = "",
    val modeBadge: String = "IDLE",
    val statusText: String = "جاهز",
    val lastTranscript: String = "",
    val actionsCount: Int = 0,
    val reflexClicksCount: Int = 0,
    val lastLatencyMs: Long = 0L,
    val activeWatchersCount: Int = 0
)

class SkydiveLiveEngine(
    private val context: Context,
    private val okHttp: OkHttpClient,
    private val json: Json,
    private val database: BotDatabase,
    private val keyManager: SmartKeyManager,
    private val geminiClient: GeminiApiClient,
    private val voiceManager: VoiceManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wsClient: OkHttpClient by lazy {
        okHttp.newBuilder()
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow(SkydiveState())
    val state: StateFlow<SkydiveState> = _state.asStateFlow()

    private val overlayController = SkydiveOverlayController(
        context = context,
        onToggleMic = { toggleMicMute() },
        onToggleSpeaker = { toggleSpeakerMute() },
        onTogglePause = { togglePause() },
        onSteerSubmit = { text -> steerTask(text) },
        onStop = { stopSession("تم إيقاف Skydive") }
    )

    private var sessionJob: Job? = null
    private var micJob: Job? = null
    private var screenStreamJob: Job? = null
    private var turboTurnJob: Job? = null

    @Volatile
    private var activeWebSocket: WebSocket? = null
    @Volatile
    private var activeModelId: String = ""
    @Volatile
    private var activeBotId: String = "default-monolith-agent"
    @Volatile
    private var currentKeyId: Long = -1L
    @Volatile
    private var sessionResumptionHandle: String? = null
    @Volatile
    private var usesRealtimeTextOnly: Boolean = false
    @Volatile
    private var isModelSpeaking: Boolean = false

    private val sessionRunning = AtomicBoolean(false)
    private val actionsCounter = AtomicInteger(0)
    private val reflexCounter = AtomicInteger(0)
    private val lastFrameHash = AtomicInteger(0)
    private val lastFrameSentMs = AtomicLong(0L)
    private val lastUiSnapshotHash = AtomicInteger(0)

    private val inFlightToolJobs = ConcurrentHashMap<String, Job>()
    private val sessionActionLogs = mutableListOf<String>()
    private val assistantTranscriptBuf = StringBuilder()
    private val userTranscriptBuf = StringBuilder()
    private val pendingSteerQueue = ArrayDeque<String>()
    private val steerLock = Any()

    // الصوت الثنائي الكامل (16kHz إدخال / 24kHz إخراج)
    private val audioTrackLock = Any()
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    companion object {
        private const val MIC_SAMPLE_RATE = 16000
        private const val MIC_CHUNK_BYTES = 1280 // 40ms PCM 16-bit mono
        private const val PLAY_SAMPLE_RATE = 24000
        private const val MIN_VIDEO_FRAME_INTERVAL_MS = 420L // أعلى من حد Android 13 (333ms) بهامش أمان
        private const val HEARTBEAT_VIDEO_MS = 2800L
        private const val DEFAULT_HOST = "generativelanguage.googleapis.com"

        private val LIVE_MODEL_PRIORITY = listOf(
            "gemini-4-live",
            "gemini-live-1",
            "gemini-3.8-live",
            "gemini-3.1-flash-live-preview",
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-live-2.5-flash-native-audio"
        )
    }

    fun startSession(
        botId: String,
        initialPrompt: String = "",
        onFeedback: ((String) -> Unit)? = null
    ) {
        if (sessionRunning.get()) {
            if (initialPrompt.isNotBlank()) steerTask(initialPrompt)
            else stopSession("تم إيقاف Skydive")
            return
        }

        val acc = BotAccessibilityService.instance
        if (acc == null || !BotAccessibilityService.isRunning.value) {
            onFeedback?.invoke("فعّل خدمة إمكانية الوصول (Monolith BOT) أولاً لتشغيل Skydive السريع.")
            return
        }

        activeBotId = botId
        sessionRunning.set(true)
        actionsCounter.set(0)
        reflexCounter.set(0)
        lastFrameHash.set(0)
        lastFrameSentMs.set(0L)
        lastUiSnapshotHash.set(0)
        sessionResumptionHandle = null
        synchronized(sessionActionLogs) { sessionActionLogs.clear() }
        assistantTranscriptBuf.clear()
        userTranscriptBuf.clear()
        synchronized(steerLock) { pendingSteerQueue.clear() }

        // الإبقاء على خدمة الخلفية نشطة دون أي تعديل على AndroidManifest
        if (Settings.canDrawOverlays(context)) {
            if (!FloatingHudService.isRunning.value) {
                runCatching { FloatingHudService.start(context, botId) }
            }
            overlayController.show()
        } else {
            onFeedback?.invoke("يعمل Skydive الآن! اسمح بالظهور فوق التطبيقات لإظهار اللوحة والمؤشر العائم.")
        }

        updateState(
            SkydiveState(
                isActive = true,
                isConnected = false,
                modeBadge = "SYNC",
                statusText = "جاري فتح بث Skydive الفوري...",
                micMuted = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            )
        )

        registerWatcherCallback()

        sessionJob?.cancel()
        sessionJob = scope.launch {
            try {
                val bot = database.botDao().getById(botId) ?: database.botDao().getById("default-monolith-agent")
                val wsSucceeded = runLiveWebSocketWithFailover(bot, initialPrompt)

                if (!wsSucceeded && sessionRunning.get()) {
                    // بديل تلقائي فوري: حلقة Turbo Event-Driven بأقل تفكير وصفر انتظار أعمى
                    runTurboEventDrivenFallback(bot, initialPrompt)
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                if (sessionRunning.get()) {
                    pushStatus("خطأ Skydive: ${e.message?.take(60) ?: "تعذر الاتصال"}")
                    delay(1600L)
                    stopSession("انتهت الجلسة")
                }
            }
        }
    }

    fun toggleMicMute() {
        val next = !_state.value.micMuted
        if (!next && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pushStatus("امنح صلاحية الميكروفون من إعدادات التطبيق.")
            return
        }
        updateState(_state.value.copy(micMuted = next))
        if (!_state.value.isLiveWebSocket) {
            if (!next) {
                voiceManager.startListening(
                    onFinalResult = { spoken -> steerTask(spoken) },
                    onError = { err -> pushStatus(err) }
                )
            } else {
                voiceManager.stopListening()
            }
        } else {
            pushStatus(if (next) "تم كتم المايك (التوجيه الكتابي متاح)" else "المايك نشط — تحدّث لتغيير الخطة فوراً")
        }
    }

    fun toggleSpeakerMute() {
        val next = !_state.value.speakerMuted
        updateState(_state.value.copy(speakerMuted = next))
        if (next) {
            flushAudioPlayback()
            voiceManager.stopSpeaking()
        }
    }

    fun togglePause() {
        val next = !_state.value.isPaused
        updateState(
            _state.value.copy(
                isPaused = next,
                statusText = if (next) "موقوف مؤقتاً — التحكم بيدك الآن" else "عاد البث الحي ⚡"
            )
        )
        if (next) {
            flushAudioPlayback()
            BotAccessibilityService.clearAutoClickWatchers()
            updateWatcherCount()
            inFlightToolJobs.values.forEach { it.cancel() }
            inFlightToolJobs.clear()
        } else {
            pushLatestFrameNow()
        }
    }

    fun steerTask(newInstruction: String) {
        val clean = newInstruction.trim()
        if (clean.isEmpty() || !sessionRunning.get()) return

        flushAudioPlayback()
        voiceManager.stopSpeaking()
        updateState(
            _state.value.copy(
                isPaused = false,
                statusText = "تحديث الخطة فوراً ⚡",
                lastTranscript = "أنت: $clean"
            )
        )

        if (_state.value.isLiveWebSocket && activeWebSocket != null) {
            sendUserTextToLiveWs(clean)
        } else {
            synchronized(steerLock) { pendingSteerQueue.addLast(clean) }
            turboTurnJob?.cancel()
        }
    }

    fun stopSession(reason: String = "تم إيقاف Skydive") {
        if (!sessionRunning.getAndSet(false)) return
        sessionJob?.cancel(); sessionJob = null
        micJob?.cancel(); micJob = null
        screenStreamJob?.cancel(); screenStreamJob = null
        turboTurnJob?.cancel(); turboTurnJob = null
        inFlightToolJobs.values.forEach { it.cancel() }
        inFlightToolJobs.clear()

        runCatching { activeWebSocket?.close(1000, "closed_by_user") }
        activeWebSocket = null

        BotAccessibilityService.setWatcherTriggeredListener(null)
        BotAccessibilityService.clearAutoClickWatchers()

        stopAndReleaseAudio()
        voiceManager.stopListening()
        voiceManager.stopSpeaking()
        overlayController.hide()

        val doneActions = actionsCounter.get()
        val doneReflex = reflexCounter.get()
        val botIdToSave = activeBotId
        val logsCopy = synchronized(sessionActionLogs) { sessionActionLogs.toList() }

        updateState(
            SkydiveState(
                isActive = false,
                statusText = reason,
                actionsCount = doneActions,
                reflexClicksCount = doneReflex
            )
        )

        if (doneActions > 0 || logsCopy.isNotEmpty()) {
            scope.launch {
                runCatching {
                    val summary = buildString {
                        append("⚡ **ملخص جلسة Skydive الفورية**\n")
                        append("• إجمالي الإجراءات: $doneActions (منها $doneReflex نقرة رد فعل محلية `<15ms`)\n")
                        append("• النموذج: ${activeModelId.ifBlank { "Skydive Live" }}\n")
                        if (logsCopy.isNotEmpty()) {
                            append("\nأحدث الخطوات:\n")
                            logsCopy.takeLast(15).forEach { append("• $it\n") }
                        }
                    }.trim()
                    database.chatMessageDao().upsert(
                        ChatMessageEntity(
                            id = UUID.randomUUID().toString(),
                            botId = botIdToSave,
                            role = "model",
                            text = summary,
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                }
            }
        }
    }

    private fun registerWatcherCallback() {
        BotAccessibilityService.setWatcherTriggeredListener { watcher, matchedLabel, x, y, latencyMs ->
            if (!sessionRunning.get() || _state.value.isPaused) return@setWatcherTriggeredListener
            val totalReflex = reflexCounter.incrementAndGet()
            val totalActs = actionsCounter.incrementAndGet()
            val badge = "⚡ $matchedLabel • ${latencyMs}ms"
            overlayController.showTap(x, y, badge, isReflexWatcher = true)
            recordLog("رد فعل فوري: $matchedLabel (${latencyMs}ms)")
            updateState(
                _state.value.copy(
                    actionsCount = totalActs,
                    reflexClicksCount = totalReflex,
                    lastLatencyMs = latencyMs,
                    activeWatchersCount = BotAccessibilityService.listAutoClickWatchers().size,
                    statusText = "ضغط فوري: $matchedLabel (${latencyMs}ms)"
                )
            )
            // إبلاغ الجلسة الحية بصمت دون مقاطعة صوت المستخدم
            if (_state.value.isLiveWebSocket && activeWebSocket != null) {
                val msg = "[مراقب محلي ضغط فوراً في ${latencyMs}ms] العنصر: \"$matchedLabel\" (watcher=${watcher.label})."
                sendSilentContextToLiveWs(msg)
                pushLatestFrameNow(forceBypassHash = true)
            }
        }
    }

    // =========================================================================
    // المسار الأول: Gemini Live API Bidirectional WebSocket (أعلى سرعة ممكنة)
    // =========================================================================
    private suspend fun resolveLiveModelCandidates(): List<String> {
        val dbModels = runCatching { database.geminiModelDao().getAllOnce() }.getOrDefault(emptyList())
        val bidiModels = dbModels
            .filter { it.supportedMethodsJson.contains("bidiGenerateContent", ignoreCase = true) }
            .map { it.modelId.removePrefix("models/") }

        return buildList {
            for (pref in LIVE_MODEL_PRIORITY) {
                if (bidiModels.isEmpty() || bidiModels.any { it.equals(pref, ignoreCase = true) }) {
                    add(pref)
                }
            }
            bidiModels.forEach { m ->
                if (none { it.equals(m, ignoreCase = true) }) add(m)
            }
        }.ifEmpty { LIVE_MODEL_PRIORITY }
    }

    private fun buildWebSocketUrl(apiKey: String): String {
        val custom = geminiClient.getCustomRelayUrl().trim().trimEnd('/')
        val wsBase = when {
            custom.startsWith("https://") -> "wss://${custom.removePrefix("https://")}"
            custom.startsWith("http://") -> "ws://${custom.removePrefix("http://")}"
            else -> "wss://$DEFAULT_HOST"
        }
        return "$wsBase/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
    }

    private suspend fun runLiveWebSocketWithFailover(bot: BotEntity?, initialPrompt: String): Boolean {
        val candidates = resolveLiveModelCandidates()
        val allKeys = keyManager.getAllKeysOnce()
        if (allKeys.isEmpty()) {
            pushStatus("لا توجد مفاتيح API محفوظة.")
            return false
        }

        val maxKeyTries = minOf(allKeys.size, 3)
        for (modelId in candidates) {
            if (!sessionRunning.get()) return false
            val triedKeyIds = mutableSetOf<Long>()

            for (kTry in 0 until maxKeyTries) {
                if (!sessionRunning.get()) return false
                val key = keyManager.selectBestKey(modelId, triedKeyIds) ?: break
                triedKeyIds.add(key.id)

                // جرّب الإعداد الكامل أولاً، ثم الإعداد المبسط لو رد الخادم 1007
                for (minimalSetup in listOf(false, true)) {
                    if (!sessionRunning.get()) return false
                    pushStatus("اتصال حي: $modelId...")
                    val result = runSingleLiveWebSocketSession(
                        modelId = modelId,
                        apiKeyId = key.id,
                        apiKeyValue = key.apiKey,
                        minimalSetup = minimalSetup,
                        bot = bot,
                        initialPrompt = initialPrompt
                    )
                    when (result) {
                        WsOutcome.ENDED_BY_USER -> return true
                        WsOutcome.SESSION_RAN_OK -> {
                            // إذا انقطعت الجلسة بعد عمل ناجح، أعد الاتصال بنفس النموذج مع sessionResumption
                            if (!sessionRunning.get()) return true
                            delay(250L)
                            continue
                        }
                        WsOutcome.TRY_MINIMAL_SETUP -> {
                            if (minimalSetup) break
                        }
                        WsOutcome.SWITCH_KEY -> break
                        WsOutcome.SWITCH_MODEL -> break
                    }
                }
            }
        }
        return false
    }

    private enum class WsOutcome {
        ENDED_BY_USER,
        SESSION_RAN_OK,
        TRY_MINIMAL_SETUP,
        SWITCH_KEY,
        SWITCH_MODEL
    }

    private suspend fun runSingleLiveWebSocketSession(
        modelId: String,
        apiKeyId: Long,
        apiKeyValue: String,
        minimalSetup: Boolean,
        bot: BotEntity?,
        initialPrompt: String
    ): WsOutcome {
        val setupReady = CompletableDeferred<Boolean>()
        val closedDeferred = CompletableDeferred<Pair<Int, String>>()
        val gotSetupOk = AtomicBoolean(false)

        activeModelId = modelId
        currentKeyId = apiKeyId
        usesRealtimeTextOnly = modelId.contains("3.1-flash-live", ignoreCase = true)

        val request = Request.Builder()
            .url(buildWebSocketUrl(apiKeyValue))
            .build()

        val ws = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                activeWebSocket = webSocket
                val setupPayload = buildLiveSetupJson(modelId, minimalSetup, bot)
                webSocket.send(setupPayload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingLiveFrame(text, setupReady, gotSetupOk, modelId, apiKeyId)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleIncomingLiveFrame(bytes.utf8(), setupReady, gotSetupOk, modelId, apiKeyId)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!setupReady.isCompleted) setupReady.complete(false)
                if (!closedDeferred.isCompleted) closedDeferred.complete(code to reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code ?: 0
                val msg = "${if (httpCode > 0) "HTTP $httpCode " else ""}${t.message.orEmpty()}"
                if (!setupReady.isCompleted) setupReady.complete(false)
                if (!closedDeferred.isCompleted) closedDeferred.complete(httpCode to msg)
            }
        })

        val ready = withTimeoutOrNull(9_000L) { setupReady.await() } ?: false
        if (!ready) {
            val (code, reason) = closedDeferred.getCompletedOrNull() ?: (0 to "timeout")
            runCatching { ws.cancel() }
            activeWebSocket = null
            val lower = reason.lowercase()
            if (code == 429 || code == 401 || code == 403 || lower.contains("quota") || lower.contains("api key")) {
                return WsOutcome.SWITCH_KEY
            }
            if (code == 1007 || lower.contains("invalid argument") || lower.contains("unknown name")) {
                return if (!minimalSetup) WsOutcome.TRY_MINIMAL_SETUP else WsOutcome.SWITCH_MODEL
            }
            return WsOutcome.SWITCH_MODEL
        }

        // نجح البث الحي! فعّل الصوت الثنائي وبث الشاشة الفوري
        initAudioTrack()
        updateState(
            _state.value.copy(
                isConnected = true,
                isLiveWebSocket = true,
                modelId = modelId,
                modeBadge = "LIVE WS",
                statusText = "متصل مباشر • تحدّث أو اطلب المهمة الآن"
            )
        )
        startMicStreamer()
        startEventDrivenScreenStreamer()

        // أرسل أول لقطة + شجرة الواجهة + الأمر المبدئي فوراً
        pushLatestFrameNow(forceBypassHash = true)
        val snap = BotAccessibilityService.instance?.dumpFastUiSnapshot()
        if (initialPrompt.isNotBlank()) {
            val bootMsg = if (snap != null) {
                "$initialPrompt\n\n[الشاشة الحالية الآن (${snap.width}x${snap.height} | ${snap.packageName})]\n${snap.compactText}"
            } else initialPrompt
            sendUserTextToLiveWs(bootMsg)
        } else if (snap != null) {
            sendSilentContextToLiveWs("[بداية جلسة Skydive | الشاشة الحالية (${snap.width}x${snap.height} | ${snap.packageName})]\n${snap.compactText}")
        }

        val (closeCode, closeReason) = closedDeferred.await()
        micJob?.cancel(); micJob = null
        screenStreamJob?.cancel(); screenStreamJob = null
        activeWebSocket = null

        if (!sessionRunning.get()) return WsOutcome.ENDED_BY_USER
        if (closeCode == 1007 || closeCode == 1011) {
            sessionResumptionHandle = null
        }
        if (closeReason.lowercase().contains("quota") || closeCode == 429) {
            return WsOutcome.SWITCH_KEY
        }
        return WsOutcome.SESSION_RAN_OK
    }

    private fun <T> CompletableDeferred<T>.getCompletedOrNull(): T? =
        if (isCompleted) runCatching { getCompleted() }.getOrNull() else null

    private fun handleIncomingLiveFrame(
        raw: String,
        setupReady: CompletableDeferred<Boolean>,
        gotSetupOk: AtomicBoolean,
        modelId: String,
        apiKeyId: Long
    ) {
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return

        if (root.containsKey("setupComplete")) {
            if (gotSetupOk.compareAndSet(false, true)) {
                scope.launch { keyManager.markSuccess(apiKeyId, modelId) }
                setupReady.complete(true)
            }
            return
        }

        root["sessionResumptionUpdate"]?.jsonObject?.let { sru ->
            val resumable = sru["resumable"]?.jsonPrimitive?.booleanOrNull ?: true
            val handle = sru["newHandle"]?.jsonPrimitive?.content
            if (resumable && !handle.isNullOrBlank()) {
                sessionResumptionHandle = handle
            }
        }

        root["goAway"]?.let {
            pushStatus("تجديد البث الحي تلقائياً...")
        }

        root["toolCallCancellation"]?.jsonObject?.get("ids")?.jsonArray?.forEach { el ->
            val id = el.jsonPrimitive.content
            inFlightToolJobs.remove(id)?.cancel()
        }

        root["toolCall"]?.jsonObject?.get("functionCalls")?.jsonArray?.let { calls ->
            for (fcEl in calls) {
                val fc = fcEl.jsonObject
                val callId = fc["id"]?.jsonPrimitive?.content.orEmpty().ifBlank { UUID.randomUUID().toString() }
                val rawId = fc["id"]?.jsonPrimitive?.content
                val name = fc["name"]?.jsonPrimitive?.content ?: continue
                val args = fc["args"]?.jsonObject ?: buildJsonObject { }

                val job = scope.launch {
                    val resultObj = executeSkydiveTool(name, args)
                    if (sessionRunning.get()) {
                        sendToolResponseToLiveWs(rawId, name, resultObj)
                    }
                    inFlightToolJobs.remove(callId)
                }
                inFlightToolJobs[callId] = job
            }
        }

        root["serverContent"]?.jsonObject?.let { sc ->
            if (sc["interrupted"]?.jsonPrimitive?.booleanOrNull == true) {
                flushAudioPlayback()
                assistantTranscriptBuf.clear()
                isModelSpeaking = false
                pushStatus("توقف الكلام — أسمعك الآن")
            }

            sc["inputTranscription"]?.jsonObject?.get("text")?.jsonPrimitive?.content?.let { uTxt ->
                if (uTxt.isNotBlank()) {
                    userTranscriptBuf.append(uTxt)
                    updateState(_state.value.copy(lastTranscript = "أنت: ${userTranscriptBuf.toString().takeLast(90)}"))
                }
            }

            sc["outputTranscription"]?.jsonObject?.get("text")?.jsonPrimitive?.content?.let { aTxt ->
                if (aTxt.isNotBlank()) {
                    userTranscriptBuf.clear()
                    assistantTranscriptBuf.append(aTxt)
                    updateState(_state.value.copy(lastTranscript = assistantTranscriptBuf.toString().takeLast(110)))
                }
            }

            sc["modelTurn"]?.jsonObject?.get("parts")?.jsonArray?.forEach { partEl ->
                val part = partEl.jsonObject
                val isThought = part["thought"]?.jsonPrimitive?.booleanOrNull == true
                val inline = part["inlineData"]?.jsonObject
                if (inline != null) {
                    val mime = inline["mimeType"]?.jsonPrimitive?.content.orEmpty()
                    val b64 = inline["data"]?.jsonPrimitive?.content.orEmpty()
                    if (mime.startsWith("audio/pcm", ignoreCase = true) && b64.isNotBlank() && !_state.value.speakerMuted && !_state.value.isPaused) {
                        val pcm = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                        if (pcm != null && pcm.isNotEmpty()) {
                            isModelSpeaking = true
                            writePcmToSpeaker(pcm)
                        }
                    }
                } else if (!isThought) {
                    part["text"]?.jsonPrimitive?.content?.let { txt ->
                        if (txt.isNotBlank()) {
                            assistantTranscriptBuf.append(txt)
                            updateState(_state.value.copy(lastTranscript = assistantTranscriptBuf.toString().takeLast(110)))
                        }
                    }
                }
            }

            if (sc["turnComplete"]?.jsonPrimitive?.booleanOrNull == true) {
                isModelSpeaking = false
                if (assistantTranscriptBuf.length > 220) assistantTranscriptBuf.clear()
                userTranscriptBuf.clear()
            }
        }
    }

    private fun buildLiveSetupJson(modelId: String, minimalSetup: Boolean, bot: BotEntity?): String {
        val sysPrompt = buildSkydiveSystemPrompt(bot)
        val obj = buildJsonObject {
            put("setup", buildJsonObject {
                put("model", "models/${modelId.removePrefix("models/")}")
                put("generationConfig", buildJsonObject {
                    put("responseModalities", buildJsonArray { add(JsonPrimitive("AUDIO")) })
                })
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray { add(buildJsonObject { put("text", sysPrompt) }) })
                })
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", buildSkydiveToolDeclarations())
                    })
                })
                if (!minimalSetup) {
                    put("inputAudioTranscription", buildJsonObject { })
                    put("outputAudioTranscription", buildJsonObject { })
                    put("realtimeInputConfig", buildJsonObject {
                        put("automaticActivityDetection", buildJsonObject {
                            put("disabled", false)
                            put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                            put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                            put("prefixPaddingMs", 40)
                            put("silenceDurationMs", 280)
                        })
                        put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    })
                    put("sessionResumption", buildJsonObject {
                        sessionResumptionHandle?.let { put("handle", it) }
                    })
                    put("contextWindowCompression", buildJsonObject {
                        put("triggerTokens", "12000")
                        put("slidingWindow", buildJsonObject {
                            put("targetTokens", "4000")
                        })
                    })
                }
            })
        }
        return obj.toString()
    }

    private fun sendUserTextToLiveWs(text: String) {
        val ws = activeWebSocket ?: return
        val payload = if (usesRealtimeTextOnly) {
            buildJsonObject {
                put("realtimeInput", buildJsonObject { put("text", text) })
            }
        } else {
            buildJsonObject {
                put("clientContent", buildJsonObject {
                    put("turns", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray { add(buildJsonObject { put("text", text) }) })
                        })
                    })
                    put("turnComplete", true)
                })
            }
        }
        runCatching { ws.send(payload.toString()) }
    }

    private fun sendSilentContextToLiveWs(text: String) {
        val ws = activeWebSocket ?: return
        if (usesRealtimeTextOnly) return
        val payload = buildJsonObject {
            put("clientContent", buildJsonObject {
                put("turns", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", text) }) })
                    })
                })
                put("turnComplete", false)
            })
        }
        runCatching { ws.send(payload.toString()) }
    }

    private fun sendToolResponseToLiveWs(callId: String?, name: String, resultObj: JsonObject) {
        val ws = activeWebSocket ?: return
        val payload = buildJsonObject {
            put("toolResponse", buildJsonObject {
                put("functionResponses", buildJsonArray {
                    add(buildJsonObject {
                        if (!callId.isNullOrBlank()) put("id", callId)
                        put("name", name)
                        put("response", buildJsonObject {
                            put("result", resultObj)
                        })
                    })
                })
            })
        }
        runCatching { ws.send(payload.toString()) }
    }

    private fun sendVideoFrameToLiveWs(jpegBase64: String) {
        val ws = activeWebSocket ?: return
        val payload = buildJsonObject {
            put("realtimeInput", buildJsonObject {
                put("video", buildJsonObject {
                    put("mimeType", "image/jpeg")
                    put("data", jpegBase64)
                })
            })
        }
        runCatching { ws.send(payload.toString()) }
    }

    // =========================================================================
    // بث الشاشة الفوري المبني على الأحداث (Event-Driven Vision ~2.4 FPS)
    // =========================================================================
    private fun startEventDrivenScreenStreamer() {
        screenStreamJob?.cancel()
        screenStreamJob = scope.launch {
            // نبضة متابعة خفيفة كل 600ms مع استجابة فورية لأي حدث AccessibilityEvent
            val eventListenerJob = launch {
                BotAccessibilityService.fastEvents.collect {
                    if (!sessionRunning.get() || _state.value.isPaused || activeWebSocket == null) return@collect
                    val now = System.currentTimeMillis()
                    if (now - lastFrameSentMs.get() >= MIN_VIDEO_FRAME_INTERVAL_MS) {
                        pushLatestFrameNow(forceBypassHash = false)
                    }
                }
            }

            try {
                while (isActive && sessionRunning.get()) {
                    delay(650L)
                    if (_state.value.isPaused || activeWebSocket == null) continue
                    val now = System.currentTimeMillis()
                    val acc = BotAccessibilityService.instance ?: continue
                    val snap = acc.dumpFastUiSnapshot()
                    val uiChanged = snap.hash != lastUiSnapshotHash.get()
                    val needHeartbeat = now - lastFrameSentMs.get() >= HEARTBEAT_VIDEO_MS

                    if ((uiChanged || needHeartbeat) && (now - lastFrameSentMs.get() >= MIN_VIDEO_FRAME_INTERVAL_MS)) {
                        pushLatestFrameNow(forceBypassHash = needHeartbeat)
                    }
                }
            } finally {
                eventListenerJob.cancel()
            }
        }
    }

    private fun pushLatestFrameNow(forceBypassHash: Boolean = false) {
        val ws = activeWebSocket ?: return
        val acc = BotAccessibilityService.instance ?: return
        val now = System.currentTimeMillis()
        if (!forceBypassHash && now - lastFrameSentMs.get() < MIN_VIDEO_FRAME_INTERVAL_MS) return

        scope.launch {
            val snap = acc.dumpFastUiSnapshot()
            val jpg = acc.captureScreenFastJpegBase64(maxDim = 540, quality = 46, waitForSlot = false) ?: return@launch
            val frameSig = (jpg.length * 31) xor snap.hash
            if (!forceBypassHash && frameSig == lastFrameHash.get()) return@launch
            lastFrameHash.set(frameSig)
            lastUiSnapshotHash.set(snap.hash)
            lastFrameSentMs.set(System.currentTimeMillis())
            runCatching {
                val payload = buildJsonObject {
                    put("realtimeInput", buildJsonObject {
                        put("video", buildJsonObject {
                            put("mimeType", "image/jpeg")
                            put("data", jpg)
                        })
                    })
                }
                ws.send(payload.toString())
            }
        }
    }

    // =========================================================================
    // الصوت الثنائي الكامل (AudioRecord 16kHz + Hardware AEC/NS + AudioTrack 24kHz)
    // =========================================================================
    @SuppressLint("MissingPermission")
    private fun startMicStreamer() {
        micJob?.cancel()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateState(_state.value.copy(micMuted = true))
            return
        }

        micJob = scope.launch(Dispatchers.IO) {
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    MIC_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(MIC_CHUNK_BYTES * 2)

                val rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MIC_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, MIC_CHUNK_BYTES * 4)
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    updateState(_state.value.copy(micMuted = true, statusText = "المايك مشغول — استخدم زر توجيه"))
                    return@launch
                }

                audioRecord = rec
                val hasAec = runCatching {
                    if (AcousticEchoCanceler.isAvailable()) {
                        echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                        echoCanceler != null
                    } else false
                }.getOrDefault(false)

                runCatching {
                    if (NoiseSuppressor.isAvailable()) {
                        noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                    }
                }

                rec.startRecording()
                val pcmBuf = ByteArray(MIC_CHUNK_BYTES)

                while (isActive && sessionRunning.get()) {
                    val read = rec.read(pcmBuf, 0, pcmBuf.size)
                    if (read <= 0) {
                        delay(10L)
                        continue
                    }
                    if (_state.value.micMuted || _state.value.isPaused) continue
                    val ws = activeWebSocket ?: continue

                    // بوابة ذكية ضد الصدى إذا لم يتوفر AEC عتادي
                    if (!hasAec && isModelSpeaking && !_state.value.speakerMuted) {
                        val energy = computePcmRms(pcmBuf, read)
                        if (energy < 1400) continue
                    }

                    val chunk = if (read == pcmBuf.size) pcmBuf else pcmBuf.copyOf(read)
                    val b64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
                    val payload = """{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=16000","data":"$b64"}}}"""
                    runCatching { ws.send(payload) }
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                pushStatus("تنبيه المايك: ${e.message?.take(40)}")
            } finally {
                stopMicOnly()
            }
        }
    }

    private fun computePcmRms(buf: ByteArray, len: Int): Int {
        var sum = 0L
        var samples = 0
        var i = 0
        while (i + 1 < len) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            sum += absInt(s)
            samples++
            i += 2
        }
        return if (samples > 0) (sum / samples).toInt() else 0
    }

    private fun absInt(x: Int): Long = if (x < 0) -x.toLong() else x.toLong()

    private fun initAudioTrack() {
        synchronized(audioTrackLock) {
            if (audioTrack != null) return
            runCatching {
                val minOut = AudioTrack.getMinBufferSize(
                    PLAY_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(PLAY_SAMPLE_RATE)

                audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(PLAY_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minOut * 2, PLAY_SAMPLE_RATE * 2))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build().apply { play() }
            }
        }
    }

    private fun writePcmToSpeaker(pcm: ByteArray) {
        synchronized(audioTrackLock) {
            val track = audioTrack ?: return
            runCatching {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                track.write(pcm, 0, pcm.size)
            }
        }
    }

    private fun flushAudioPlayback() {
        isModelSpeaking = false
        synchronized(audioTrackLock) {
            val track = audioTrack ?: return
            runCatching {
                track.pause()
                track.flush()
                track.play()
            }
        }
    }

    private fun stopMicOnly() {
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching {
            audioRecord?.stop()
            audioRecord?.release()
        }
        audioRecord = null
    }

    private fun stopAndReleaseAudio() {
        stopMicOnly()
        synchronized(audioTrackLock) {
            runCatching {
                audioTrack?.stop()
                audioTrack?.release()
            }
            audioTrack = null
        }
    }

    // =========================================================================
    // المسار الاحتياطي الفائق السرعة: Turbo Event-Driven SSE (صفر تفكير / صفر تأخير أعمى)
    // =========================================================================
    private suspend fun runTurboEventDrivenFallback(bot: BotEntity?, initialPrompt: String) {
        val baseBot = bot ?: database.botDao().getById("default-monolith-agent") ?: return
        val turboModel = baseBot.modelId.removePrefix("models/").let {
            if (it.contains("gemma", true) || it.contains("image", true)) "gemini-3.8-flash" else it
        }
        val turboBot = baseBot.copy(
            modelId = turboModel,
            thinkingLevel = "LOW",
            thinkingBudget = 0,
            includeThoughts = false,
            webSearchEnabled = false
        )
        activeModelId = turboModel
        updateState(
            _state.value.copy(
                isConnected = true,
                isLiveWebSocket = false,
                modelId = turboModel,
                modeBadge = "TURBO SSE",
                statusText = "وضع السرعة القصوى جاهز — اضغط مايك أو توجيه ⚡"
            )
        )

        val sysPrompt = buildSkydiveSystemPrompt(baseBot)
        val declarations = buildSkydiveToolDeclarations()
        val contents = mutableListOf<JsonObject>()

        val firstTask = initialPrompt.ifBlank {
            "شاهد الشاشة الحالية وانتظر توجيهي الصوتي أو الكتابي."
        }
        synchronized(steerLock) {
            if (initialPrompt.isNotBlank()) pendingSteerQueue.addLast(firstTask)
        }

        while (sessionRunning.get()) {
            val nextSteer = synchronized(steerLock) {
                if (pendingSteerQueue.isNotEmpty()) pendingSteerQueue.removeFirst() else null
            }

            if (nextSteer != null) {
                val acc = BotAccessibilityService.instance
                val snap = acc?.dumpFastUiSnapshot()
                val jpg = acc?.captureScreenFastJpegBase64(maxDim = 540, quality = 46, waitForSlot = false)
                contents.add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        if (jpg != null) {
                            add(buildJsonObject {
                                put("inlineData", buildJsonObject {
                                    put("mimeType", "image/jpeg")
                                    put("data", jpg)
                                })
                            })
                        }
                        add(buildJsonObject {
                            put("text", buildString {
                                append(nextSteer)
                                if (snap != null) append("\n\n[الشاشة الحالية (${snap.width}x${snap.height} | ${snap.packageName})]\n${snap.compactText}")
                            })
                        })
                    })
                })

                var keepStepping = true
                var stepGuard = 0
                while (keepStepping && stepGuard < 60 && sessionRunning.get() && !_state.value.isPaused) {
                    stepGuard++
                    // إذا وصل توجيه جديد أثناء التنفيذ، نقاطع فوراً وننتقل إليه
                    if (synchronized(steerLock) { pendingSteerQueue.isNotEmpty() }) break

                    // تقليص سريع للسياق للاحتفاظ بالسرعة القصوى
                    val trimmedContents = if (contents.size > 14) {
                        JsonArray(listOf(contents.first()) + contents.takeLast(12).let { tail ->
                            val cut = tail.indexOfFirst { el ->
                                val parts = el["parts"]?.jsonArray
                                el["role"]?.jsonPrimitive?.content == "user" && parts?.any { it.jsonObject["functionResponse"] != null } != true
                            }.coerceAtLeast(0)
                            tail.drop(cut)
                        })
                    } else JsonArray(contents)

                    val turnDeferred = CompletableDeferred<Result<com.yahea.bot.network.GeminiGenerationResult>>()
                    turboTurnJob = scope.launch {
                        val res = geminiClient.generateTurnStreaming(
                            bot = turboBot,
                            contents = trimmedContents,
                            functionDeclarations = declarations,
                            enableNativeSearch = false,
                            systemInstructionText = sysPrompt
                        ) { _, liveAns ->
                            if (liveAns.isNotBlank()) {
                                updateState(_state.value.copy(lastTranscript = liveAns.takeLast(110)))
                            }
                        }
                        turnDeferred.complete(res)
                    }

                    val turnRes = try {
                        turnDeferred.await()
                    } catch (_: CancellationException) {
                        break
                    }

                    if (turnRes.isFailure) {
                        pushStatus("إعادة اتصال سريعة: ${turnRes.exceptionOrNull()?.message?.take(45)}")
                        delay(700L)
                        break
                    }

                    val turn = turnRes.getOrThrow()
                    val modelParts = runCatching { json.parseToJsonElement(turn.rawModelPartsJson).jsonArray }.getOrNull()
                    if (modelParts != null && modelParts.isNotEmpty()) {
                        contents.add(buildJsonObject {
                            put("role", "model")
                            put("parts", modelParts)
                        })
                    }

                    if (turn.text.isNotBlank()) {
                        updateState(_state.value.copy(lastTranscript = turn.text.take(120)))
                        if (!_state.value.speakerMuted) voiceManager.speak(turn.text.take(220))
                    }

                    if (turn.functionCalls.isEmpty()) {
                        keepStepping = false
                        pushStatus("جاهز للتوجيه التالي ⚡")
                        break
                    }

                    val respParts = mutableListOf<JsonObject>()
                    var latestShot: String? = null
                    for (call in turn.functionCalls) {
                        val resObj = executeSkydiveTool(call.name, call.args)
                        if (call.name == "end_skydive_session") keepStepping = false
                        respParts.add(buildJsonObject {
                            put("functionResponse", buildJsonObject {
                                put("name", call.name)
                                if (!call.id.isNullOrBlank()) put("id", call.id)
                                put("response", buildJsonObject { put("result", resObj) })
                            })
                        })
                        latestShot = BotAccessibilityService.instance
                            ?.captureScreenFastJpegBase64(maxDim = 540, quality = 46, waitForSlot = false)
                    }
                    if (latestShot != null) {
                        respParts.add(buildJsonObject {
                            put("inlineData", buildJsonObject {
                                put("mimeType", "image/jpeg")
                                put("data", latestShot)
                            })
                        })
                    }
                    contents.add(buildJsonObject {
                        put("role", "user")
                        put("parts", JsonArray(respParts))
                    })
                }
            } else {
                delay(180L)
            }
        }
    }

    // =========================================================================
    // تنفيذ الأدوات اللحظي (<15ms للنقر الفوري + 120ms كحد أقصى للانتظار الحقيقي)
    // =========================================================================
    private suspend fun executeSkydiveTool(name: String, args: JsonObject): JsonObject {
        val acc = BotAccessibilityService.instance ?: return buildJsonObject {
            put("ok", false)
            put("detail", "خدمة إمكانية الوصول غير مفعلة.")
        }
        if (_state.value.isPaused && name != "clear_watchers" && name != "end_skydive_session") {
            return buildJsonObject {
                put("ok", false)
                put("detail", "الجلسة موقوفة مؤقتاً بيد المستخدم.")
            }
        }

        val t0 = SystemClock.elapsedRealtime()
        var ok = false
        var detail = ""
        var waitForUiMs = 110L
        var ignorePkg = ""

        when (name) {
            "click_text" -> {
                val target = args["target"]?.jsonPrimitive?.content.orEmpty()
                val exact = args["exact"]?.jsonPrimitive?.booleanOrNull ?: false
                pushStatus("⚡ نقر: $target")
                val res = acc.clickElementFast(target, exactMatch = exact)
                ok = res.ok
                detail = res.message
                if (res.x >= 0f && res.y >= 0f) {
                    val ms = SystemClock.elapsedRealtime() - t0
                    overlayController.showTap(res.x, res.y, "⚡ ${target.take(16)} • ${ms}ms")
                }
            }

            "click_id" -> {
                val viewId = args["view_id"]?.jsonPrimitive?.content.orEmpty()
                pushStatus("⚡ نقر ID: ${viewId.substringAfterLast('/')}")
                val res = acc.clickByViewIdFast(viewId)
                ok = res.ok
                detail = res.message
                if (res.x >= 0f && res.y >= 0f) {
                    val ms = SystemClock.elapsedRealtime() - t0
                    overlayController.showTap(res.x, res.y, "⚡ ${viewId.substringAfterLast('/')} • ${ms}ms")
                }
            }

            "tap_normalized" -> {
                val xn = args["x"]?.jsonPrimitive?.floatOrNull ?: 500f
                val yn = args["y"]?.jsonPrimitive?.floatOrNull ?: 500f
                val (tapped, pt) = acc.tapNormalizedFast(xn, yn)
                ok = tapped
                detail = "نقر (${pt.first}, ${pt.second}) = $ok"
                val ms = SystemClock.elapsedRealtime() - t0
                overlayController.showTap(pt.first.toFloat(), pt.second.toFloat(), "⚡ ${ms}ms")
            }

            "tap_px" -> {
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 0f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 0f
                ok = acc.tapFast(x, y)
                detail = "نقر (${x.toInt()}, ${y.toInt()}) = $ok"
                val ms = SystemClock.elapsedRealtime() - t0
                overlayController.showTap(x, y, "⚡ ${ms}ms")
            }

            "double_tap" -> {
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 500f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 500f
                val isNorm = args["normalized"]?.jsonPrimitive?.booleanOrNull ?: true
                val dm = context.resources.displayMetrics
                val rx = if (isNorm) (x / 1000f) * dm.widthPixels else x
                val ry = if (isNorm) (y / 1000f) * dm.heightPixels else y
                ok = acc.doubleTap(rx, ry)
                detail = "نقر مزدوج (${rx.toInt()}, ${ry.toInt()})"
                overlayController.showTap(rx, ry, "⚡⚡ نقر مزدوج")
            }

            "long_press" -> {
                val x = args["x"]?.jsonPrimitive?.floatOrNull ?: 500f
                val y = args["y"]?.jsonPrimitive?.floatOrNull ?: 500f
                val isNorm = args["normalized"]?.jsonPrimitive?.booleanOrNull ?: true
                val dm = context.resources.displayMetrics
                val rx = if (isNorm) (x / 1000f) * dm.widthPixels else x
                val ry = if (isNorm) (y / 1000f) * dm.heightPixels else y
                ok = acc.longPress(rx, ry, durationMs = 550L)
                detail = "ضغط مطول (${rx.toInt()}, ${ry.toInt()})"
                overlayController.showTap(rx, ry, "ضغط مطول")
            }

            "input_text" -> {
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val replace = args["replace"]?.jsonPrimitive?.booleanOrNull ?: true
                val submit = args["submit_enter"]?.jsonPrimitive?.booleanOrNull ?: false
                pushStatus("⌨ كتابة: ${text.take(22)}")
                detail = acc.inputText(text, replaceExisting = replace, submitEnter = submit)
                ok = detail.contains("بنجاح")
            }

            "swipe_fast" -> {
                val dir = args["direction"]?.jsonPrimitive?.content.orEmpty()
                val dm = context.resources.displayMetrics
                val w = dm.widthPixels.toFloat()
                val h = dm.heightPixels.toFloat()
                val (sx, sy, ex, ey) = if (dir.isNotBlank()) {
                    when (dir.lowercase()) {
                        "down" -> listOf(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.25f)
                        "up" -> listOf(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.72f)
                        "left" -> listOf(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f)
                        "right" -> listOf(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f)
                        else -> listOf(w * 0.5f, h * 0.70f, w * 0.5f, h * 0.30f)
                    }
                } else {
                    listOf(
                        ((args["start_x"]?.jsonPrimitive?.floatOrNull ?: 500f) / 1000f) * w,
                        ((args["start_y"]?.jsonPrimitive?.floatOrNull ?: 750f) / 1000f) * h,
                        ((args["end_x"]?.jsonPrimitive?.floatOrNull ?: 500f) / 1000f) * w,
                        ((args["end_y"]?.jsonPrimitive?.floatOrNull ?: 250f) / 1000f) * h
                    )
                }
                ok = acc.swipeFast(sx, sy, ex, ey, durationMs = 170L)
                detail = "سحب سريع ${dir.ifBlank { "مخصص" }}"
                overlayController.showSwipe(sx, sy, ex, ey, "⚡ تمرير ${dir.ifBlank { "" }}")
            }

            "open_app" -> {
                val appName = args["app_name"]?.jsonPrimitive?.content.orEmpty()
                pushStatus("⚡ فتح: $appName")
                detail = BotAccessibilityService.openAppByNameStatic(context, appName)
                ok = !detail.startsWith("لم أجد")
                waitForUiMs = 520L
                ignorePkg = context.packageName
            }

            "global_action" -> {
                val action = args["action"]?.jsonPrimitive?.content.orEmpty()
                ok = acc.executeGlobalActionName(action)
                detail = "أمر النظام: $action = $ok"
            }

            "watch_and_tap" -> {
                val targetsRaw = args["targets"]?.jsonPrimitive?.content.orEmpty()
                val exact = args["exact"]?.jsonPrimitive?.booleanOrNull ?: false
                val once = args["once"]?.jsonPrimitive?.booleanOrNull ?: true
                val timeoutSec = (args["timeout_seconds"]?.jsonPrimitive?.intOrNull ?: 20).coerceIn(2, 120)
                val label = args["label"]?.jsonPrimitive?.content.orEmpty().ifBlank { targetsRaw.take(20) }
                val watcher = BotAccessibilityService.registerAutoClickWatcher(
                    targetsRaw = targetsRaw,
                    exactMatch = exact,
                    once = once,
                    timeoutMs = timeoutSec * 1000L,
                    label = label
                )
                ok = watcher != null
                detail = if (watcher != null) {
                    "تم تفعيل مراقب ضغط فوري محلي (<15ms) للأهداف: $targetsRaw (once=$once, id=${watcher.id})"
                } else "targets فارغة."
                waitForUiMs = 0L
                updateWatcherCount()
            }

            "clear_watchers" -> {
                BotAccessibilityService.clearAutoClickWatchers()
                ok = true
                detail = "تم حذف جميع مراقبي الضغط الفوري."
                waitForUiMs = 0L
                updateWatcherCount()
            }

            "get_screen_tree" -> {
                ok = true
                detail = "تم تحديث الشاشة."
                waitForUiMs = 0L
            }

            "clipboard_set" -> {
                val text = args["text"]?.jsonPrimitive?.content.orEmpty()
                val (cOk, msg) = BotAccessibilityService.setClipboardText(context, text)
                ok = cOk
                detail = msg
                waitForUiMs = 0L
            }

            "clipboard_get" -> {
                val (cOk, msg) = BotAccessibilityService.getClipboardText(context)
                ok = cOk
                detail = msg
                waitForUiMs = 0L
            }

            "launch_intent" -> {
                val type = args["action_type"]?.jsonPrimitive?.content ?: "url"
                val target = args["target"]?.jsonPrimitive?.content.orEmpty()
                val extra = args["extra_text"]?.jsonPrimitive?.content.orEmpty()
                val (iOk, msg) = BotAccessibilityService.launchSystemIntent(context, type, target, extra)
                ok = iOk
                detail = msg
                waitForUiMs = 450L
            }

            "end_skydive_session" -> {
                val summary = args["summary"]?.jsonPrimitive?.content ?: "اكتملت المهمة بنجاح!"
                ok = true
                detail = summary
                waitForUiMs = 0L
                recordLog(summary)
                scope.launch {
                    delay(1200L)
                    stopSession(summary.take(60))
                }
            }

            else -> {
                ok = false
                detail = "أداة غير معروفة: $name"
                waitForUiMs = 0L
            }
        }

        val elapsedMs = SystemClock.elapsedRealtime() - t0
        if (name != "watch_and_tap" && name != "clear_watchers" && name != "get_screen_tree" && name != "end_skydive_session") {
            val total = actionsCounter.incrementAndGet()
            updateState(_state.value.copy(actionsCount = total, lastLatencyMs = elapsedMs))
            recordLog("$name: ${detail.take(60)} (${elapsedMs}ms)")
        }

        // انتظار مبني على الحدث الحقيقي بدلاً من النوم الأعمى
        if (waitForUiMs > 0L) {
            BotAccessibilityService.awaitUiChange(timeoutMs = waitForUiMs, ignorePackage = ignorePkg)
        }

        val snap = acc.dumpFastUiSnapshot()
        if (_state.value.isLiveWebSocket && waitForUiMs > 0L) {
            pushLatestFrameNow(forceBypassHash = false)
        }

        return buildJsonObject {
            put("ok", ok)
            put("ms", elapsedMs)
            put("detail", detail)
            put("pkg", snap.packageName)
            put("size", "${snap.width}x${snap.height}")
            put("watchers", BotAccessibilityService.listAutoClickWatchers().size)
            put("screen", snap.compactText)
        }
    }

    private fun buildSkydiveSystemPrompt(bot: BotEntity?): String {
        val dm = context.resources.displayMetrics
        return """
            أنت Skydive على هاتف Android 13 (Realme GT Master Edition • ${dm.widthPixels}x${dm.heightPixels}).
            مهمتك: تنفيذ أوامر المستخدم بأقصى سرعة ممكنة على الشاشة الحقيقية مع بث مباشر وتفاعل صوتي فوري.
            قواعد السرعة المطلقة:
            1) تكلّم باختصار شديد وسرعة (كلمتين أو جملة قصيرة مثل: "جاري الفتح"، "تم"، "ضغطت موافق") وتنفّذ الأدوات فوراً دون مقدمات.
            2) كل أداة ترجع لك فوراً شجرة الشاشة الجديدة `screen`؛ انظر إليها وواصل الخطوة التالية مباشرة في سلسلة سريعة.
            3) عند انتظار زر سيظهر (إعلان، تخطي، موافق، سماح، التالي، إرسال، تحميل) استخدم `watch_and_tap` فوراً! المراقب يضغط الزر محلياً على الجهاز في أقل من 15ms قبل أن تراه الشبكة حتى.
            4) فضّل `click_text` أو `click_id` عندما يظهر العنصر بالاسم في `screen`، واستخدم `tap_normalized` (0..1000) للأيقونات أو الصور غير المسماة التي تراها في البث المرئي.
            5) إذا قاطعك المستخدم بصوته أو غيّر الخطة كتابةً أثناء العمل: استجب فوراً للتوجيه الجديد! نفّذ `clear_watchers` إن تغير الهدف القديم وابدأ بالهدف الجديد مباشرة دون تكرار أو جدال.
            6) لا تطلب تأكيداً للخطوات العادية. اسأل فقط قبل الإجراءات الخطيرة (حذف حساب، إرسال أموال، مكالمة رسمية).
            ${bot?.systemPrompt?.take(350)?.let { "\nتفضيلات البوت:\n$it" }.orEmpty()}
        """.trimIndent()
    }

    private fun buildSkydiveToolDeclarations(): JsonArray {
        return buildJsonArray {
            add(schema("click_text", "نقر فوري (<15ms) على عنصر بالنص أو الوصف (يدعم بدائل مفصولة بـ | مثل 'موافق|OK').", mapOf("target" to "STRING", "exact" to "BOOLEAN"), listOf("target")))
            add(schema("click_id", "نقر فوري باستخدام معرّف العنصر viewId (مثل id=send أو com.app:id/btn).", mapOf("view_id" to "STRING"), listOf("view_id")))
            add(schema("tap_normalized", "نقر سريع بإحداثيات نسبية 0..1000 من البث المرئي.", mapOf("x" to "NUMBER", "y" to "NUMBER"), listOf("x", "y")))
            add(schema("tap_px", "نقر سريع بإحداثيات البكسل الحقيقية.", mapOf("x" to "NUMBER", "y" to "NUMBER"), listOf("x", "y")))
            add(schema("double_tap", "نقر مزدوج سريع (0..1000 إذا كان normalized=true).", mapOf("x" to "NUMBER", "y" to "NUMBER", "normalized" to "BOOLEAN"), listOf("x", "y")))
            add(schema("long_press", "ضغط مطول.", mapOf("x" to "NUMBER", "y" to "NUMBER", "normalized" to "BOOLEAN"), listOf("x", "y")))
            add(schema("input_text", "كتابة نص فورية داخل الحقل النشط مع خيار الإرسال.", mapOf("text" to "STRING", "replace" to "BOOLEAN", "submit_enter" to "BOOLEAN"), listOf("text")))
            add(schema("swipe_fast", "سحب فوري (direction: up|down|left|right أو إحداثيات 0..1000).", mapOf("direction" to "STRING", "start_x" to "NUMBER", "start_y" to "NUMBER", "end_x" to "NUMBER", "end_y" to "NUMBER")))
            add(schema("open_app", "فتح أي تطبيق فوراً بالاسم العربي/الإنجليزي أو اسم الحزمة.", mapOf("app_name" to "STRING"), listOf("app_name")))
            add(schema("global_action", "زر نظام فوري: back|home|recents|notifications|quick_settings.", mapOf("action" to "STRING"), listOf("action")))
            add(schema("watch_and_tap", "سلاح السرعة: يراقب الشاشة محلياً ويضغط فوراً (<15ms) عند ظهور أي زر مطابق دون انتظار الشبكة! افصل البدائل بـ | مثل 'Skip|تخطي|تخطي الإعلان'.", mapOf("targets" to "STRING", "exact" to "BOOLEAN", "once" to "BOOLEAN", "timeout_seconds" to "INTEGER", "label" to "STRING"), listOf("targets")))
            add(schema("clear_watchers", "يلغي كل مراقبي الضغط التلقائي فوراً عند تغيير الخطة."))
            add(schema("get_screen_tree", "قراءة الشجرة التفاعلية الحالية فوراً."))
            add(schema("clipboard_set", "نسخ نص إلى الحافظة.", mapOf("text" to "STRING"), listOf("text")))
            add(schema("clipboard_get", "قراءة الحافظة."))
            add(schema("launch_intent", "فتح رابط أو إعدادات مباشرة (url|settings|dial|sms|mailto|geo).", mapOf("action_type" to "STRING", "target" to "STRING", "extra_text" to "STRING"), listOf("action_type", "target")))
            add(schema("end_skydive_session", "إنهاء الجلسة بعد إتمام المهمة وتقديم ملخص قصير.", mapOf("summary" to "STRING"), listOf("summary")))
        }
    }

    private fun schema(
        name: String,
        desc: String,
        props: Map<String, String> = emptyMap(),
        required: List<String> = emptyList()
    ): JsonObject {
        return buildJsonObject {
            put("name", name)
            put("description", desc)
            if (props.isNotEmpty()) {
                put("parameters", buildJsonObject {
                    put("type", "OBJECT")
                    put("properties", buildJsonObject {
                        props.forEach { (k, t) ->
                            put(k, buildJsonObject { put("type", t) })
                        }
                    })
                    if (required.isNotEmpty()) {
                        put("required", JsonArray(required.map { JsonPrimitive(it) }))
                    }
                })
            }
        }
    }

    private fun recordLog(line: String) {
        synchronized(sessionActionLogs) {
            if (sessionActionLogs.size >= 80) sessionActionLogs.removeAt(0)
            sessionActionLogs.add(line)
        }
    }

    private fun updateWatcherCount() {
        updateState(_state.value.copy(activeWatchersCount = BotAccessibilityService.listAutoClickWatchers().size))
    }

    private fun pushStatus(text: String) {
        updateState(_state.value.copy(statusText = text))
    }

    private fun updateState(next: SkydiveState) {
        _state.value = next
        if (next.isActive) {
            overlayController.updateState(
                modeBadge = if (next.activeWatchersCount > 0) "${next.modeBadge} • 👁${next.activeWatchersCount}" else next.modeBadge,
                status = next.statusText + if (next.lastLatencyMs > 0L) " (${next.lastLatencyMs}ms)" else "",
                transcript = next.lastTranscript,
                micMuted = next.micMuted,
                speakerMuted = next.speakerMuted,
                paused = next.isPaused,
                activePulse = isModelSpeaking || next.isConnected
            )
        }
    }
}
