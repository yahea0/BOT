package com.yahea.bot

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.yahea.bot.automation.AgentEngine
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.BotEntity
import com.yahea.bot.data.ThinkingLevelOption
import com.yahea.bot.data.ThinkingSupportType
import com.yahea.bot.network.GeminiApiClient
import com.yahea.bot.network.SmartKeyManager
import com.yahea.bot.voice.VoiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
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
        manager.createNotificationChannel(hudChannel)
    }

    companion object {
        const val CHANNEL_HUD = "monolith_hud_channel"
    }
}

class AppContainer(val app: Application) {
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = true
    }

    val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .callTimeout(210, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val database: BotDatabase by lazy { BotDatabase.getInstance(app) }
    val keyManager: SmartKeyManager by lazy { SmartKeyManager(database.apiKeyDao()) }
    val geminiClient: GeminiApiClient by lazy {
        GeminiApiClient(
            context = app,
            okHttp = okHttpClient,
            json = json,
            keyManager = keyManager,
            modelDao = database.geminiModelDao()
        )
    }
    val voiceManager: VoiceManager by lazy { VoiceManager(app) }
    val agentEngine: AgentEngine by lazy {
        AgentEngine(
            context = app,
            database = database,
            geminiClient = geminiClient,
            voiceManager = voiceManager,
            json = json
        )
    }

    fun ensureDefaults() {
        applicationScope.launch {
            val botDao = database.botDao()
            if (botDao.getBotCount() == 0) {
                val now = System.currentTimeMillis()
                botDao.upsert(
                    BotEntity(
                        id = "default-monolith-agent",
                        name = "Monolith AI • الوكيل الشامل",
                        description = "مساعد ذكي يتحكم بالهاتف بالكامل ويرى الشاشة لحظياً ويتصل بالإنترنت",
                        systemPrompt = """
                            أنت Monolith، مساعد ذكاء اصطناعي احترافي فائق الذكاء تعمل على هاتف Android 13 (Realme GT Master Edition).
                            لديك صلاحية كاملة لرؤية شاشة المستخدم والتحكم بالهاتف عبر الأدوات المتاحة لك مثل الإنسان تماماً، بالإضافة للبحث في الإنترنت وإرسال الصور والملفات للمستخدم.
                            تحدث باللغة العربية بوضوح واختصار عملي، وإذا طلب المستخدم تنفيذ مهمة على الهاتف فابدأ فوراً باستخدام الأدوات المناسبة ولا تكتفِ بالوصف النظري.
                            تأكد دائماً من رؤية الشاشة بعد أي نقرة أو فتح تطبيق للتحقق من نجاح الخطوة قبل متابعة الخطوة التالية.
                        """.trimIndent(),
                        modelId = "gemini-3.8-flash",
                        thinkingSupportType = ThinkingSupportType.LEVEL.name,
                        thinkingLevel = ThinkingLevelOption.MEDIUM.apiValue,
                        thinkingBudget = -1,
                        includeThoughts = true,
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
