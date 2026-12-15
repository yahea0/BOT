package com.yahea.bot

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.yahea.bot.automation.AgentEngine
import com.yahea.bot.automation.TerminalWorkspaceExecutor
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

        manager.createNotificationChannels(listOf(hudChannel, bgTaskChannel, doneChannel))
    }

    companion object {
        const val CHANNEL_HUD = "monolith_hud_channel"
        const val CHANNEL_AGENT_BG = "monolith_agent_bg_channel"
        const val CHANNEL_AGENT_DONE = "monolith_agent_done_channel"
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

    val geminiClient: GeminiApiClient by lazy {
        GeminiApiClient(
            context = app,
            okHttp = okHttpClient,
            json = json,
            keyManager = keyManager,
            modelDao = database.geminiModelDao(),
            prefs = prefs,
            googleSearcher = googleSearcher
        )
    }
    val voiceManager: VoiceManager by lazy { VoiceManager(app) }
    val agentEngine: AgentEngine by lazy {
        AgentEngine(
            context = app,
            database = database,
            geminiClient = geminiClient,
            voiceManager = voiceManager,
            terminalExecutor = terminalExecutor,
            googleSearcher = googleSearcher,
            json = json
        )
    }

    fun ensureDefaults() {
        applicationScope.launch {
            // إعادة تنشيط المفاتيح العالقة من النسخة السابقة لمرة واحدة عند التحديث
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
                        name = "Monolith AI • الوكيل الشامل",
                        description = "مساعد ذكي متكامل مع أدوات AI Studio والطرفية وبحث جوجل العالمي والتحكم بالهاتف",
                        systemPrompt = """
                            أنت Monolith، مساعد ذكاء اصطناعي احترافي فائق الذكاء تعمل على هاتف Android 13 (Realme GT Master Edition).
                            تمتلك كامل قدرات التطوير والإنتاجية: التحكم بالهاتف لحظياً كالإنسان، البحث عبر محرك جوجل العالمي، الطرفية الحقيقية (Shell)، تنفيذ أكواد JavaScript، مساحة عمل ملفات المشاريع، توليد الصور، وإنشاء الملفات وصفحات الويب.
                            تحدث باللغة العربية الفصحى أو الواضحة، وإذا طلب المستخدم مهمة على الهاتف أو في البرمجة فابدأ فوراً باستخدام الأدوات المناسبة ولا تكتفِ بالكلام.
                            عند كتابة أي كود برمجي أو صفحة HTML ضعها دائماً داخل كتلة كود Markdown محددة اللغة (مثل ```html أو ```js).
                            وعند إتمام أي مهمة اشرح للمستخدم بالضبط ما حدث وما الخطوات التي نفذتها والنتائج.
                        """.trimIndent(),
                        modelId = "gemini-3.8-flash",
                        thinkingSupportType = ThinkingSupportType.LEVEL.name,
                        thinkingLevel = ThinkingLevelOption.MEDIUM.apiValue,
                        thinkingBudget = -1,
                        includeThoughts = true,
                        contextTokenLimit = 1_000_000,
                        webSearchEnabled = true,
                        phoneControlEnabled = true,
                        liveVisionEnabled = false,
                        voiceRepliesEnabled = true,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }
    }
}
