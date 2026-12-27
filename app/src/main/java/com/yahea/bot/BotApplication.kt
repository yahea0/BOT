package com.yahea.bot

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.yahea.bot.automation.AgentEngine
import com.yahea.bot.automation.DevicePowerTools
import com.yahea.bot.automation.FileIngestionEngine
import com.yahea.bot.automation.MemoryAndTaskEngine
import com.yahea.bot.automation.ProactiveScheduler
import com.yahea.bot.automation.PyodidePythonEngine
import com.yahea.bot.automation.SkydiveLiveEngine
import com.yahea.bot.automation.TerminalWorkspaceExecutor
import com.yahea.bot.automation.TermuxBridgeManager
import com.yahea.bot.automation.WorkspaceToolExecutor
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ThinkingLevelOption
import com.yahea.bot.data.ThinkingSupportType
import com.yahea.bot.network.GeminiApiClient
import com.yahea.bot.network.GoogleWebViewSearcher
import com.yahea.bot.network.SmartKeyManager
import com.yahea.bot.voice.VoiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class BotApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        container = AppContainer(this)
        container.ensureDefaults()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)

        val hudChannel = NotificationChannel(
            CHANNEL_HUD,
            "المساعد العائم والرؤية اللحظية",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "يحافظ على عمل النافذة الزجاجية العائمة والرؤية اللحظية للشاشة"
            setShowBadge(false)
        }

        val bgTaskChannel = NotificationChannel(
            CHANNEL_AGENT_BG,
            "عمل المساعد في الخلفية",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "يحافظ على تنفيذ المهام الطويلة في الخلفية لساعات دون انقطاع"
            setShowBadge(false)
        }

        val doneChannel = NotificationChannel(
            CHANNEL_AGENT_DONE,
            "إشعارات جاهزية الرد واكتمال المهام",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "يرسل إشعاراً فورياً عندما ينهي المساعد المهمة ويكون الرد جاهزاً"
            enableVibration(true)
        }

        val proactiveChannel = NotificationChannel(
            CHANNEL_PROACTIVE,
            "الرسائل التلقائية والتنبيهات المجدولة",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "إشعارات المهام الدورية والرسائل التلقائية التي يرسلها المساعد من تلقاء نفسه"
            enableVibration(true)
        }

        manager.createNotificationChannels(listOf(hudChannel, bgTaskChannel, doneChannel, proactiveChannel))
    }

    companion object {
        const val CHANNEL_HUD = "monolith_hud_channel"
        const val CHANNEL_AGENT_BG = "monolith_agent_bg_channel"
        const val CHANNEL_AGENT_DONE = "monolith_agent_done_channel"
        const val CHANNEL_PROACTIVE = "monolith_proactive_channel"
    }
}

private class FastCachedDns : Dns {
    private data class CacheEntry(val addresses: List<InetAddress>, val expiresAtMs: Long)
    private val cache = ConcurrentHashMap<String, CacheEntry>()

    override fun lookup(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        val cached = cache[hostname]
        if (cached != null && cached.expiresAtMs > now) {
            return cached.addresses
        }
        val raw = Dns.SYSTEM.lookup(hostname)
        val sorted = raw.sortedByDescending { it is Inet4Address }
        cache[hostname] = CacheEntry(sorted, now + 180_000L)
        return sorted
    }
}

