package com.yahea.bot.ui

import android.app.Application
import android.content.ComponentName
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yahea.bot.BotApplication
import com.yahea.bot.automation.AgentUiState
import com.yahea.bot.automation.BotAccessibilityService
import com.yahea.bot.automation.SkydiveState
import com.yahea.bot.automation.TermuxBridgeManager
import com.yahea.bot.data.ApiKeyEntity
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ChatMessageEntity
import com.yahea.bot.data.GeminiModelEntity
import com.yahea.bot.data.MemoryEntity
import com.yahea.bot.data.ModelCapabilityResolver
import com.yahea.bot.data.PendingAttachment
import com.yahea.bot.data.ScheduledTaskEntity
import com.yahea.bot.data.TaskPlanEntity
import com.yahea.bot.data.ThinkingLevelOption
import com.yahea.bot.overlay.FloatingHudService
import com.yahea.bot.utils.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as BotApplication).container
    private val db = container.database

    val bots: StateFlow<List<BotEntity>> = db.botDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedBotId = MutableStateFlow<String?>("default-monolith-agent")

    val activeBot: StateFlow<BotEntity?> = combine(bots, _selectedBotId) { botList, selId ->
        botList.firstOrNull { it.id == selId } ?: botList.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val messages: StateFlow<List<ChatMessageEntity>> = activeBot
        .flatMapLatest { bot ->
            if (bot == null) flowOf(emptyList()) else db.chatMessageDao().observeForBot(bot.id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val memories: StateFlow<List<MemoryEntity>> = container.memoryAndTaskEngine.observeAllMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val scheduledTasks: StateFlow<List<ScheduledTaskEntity>> = container.proactiveScheduler.observeTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeTaskPlan: StateFlow<TaskPlanEntity?> = activeBot
        .flatMapLatest { bot ->
            if (bot == null) flowOf(null) else container.memoryAndTaskEngine.observeLatestTaskPlan(bot.id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val apiKeys: StateFlow<List<ApiKeyEntity>> = container.keyManager.observeKeys()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val models: StateFlow<List<GeminiModelEntity>> = db.geminiModelDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val agentState: StateFlow<AgentUiState> = container.agentEngine.state
    val skydiveState: StateFlow<SkydiveState> = container.skydiveEngine.state
    val isListening: StateFlow<Boolean> = container.voiceManager.isListening
    val partialTranscript: StateFlow<String> = container.voiceManager.partialText
    val isSpeaking: StateFlow<Boolean> = container.voiceManager.isSpeaking
    val isHudRunning: StateFlow<Boolean> = FloatingHudService.isRunning

    private val _pendingAttachments = MutableStateFlow<List<PendingAttachment>>(emptyList())
    val pendingAttachments: StateFlow<List<PendingAttachment>> = _pendingAttachments.asStateFlow()

    private val _isFetchingModels = MutableStateFlow(false)
    val isFetchingModels: StateFlow<Boolean> = _isFetchingModels.asStateFlow()

    private val _isTestingKeys = MutableStateFlow(false)
    val isTestingKeys: StateFlow<Boolean> = _isTestingKeys.asStateFlow()

    private val _accessibilityEnabled = MutableStateFlow(false)
    val accessibilityEnabled: StateFlow<Boolean> = _accessibilityEnabled.asStateFlow()

    private val _overlayEnabled = MutableStateFlow(false)
    val overlayEnabled: StateFlow<Boolean> = _overlayEnabled.asStateFlow()

    private val _batteryOptimizationIgnored = MutableStateFlow(false)
    val batteryOptimizationIgnored: StateFlow<Boolean> = _batteryOptimizationIgnored.asStateFlow()

    private val _exactAlarmGranted = MutableStateFlow(false)
    val exactAlarmGranted: StateFlow<Boolean> = _exactAlarmGranted.asStateFlow()

    private val _termuxInstalled = MutableStateFlow(false)
    val termuxInstalled: StateFlow<Boolean> = _termuxInstalled.asStateFlow()

    private val _termuxPermissionGranted = MutableStateFlow(false)
    val termuxPermissionGranted: StateFlow<Boolean> = _termuxPermissionGranted.asStateFlow()

    private val _termuxStatusReport = MutableStateFlow("اضغط «فحص الاتصال» لمعاينة حالة جسر Termux والأدوات المثبتة.")
    val termuxStatusReport: StateFlow<String> = _termuxStatusReport.asStateFlow()

    private val _termuxOutput = MutableStateFlow("جاهز لتنفيذ أوامر Linux/ARM64 مباشرة داخل Termux...")
    val termuxOutput: StateFlow<String> = _termuxOutput.asStateFlow()

    private val _isRunningTermux = MutableStateFlow(false)
    val isRunningTermux: StateFlow<Boolean> = _isRunningTermux.asStateFlow()

    private val _isCheckingTermux = MutableStateFlow(false)
    val isCheckingTermux: StateFlow<Boolean> = _isCheckingTermux.asStateFlow()

    private val _isInstallingTermuxSuite = MutableStateFlow(false)
    val isInstallingTermuxSuite: StateFlow<Boolean> = _isInstallingTermuxSuite.asStateFlow()

    private val _googleAccountLoggedIn = MutableStateFlow(container.googleSearcher.hasGoogleSessionCookies())
    val googleAccountLoggedIn: StateFlow<Boolean> = _googleAccountLoggedIn.asStateFlow()

    private val _customRelayUrl = MutableStateFlow(container.geminiClient.getCustomRelayUrl())
    val customRelayUrl: StateFlow<String> = _customRelayUrl.asStateFlow()

    private val _workspaceFiles = MutableStateFlow<List<File>>(emptyList())
    val workspaceFiles: StateFlow<List<File>> = _workspaceFiles.asStateFlow()

    private val _terminalOutput = MutableStateFlow("جاهز لتنفيذ أوامر Shell في الجلسة المستمرة...")
    val terminalOutput: StateFlow<String> = _terminalOutput.asStateFlow()

    private val _isRunningTerminal = MutableStateFlow(false)
    val isRunningTerminal: StateFlow<Boolean> = _isRunningTerminal.asStateFlow()

    private val _toolchainReport = MutableStateFlow("اضغط فحص لمعاينة حالة الأدوات والبيئات...")
    val toolchainReport: StateFlow<String> = _toolchainReport.asStateFlow()

    private val _isInstallingTool = MutableStateFlow(false)
    val isInstallingTool: StateFlow<Boolean> = _isInstallingTool.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    init {
        refreshPermissionsState()
        refreshWorkspaceFiles()
        inspectToolchain()
        viewModelScope.launch {
            container.keyManager.clearExpiredAndTransientCooldownsOnBoot()
        }
        viewModelScope.launch {
            activeBot.collect { bot ->
                if (bot != null) {
                    container.agentEngine.setLiveVisionEnabled(bot.liveVisionEnabled)
                }
            }
        }
    }

    fun toggleSkydive(initialPrompt: String = "") {
        val botId = activeBot.value?.id ?: "default-monolith-agent"
        if (skydiveState.value.isActive && initialPrompt.isBlank()) {
            container.skydiveEngine.stopSession("تم إيقاف Skydive")
        } else {
            container.skydiveEngine.startSession(
                botId = botId,
                initialPrompt = initialPrompt,
                onFeedback = { msg -> _toastMessage.value = msg }
            )
        }
    }

    fun steerSkydive(text: String) {
        container.skydiveEngine.steerTask(text)
    }

    fun refreshPermissionsState() {
        val ctx = getApplication<Application>()
        _overlayEnabled.value = Settings.canDrawOverlays(ctx)
        _accessibilityEnabled.value = BotAccessibilityService.isRunning.value || isAccessibilitySettingsEnabled()
        val pm = ctx.getSystemService(PowerManager::class.java)
        _batteryOptimizationIgnored.value = pm.isIgnoringBatteryOptimizations(ctx.packageName)
        _exactAlarmGranted.value = container.proactiveScheduler.canScheduleExactAlarms()
        _googleAccountLoggedIn.value = container.googleSearcher.hasGoogleSessionCookies()
        _termuxInstalled.value = container.termuxBridge.isTermuxInstalled()
        _termuxPermissionGranted.value = container.termuxBridge.isRunCommandPermissionGranted()
    }

    // === خزنة الذاكرة اليدوية (نصوص + صور + أي ملف) ===
    fun prepareMemoryAttachmentFromUri(uri: Uri, onReady: (PendingAttachment?) -> Unit) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                val ctx = getApplication<Application>()
                FileUtils.copyUriToInternalAttachment(
                    context = ctx,
                    uri = uri,
                    targetDir = FileUtils.memoryVaultDir(ctx),
                    maxImageDim = 1600
                )
            }
            if (res == null) _toastMessage.value = "تعذر قراءة الملف المحدد للذاكرة."
            onReady(res)
        }
    }

    fun prepareMemoryCameraAttachment(file: File, onReady: (PendingAttachment?) -> Unit) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                if (!file.exists() || file.length() == 0L) null
                else {
                    val ctx = getApplication<Application>()
                    FileUtils.copyUriToInternalAttachment(
                        context = ctx,
                        uri = Uri.fromFile(file),
                        targetDir = FileUtils.memoryVaultDir(ctx),
                        maxImageDim = 1600
                    )
                }
            }
            if (res == null) _toastMessage.value = "تعذر حفظ الصورة الملتقطة في الذاكرة."
            onReady(res)
        }
    }

    fun saveMemoryEntry(
        existingId: Long?,
        title: String,
        content: String,
        category: String,
        tags: String,
        importance: Int,
        attachment: PendingAttachment?,
        removeExistingAttachment: Boolean
    ) {
        viewModelScope.launch {
            val botId = activeBot.value?.id ?: "GLOBAL"
            val (_, msg) = container.memoryAndTaskEngine.saveMemory(
                botId = botId,
                title = title,
                content = content,
                category = category,
                tags = tags,
                importance = importance,
                existingId = existingId,
                attachmentPath = attachment?.localPath,
                attachmentName = attachment?.displayName,
                attachmentMime = attachment?.mimeType,
                attachmentSize = attachment?.sizeBytes ?: 0L,
                attachmentIsImage = attachment?.isImage ?: false,
                removeExistingAttachment = removeExistingAttachment
            )
            _toastMessage.value = msg
        }
    }

    fun attachMemoryFileToChat(memory: MemoryEntity) {
        val path = memory.attachmentPath
        if (path.isNullOrBlank()) return
        val file = File(path)
        if (!file.exists()) {
            _toastMessage.value = "الملف غير موجود على القرص."
            return
        }
        val att = PendingAttachment(
            id = UUID.randomUUID().toString(),
            localPath = file.absolutePath,
            displayName = memory.attachmentName ?: file.name,
            mimeType = memory.attachmentMime ?: FileUtils.guessMimeType(file.name),
            sizeBytes = file.length(),
            isImage = memory.attachmentIsImage,
            isPreparing = false
        )
        _pendingAttachments.value = _pendingAttachments.value + att
        _toastMessage.value = "تم إرفاق «${att.displayName}» بالمحادثة ✓"
    }

    fun deleteMemory(id: Long) {
        viewModelScope.launch {
            val (_, msg) = container.memoryAndTaskEngine.deleteMemory(id)
            _toastMessage.value = msg
        }
    }

    // === المجدول التلقائي للرسائل والمهام الدورية ===
    fun saveScheduledTask(
        existingId: String?,
        botId: String,
        title: String,
        prompt: String,
        intervalMinutes: Int,
        isOneShot: Boolean,
        enabled: Boolean,
        sendNotification: Boolean,
        speakOutLoud: Boolean,
        firstDelayMinutes: Int? = null
    ) {
        viewModelScope.launch {
            if (prompt.isBlank()) {
                _toastMessage.value = "اكتب نص الرسالة أو المهمة التلقائية أولاً."
                return@launch
            }
            val saved = container.proactiveScheduler.createOrUpdateTask(
                existingId = existingId,
                botId = botId.ifBlank { activeBot.value?.id ?: "default-monolith-agent" },
                title = title,
                prompt = prompt,
                intervalMinutes = intervalMinutes,
                isOneShot = isOneShot,
                enabled = enabled,
                sendNotification = sendNotification,
                speakOutLoud = speakOutLoud,
                firstDelayMinutes = firstDelayMinutes
            )
            _toastMessage.value = if (saved.enabled) {
                "تم جدولة «${saved.title}» (${FileUtils.formatDateTime(saved.nextRunAtMs)}) ✓"
            } else {
                "تم حفظ المهمة المجدولة (متوقفة)."
            }
        }
    }

    fun toggleScheduledTask(taskId: String, enabled: Boolean) {
        viewModelScope.launch {
            container.proactiveScheduler.setTaskEnabled(taskId, enabled)
            _toastMessage.value = if (enabled) "تم تفعيل المهمة المجدولة ✓" else "تم إيقاف المهمة المجدولة."
        }
    }

    fun runScheduledTaskNow(task: ScheduledTaskEntity) {
        container.agentEngine.triggerProactiveScheduledTask(task, forceEvenIfManual = true)
        _toastMessage.value = "بدأ تنفيذ «${task.title}» الآن..."
    }

    fun deleteScheduledTask(taskId: String) {
        viewModelScope.launch {
            container.proactiveScheduler.deleteTask(taskId)
            _toastMessage.value = "تم حذف المهمة المجدولة."
        }
    }

    // === Termux ===
    fun refreshTermuxStatus(runLiveProbe: Boolean = false) {
        val installed = container.termuxBridge.isTermuxInstalled()
        val granted = container.termuxBridge.isRunCommandPermissionGranted()
        _termuxInstalled.value = installed
        _termuxPermissionGranted.value = granted

        if (!runLiveProbe) {
            if (!installed) {
                _termuxStatusReport.value = "تطبيق Termux (com.termux) غير مثبت على الجهاز."
            } else if (!granted) {
                _termuxStatusReport.value = "Termux مثبت ✓ — امنح صلاحية RUN_COMMAND ثم فعّل allow-external-apps = true."
            }
            return
        }
        if (_isCheckingTermux.value) return
        viewModelScope.launch {
            _isCheckingTermux.value = true
            try {
                val (_, report) = container.termuxBridge.getStatusAndToolsReport()
                _termuxStatusReport.value = report
            } finally {
                _isCheckingTermux.value = false
            }
        }
    }

    fun runQuickTermuxCommand(command: String) {
        if (command.isBlank() || _isRunningTermux.value) return
        viewModelScope.launch {
            _isRunningTermux.value = true
            try {
                val (_, out) = container.termuxBridge.execPersistent(command, timeoutSeconds = 90)
                _termuxOutput.value = "$ $command\n$out"
            } finally {
                _isRunningTermux.value = false
            }
        }
    }

    fun resetTermuxSession() {
        container.termuxBridge.resetSession()
        _termuxOutput.value = "تمت إعادة تعيين جلسة Termux إلى المسار الرئيسي (~) ✓"
    }

    fun installTermuxSuite(suite: String) {
        if (_isInstallingTermuxSuite.value) return
        viewModelScope.launch {
            _isInstallingTermuxSuite.value = true
            _termuxOutput.value = "جاري تثبيت حزمة ($suite) داخل Termux... قد يستغرق ذلك بضع دقائق."
            try {
                val (ok, out) = container.termuxBridge.installSuite(suite)
                _termuxOutput.value = out
                _toastMessage.value = if (ok) "اكتمل تثبيت حزمة Termux ($suite) ✓" else "انتهى تثبيت ($suite) مع تنبيهات — راجع المخرجات."
                val (_, report) = container.termuxBridge.getStatusAndToolsReport()
                _termuxStatusReport.value = report
            } finally {
                _isInstallingTermuxSuite.value = false
            }
        }
    }

    fun openTermuxApp() {
        val ok = container.termuxBridge.openTermuxApp()
        if (!ok) _toastMessage.value = "تطبيق Termux غير مثبت على الهاتف."
    }

    fun copyTermuxEnableCommand() {
        FileUtils.copyToClipboard(
            getApplication(),
            "Termux External Apps",
            TermuxBridgeManager.ALLOW_EXTERNAL_APPS_CMD
        )
        _toastMessage.value = "تم نسخ أمر التفعيل — الصقه وشغّله مرة واحدة داخل تطبيق Termux."
    }

    fun refreshGoogleAccountSession() {
        _googleAccountLoggedIn.value = container.googleSearcher.hasGoogleSessionCookies()
    }

    fun refreshWorkspaceFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            _workspaceFiles.value = container.terminalExecutor.listWorkspaceFiles()
        }
    }

    fun inspectToolchain() {
        viewModelScope.launch {
            val (_, report) = container.workspaceTools.setupAndInspectToolchain("inspect")
            _toolchainReport.value = report
        }
    }

    fun installToolchainAsset(action: String) {
        if (_isInstallingTool.value) return
        viewModelScope.launch {
            _isInstallingTool.value = true
            try {
                val (ok, msg) = container.workspaceTools.setupAndInspectToolchain(action)
                _toastMessage.value = msg
                val (_, report) = container.workspaceTools.setupAndInspectToolchain("inspect")
                _toolchainReport.value = report
                if (!ok && msg.isBlank()) _toastMessage.value = "تعذر إكمال التثبيت."
            } finally {
                _isInstallingTool.value = false
            }
        }
    }

    fun clearActiveTaskPlan() {
        val botId = activeBot.value?.id ?: return
        viewModelScope.launch {
            container.memoryAndTaskEngine.handleTaskTracker("clear", botId)
            _toastMessage.value = "تم مسح خطة العمل الحالية."
        }
    }

    fun resetTerminalSession() {
        container.terminalExecutor.resetShellSession()
        _terminalOutput.value = "تمت إعادة تعيين الجلسة إلى جذر workspace ✓"
    }

    fun runQuickTerminalCommand(command: String) {
        if (command.isBlank() || _isRunningTerminal.value) return
        viewModelScope.launch {
            _isRunningTerminal.value = true
            try {
                val res = container.terminalExecutor.runShellCommand(command, 25)
                _terminalOutput.value = buildString {
                    append("$ $command\n")
                    append("CWD: ${container.terminalExecutor.getCurrentWorkingDirPath()} | ExitCode: ${res.exitCode}\n")
                    if (res.stdout.isNotBlank()) append("${res.stdout}\n")
                    if (res.stderr.isNotBlank()) append("ERR: ${res.stderr}")
                }.trim()
                refreshWorkspaceFiles()
            } finally {
                _isRunningTerminal.value = false
            }
        }
    }

    fun deleteWorkspaceFile(file: File) {
        viewModelScope.launch(Dispatchers.IO) {
            file.delete()
            refreshWorkspaceFiles()
        }
    }

    fun exportCodeBlockAsFile(language: String, code: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val ext = when (language.lowercase()) {
                "html", "htm" -> "html"
                "svg" -> "svg"
                "js", "javascript" -> "js"
                "ts", "typescript" -> "ts"
                "py", "python" -> "py"
                "kt", "kotlin" -> "kt"
                "json" -> "json"
                "css" -> "css"
                "sh", "bash" -> "sh"
                "xml" -> "xml"
                "sql" -> "sql"
                else -> "txt"
            }
            val fileName = "monolith_code_${System.currentTimeMillis()}.$ext"
            val tempFile = File(FileUtils.attachmentsDir(getApplication()), fileName)
            tempFile.writeText(code)
            val ok = FileUtils.saveToDeviceDownloadsOrGallery(
                getApplication(),
                tempFile.absolutePath,
                fileName,
                FileUtils.guessMimeType(fileName)
            )
            _toastMessage.value = if (ok) {
                "تم حفظ الملف في التنزيلات: Download/MonolithBot/$fileName"
            } else {
                "تعذر الحفظ في مجلد التنزيلات."
            }
        }
    }

    private fun isAccessibilitySettingsEnabled(): Boolean {
        val ctx = getApplication<Application>()
        val expected = ComponentName(ctx, BotAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    fun clearToast() {
        _toastMessage.value = null
    }

    fun showToast(msg: String) {
        _toastMessage.value = msg
    }

    fun saveCustomRelayUrl(url: String) {
        container.geminiClient.setCustomRelayUrl(url)
        _customRelayUrl.value = container.geminiClient.getCustomRelayUrl()
        _toastMessage.value = if (url.isBlank()) "تم الرجوع للاتصال المباشر المسرّع." else "تم حفظ عنوان الوسيط المسرّع."
    }

    fun selectBot(botId: String) {
        _selectedBotId.value = botId
    }

    fun saveBot(
        existingId: String?,
        name: String,
        description: String,
        systemPrompt: String,
        modelId: String,
        thinkingLevel: ThinkingLevelOption,
        thinkingBudget: Int,
        includeThoughts: Boolean,
        temperature: Float?,
        contextTokenLimit: Int,
        webSearchEnabled: Boolean,
        phoneControlEnabled: Boolean,
        codingToolsEnabled: Boolean = true,
        liveVisionEnabled: Boolean,
        voiceRepliesEnabled: Boolean
    ) {
        viewModelScope.launch {
            val cleanName = name.trim().ifEmpty { "بوت جديد" }
            val cleanModel = modelId.trim().removePrefix("models/").ifEmpty { "gemini-3.8-flash" }
            val modelEntity = db.geminiModelDao().getById(cleanModel)
            val spec = ModelCapabilityResolver.resolveThinkingSpec(cleanModel, modelEntity?.supportsThinking)

            val botId = existingId ?: UUID.randomUUID().toString()
            val old = existingId?.let { db.botDao().getById(it) }
            val now = System.currentTimeMillis()

            val entity = BotEntity(
                id = botId,
                name = cleanName,
                description = description.trim(),
                systemPrompt = systemPrompt.trim().ifEmpty {
                    "أنت مساعد ذكي محترف تعمل على هاتف أندرويد باللغة العربية."
                },
                modelId = cleanModel,
                thinkingSupportType = spec.type.name,
                thinkingLevel = thinkingLevel.apiValue,
                thinkingBudget = thinkingBudget,
                includeThoughts = includeThoughts,
                temperature = temperature,
                contextTokenLimit = contextTokenLimit.coerceIn(8192, 2_000_000),
                webSearchEnabled = webSearchEnabled,
                phoneControlEnabled = phoneControlEnabled,
                codingToolsEnabled = codingToolsEnabled,
                liveVisionEnabled = liveVisionEnabled,
                voiceRepliesEnabled = voiceRepliesEnabled,
                createdAt = old?.createdAt ?: now,
                updatedAt = now
            )
            db.botDao().upsert(entity)
            _selectedBotId.value = botId
            _toastMessage.value = if (existingId == null) "تم إنشاء البوت: $cleanName" else "تم تحديث البوت: $cleanName"
        }
    }

    fun deleteBot(botId: String) {
        viewModelScope.launch {
            db.botDao().deleteById(botId)
            if (db.botDao().getBotCount() == 0) {
                container.ensureDefaults()
            } else if (_selectedBotId.value == botId) {
                val remaining = bots.value.firstOrNull { it.id != botId }
                _selectedBotId.value = remaining?.id
            }
            _toastMessage.value = "تم حذف البوت وسجله."
        }
    }

    fun toggleLiveVision() {
        val bot = activeBot.value ?: return
        viewModelScope.launch {
            val next = !bot.liveVisionEnabled
            db.botDao().upsert(bot.copy(liveVisionEnabled = next, updatedAt = System.currentTimeMillis()))
            container.agentEngine.setLiveVisionEnabled(next)
            _toastMessage.value = if (next) "تم تفعيل الرؤية اللحظية للشاشة" else "تم إيقاف الرؤية اللحظية"
        }
    }

    fun toggleFloatingHud() {
        val ctx = getApplication<Application>()
        if (!Settings.canDrawOverlays(ctx)) {
            _toastMessage.value = "يرجى تفعيل صلاحية الظهور فوق التطبيقات أولاً."
            return
        }
        val botId = activeBot.value?.id ?: "default-monolith-agent"
        if (FloatingHudService.isRunning.value) {
            FloatingHudService.stop(ctx)
        } else {
            FloatingHudService.start(ctx, botId)
        }
    }

    fun sendMessage(text: String, attachScreen: Boolean = false) {
        val bot = activeBot.value ?: return
        val currentAtts = _pendingAttachments.value
        if (currentAtts.any { it.isPreparing }) {
            _toastMessage.value = "يرجى الانتظار لحظة حتى يكتمل تجهيز الملف/الصورة..."
            return
        }
        _pendingAttachments.value = emptyList()
        container.agentEngine.sendUserPrompt(
            botId = bot.id,
            userText = text,
            pendingAttachments = currentAtts,
            attachCurrentScreenSnapshot = attachScreen
        )
    }

    fun retryMessage(message: ChatMessageEntity) {
        val bot = activeBot.value ?: return
        container.agentEngine.retryMessage(bot.id, message)
    }

    fun resumeInterruptedTask() {
        val botId = container.agentEngine.state.value.resumeBotId ?: activeBot.value?.id ?: return
        container.agentEngine.resumeInterruptedTask(botId)
    }

    fun toggleDirectVoiceTalk() {
        val bot = activeBot.value ?: return
        if (isListening.value) {
            container.voiceManager.stopListening()
        } else {
            container.agentEngine.startDirectVoiceCommand(bot.id)
        }
    }

    fun stopAgentOrSpeech() {
        container.agentEngine.cancelCurrentRun()
    }

    fun speakMessage(text: String) {
        if (isSpeaking.value) container.voiceManager.stopSpeaking() else container.voiceManager.speak(text)
    }

    fun copyMessage(message: ChatMessageEntity) {
        FileUtils.copyToClipboard(getApplication(), "Monolith Message", message.text)
        _toastMessage.value = "تم نسخ الرسالة."
    }

    fun deleteMessage(messageId: String) {
        viewModelScope.launch {
            db.chatMessageDao().deleteById(messageId)
            _toastMessage.value = "تم حذف الرسالة."
        }
    }

    fun clearBotChatHistory() {
        val bot = activeBot.value ?: return
        viewModelScope.launch {
            db.chatMessageDao().clearBotHistory(bot.id)
            _toastMessage.value = "تم مسح سجل المحادثة."
        }
    }

    fun addAttachmentFromUri(uri: Uri) {
        val ctx = getApplication<Application>()
        val tempId = UUID.randomUUID().toString()
        val displayName = FileUtils.queryDisplayName(ctx, uri) ?: "جاري التحميل..."
        val mime = FileUtils.guessMimeType(displayName).let { guessed ->
            val sys = ctx.contentResolver.getType(uri)
            if (sys.isNullOrBlank() || sys == "application/octet-stream") guessed else sys
        }

        val placeholder = PendingAttachment(
            id = tempId,
            localPath = "",
            displayName = displayName,
            mimeType = mime,
            sizeBytes = 0L,
            isImage = mime.startsWith("image/") && !mime.contains("svg"),
            isPreparing = true
        )
        _pendingAttachments.value = _pendingAttachments.value + placeholder

        viewModelScope.launch(Dispatchers.IO) {
            val ready = FileUtils.copyUriToInternalAttachment(ctx, uri, forcedId = tempId)
            if (ready != null) {
                _pendingAttachments.value = _pendingAttachments.value.map {
                    if (it.id == tempId) ready else it
                }
            } else {
                _pendingAttachments.value = _pendingAttachments.value.filterNot { it.id == tempId }
                _toastMessage.value = "تعذر قراءة الملف المحدد."
            }
        }
    }

    fun addCameraCapturedFile(file: File) {
        val tempId = UUID.randomUUID().toString()
        val placeholder = PendingAttachment(
            id = tempId,
            localPath = "",
            displayName = file.name,
            mimeType = "image/jpeg",
            sizeBytes = 0L,
            isImage = true,
            isPreparing = true
        )
        _pendingAttachments.value = _pendingAttachments.value + placeholder

        viewModelScope.launch(Dispatchers.IO) {
            if (file.exists() && file.length() > 0) {
                val uri = Uri.fromFile(file)
                val ready = FileUtils.copyUriToInternalAttachment(getApplication(), uri, forcedId = tempId)
                if (ready != null) {
                    _pendingAttachments.value = _pendingAttachments.value.map {
                        if (it.id == tempId) ready else it
                    }
                    return@launch
                }
            }
            _pendingAttachments.value = _pendingAttachments.value.filterNot { it.id == tempId }
        }
    }

    fun removePendingAttachment(id: String) {
        _pendingAttachments.value = _pendingAttachments.value.filterNot { it.id == id }
    }

    fun importBulkKeys(rawText: String) {
        viewModelScope.launch {
            val res = container.keyManager.importBulkKeys(rawText)
            _toastMessage.value = if (res.totalParsed == 0) {
                "لم يتم العثور على مفاتيح صالحة في النص."
            } else {
                "تم استيراد ${res.addedNew} مفتاح جديد (تخطي ${res.skippedDuplicates} مكرر)."
            }
        }
    }

    fun importKeysFromFileUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val text = getApplication<Application>().contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                val res = container.keyManager.importBulkKeys(text)
                _toastMessage.value = "تم استيراد ${res.addedNew} مفتاح من الملف (الإجمالي المكتشف: ${res.totalParsed})."
            } catch (_: Exception) {
                _toastMessage.value = "تعذر قراءة ملف المفاتيح."
            }
        }
    }

    fun testAllKeys() {
        if (_isTestingKeys.value) return
        viewModelScope.launch {
            _isTestingKeys.value = true
            try {
                val keys = container.keyManager.getAllKeysOnce()
                val sem = Semaphore(10)
                val validCount = coroutineScope {
                    keys.map { key ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                container.geminiClient.testSingleKey(key)
                            }
                        }
                    }.awaitAll().count { it }
                }
                _toastMessage.value = "نتيجة الفحص: $validCount من أصل ${keys.size} مفتاح يعمل بكفاءة."
            } finally {
                _isTestingKeys.value = false
            }
        }
    }

    fun resetKeyCooldowns() {
        viewModelScope.launch {
            container.keyManager.resetAllCooldowns()
            _toastMessage.value = "تم تصفير استراحة جميع المفاتيح الصالحة."
        }
    }

    fun deleteKey(id: Long) {
        viewModelScope.launch { container.keyManager.deleteKey(id) }
    }

    fun deleteInvalidKeys() {
        viewModelScope.launch {
            container.keyManager.deleteInvalidKeys()
            _toastMessage.value = "تم حذف المفاتيح التالفة."
        }
    }

    fun deleteAllKeys() {
        viewModelScope.launch {
            container.keyManager.deleteAllKeys()
            _toastMessage.value = "تم مسح جميع المفاتيح."
        }
    }

    fun fetchAvailableModels() {
        if (_isFetchingModels.value) return
        viewModelScope.launch {
            _isFetchingModels.value = true
            try {
                val res = container.geminiClient.fetchAvailableModels()
                res.fold(
                    onSuccess = { list ->
                        _toastMessage.value = "تم استجلاب ${list.size} نموذج حقيقي متوفر من Gemini."
                    },
                    onFailure = { err ->
                        _toastMessage.value = err.message ?: "فشل استجلاب النماذج."
                    }
                )
            } finally {
                _isFetchingModels.value = false
            }
        }
    }
}