class AppContainer(val app: Application) {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val prefs = app.getSharedPreferences("monolith_prefs", Context.MODE_PRIVATE)

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = true
    }

    val okHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .dns(FastCachedDns())
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val database: BotDatabase by lazy { BotDatabase.getInstance(app) }
    val keyManager: SmartKeyManager by lazy { SmartKeyManager(database.apiKeyDao()) }
    val googleSearcher: GoogleWebViewSearcher by lazy { GoogleWebViewSearcher(app, json) }
    val terminalExecutor: TerminalWorkspaceExecutor by lazy { TerminalWorkspaceExecutor(app) }
    val termuxBridge: TermuxBridgeManager by lazy { TermuxBridgeManager(app) }
    val workspaceTools: WorkspaceToolExecutor by lazy { WorkspaceToolExecutor(app, json, okHttpClient) }
    val pyodideEngine: PyodidePythonEngine by lazy { PyodidePythonEngine(app, json) }
    val memoryAndTaskEngine: MemoryAndTaskEngine by lazy { MemoryAndTaskEngine(app, database, json) }
    val fileIngestionEngine: FileIngestionEngine by lazy { FileIngestionEngine(app, terminalExecutor.workspaceRoot) }
    val devicePowerTools: DevicePowerTools by lazy { DevicePowerTools(app, database) }
    val proactiveScheduler: ProactiveScheduler by lazy { ProactiveScheduler(app, database) }

    val geminiClient: GeminiApiClient by lazy {
        GeminiApiClient(
            context = app,
            okHttp = okHttpClient,
            json = json,
            keyManager = keyManager,
            modelDao = database.geminiModelDao(),
            prefs = prefs,
            googleSearcher = googleSearcher,
            fileIngestionEngine = fileIngestionEngine,
            chatMessageDao = database.chatMessageDao()
        )
    }
    val voiceManager: VoiceManager by lazy { VoiceManager(app) }
    val skydiveEngine: SkydiveLiveEngine by lazy {
        SkydiveLiveEngine(
            context = app,
            okHttp = okHttpClient,
            json = json,
            database = database,
            keyManager = keyManager,
            geminiClient = geminiClient,
            voiceManager = voiceManager
        )
    }
    val agentEngine: AgentEngine by lazy {
        AgentEngine(
            context = app,
            database = database,
            geminiClient = geminiClient,
            voiceManager = voiceManager,
            terminalExecutor = terminalExecutor,
            termuxBridge = termuxBridge,
            workspaceTools = workspaceTools,
            pyodideEngine = pyodideEngine,
            memoryAndTaskEngine = memoryAndTaskEngine,
            googleSearcher = googleSearcher,
            fileIngestionEngine = fileIngestionEngine,
            devicePowerTools = devicePowerTools,
            proactiveScheduler = proactiveScheduler,
            json = json
        )
    }

    fun ensureDefaults() {
        applicationScope.launch {
            if (prefs.getInt("key_health_fix_v3", 0) < 1) {
                keyManager.resetAllCooldowns()
                prefs.edit().putInt("key_health_fix_v3", 1).apply()
            }

            val botDao = database.botDao()
            if (botDao.getBotCount() == 0) {
                val now = System.currentTimeMillis()
                botDao.upsert(
                    BotEntity(
                        id = "default-monolith-agent",
                        name = "Monolith AI • الوكيل الهندسي الشامل",
                        description = "وكيل ذكي شامل مع جسر Termux، الرسومات والجداول، معالجة الملفات الضخمة وZIP، المجدول التلقائي، خزنة الذاكرة، والتحكم الكامل بالهاتف",
                        systemPrompt = """
                            أنت Monolith، وكيل هندسة برمجيات وذكاء اصطناعي احترافي تعمل على هاتف Android 13 (Realme GT Master Edition • arm64-v8a).
                            تمتلك ترسانة متكاملة: جسر Termux الكامل، Git، Python 3، TypeScript، esbuild، FFmpeg/OCR، بناء APK، أتمتة WebView، ADB، المجدول التلقائي للمهام الدورية، حالة الهاتف، معالجة جميع أنواع وأحجام الملفات تلقائياً، خزنة الذاكرة الدائمة مع الملفات والصور، الرسم المباشر للجداول والرسوم البيانية والأشكال الهندسية وMermaid وSVG، والتحكم الكامل بالهاتف.
                            تحدث باللغة العربية الواضحة، نفّذ المهام عملياً بالأدوات مباشرة، واختبر أكوادك قبل تسليمها.
                        """.trimIndent(),
                        modelId = "gemini-3.8-flash",
                        thinkingSupportType = ThinkingSupportType.LEVEL.name,
                        thinkingLevel = ThinkingLevelOption.MEDIUM.apiValue,
                        thinkingBudget = -1,
                        includeThoughts = true,
                        contextTokenLimit = 1_000_000,
                        webSearchEnabled = true,
                        phoneControlEnabled = true,
                        codingToolsEnabled = true,
                        liveVisionEnabled = false,
                        voiceRepliesEnabled = true,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }

            // إعادة مزامنة وتفعيل جميع المهام المجدولة عند فتح التطبيق
            runCatching { proactiveScheduler.rescheduleAllEnabledTasks() }
        }
    }
}
