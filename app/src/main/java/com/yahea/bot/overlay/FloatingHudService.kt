package com.yahea.bot.overlay

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.yahea.bot.BotApplication
import com.yahea.bot.MainActivity
import com.yahea.bot.R
import com.yahea.bot.voice.VoicePhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs

class FloatingHudService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private var rootContainer: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var collapsedOrb: TextView? = null
    private var expandedCard: LinearLayout? = null
    private var statusLabel: TextView? = null
    private var voiceBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var isExpanded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        windowManager = getSystemService(WindowManager::class.java)
        startForegroundSafe()
        attachOverlayWindow()
        observeAgentAndVoice()
    }

    override fun onDestroy() {
        _isRunning.value = false
        serviceScope.cancel()
        rootContainer?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        rootContainer = null
        super.onDestroy()
    }

    private fun startForegroundSafe() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, BotApplication.CHANNEL_HUD)
            .setContentTitle("Monolith BOT")
            .setContentText("النافذة الزجاجية العائمة والتحكم المباشر نشطان")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun dp(value: Float): Int {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics).toInt()
    }

    private fun glassDrawable(radiusDp: Float, fillColor: Int, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            setStroke(dp(1f), strokeColor)
        }
    }

    private fun attachOverlayWindow() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(18f)
            y = dp(140f)
        }
        layoutParams = params

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // الكبسولة المصغرة الزجاجية السوداء والبيضاء
        val orb = TextView(this).apply {
            text = "◉"
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            background = glassDrawable(28f, Color.argb(215, 10, 10, 10), Color.argb(140, 255, 255, 255))
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
        }

        // البطاقة الزجاجية الموسّعة
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = glassDrawable(22f, Color.argb(228, 12, 12, 12), Color.argb(120, 255, 255, 255))
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        }

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTxt = TextView(this).apply {
            text = "MONOLITH • مباشر"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(0, 0, dp(12f), 0)
        }
        val collapseBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.argb(200, 255, 255, 255))
            textSize = 14f
            setPadding(dp(8f), dp(2f), dp(8f), dp(2f))
            setOnClickListener { toggleExpanded(false) }
        }
        titleRow.addView(titleTxt)
        titleRow.addView(collapseBtn)

        val statusTxt = TextView(this).apply {
            text = "جاهز فوق التطبيقات"
            setTextColor(Color.argb(190, 255, 255, 255))
            textSize = 11f
            setPadding(0, dp(6f), 0, dp(8f))
            maxWidth = dp(210f)
        }

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val vBtn = TextView(this).apply {
            text = "🎙 تحدّث"
            setTextColor(Color.BLACK)
            textSize = 12f
            background = glassDrawable(16f, Color.WHITE, Color.WHITE)
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            setOnClickListener { triggerVoiceFromOverlay() }
        }

        val sBtn = TextView(this).apply {
            text = "■ إيقاف"
            setTextColor(Color.WHITE)
            textSize = 12f
            visibility = View.GONE
            background = glassDrawable(16f, Color.argb(50, 255, 255, 255), Color.argb(140, 255, 255, 255))
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6f) }
            layoutParams = lp
            setOnClickListener {
                val container = (application as BotApplication).container
                container.agentEngine.stopCurrentTask()
                container.voiceManager.stopAllVoice()
            }
        }

        val openBtn = TextView(this).apply {
            text = "↗ فتح"
            setTextColor(Color.WHITE)
            textSize = 12f
            background = glassDrawable(16f, Color.argb(35, 255, 255, 255), Color.argb(110, 255, 255, 255))
            setPadding(dp(10f), dp(7f), dp(10f), dp(7f))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6f) }
            layoutParams = lp
            setOnClickListener {
                startActivity(
                    Intent(this@FloatingHudService, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                )
            }
        }

        actionsRow.addView(vBtn)
        actionsRow.addView(sBtn)
        actionsRow.addView(openBtn)

        card.addView(titleRow)
        card.addView(statusTxt)
        card.addView(actionsRow)

        root.addView(orb)
        root.addView(card)

        // دعم سحب الكبسولة بحرية على الشاشة
        var downX = 0f
        var downY = 0f
        var initialX = 0
        var initialY = 0
        var moved = false

        orb.setOnTouchListener { _, event ->
            val p = layoutParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    initialX = p.x
                    initialY = p.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    p.x = initialX + dx
                    p.y = initialY + dy
                    try {
                        windowManager.updateViewLayout(root, p)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleExpanded(true)
                    true
                }
                else -> false
            }
        }

        collapsedOrb = orb
        expandedCard = card
        statusLabel = statusTxt
        voiceBtn = vBtn
        stopBtn = sBtn
        rootContainer = root

        try {
            windowManager.addView(root, params)
        } catch (_: Exception) {
            stopSelf()
        }
    }

    private fun toggleExpanded(expand: Boolean) {
        isExpanded = expand
        collapsedOrb?.visibility = if (expand) View.GONE else View.VISIBLE
        expandedCard?.visibility = if (expand) View.VISIBLE else View.GONE
    }

    private fun triggerVoiceFromOverlay() {
        val container = (application as BotApplication).container
        val voice = container.voiceManager
        val agent = container.agentEngine
        if (voice.uiState.value.phase == VoicePhase.LISTENING || voice.uiState.value.handsFreeCallActive) {
            voice.stopAllVoice()
        } else {
            voice.startHandsFreeCall { transcript ->
                agent.submitUserMessage(
                    botId = agent.selectedBotId.value,
                    userText = transcript,
                    pendingAttachments = emptyList(),
                    fromVoice = true
                )
            }
        }
    }

    private fun observeAgentAndVoice() {
        val container = (application as BotApplication).container
        serviceScope.launch {
            combine(
                container.agentEngine.uiState,
                container.voiceManager.uiState
            ) { agent, voice ->
                agent to voice
            }.collect { (agent, voice) ->
                val busy = agent.isRunning || voice.phase != VoicePhase.IDLE
                stopBtn?.visibility = if (busy) View.VISIBLE else View.GONE

                collapsedOrb?.text = when {
                    voice.phase == VoicePhase.LISTENING -> "◉"
                    agent.isRunning -> "◈"
                    else -> "◇"
                }

                statusLabel?.text = when {
                    voice.phase == VoicePhase.LISTENING ->
                        voice.partialTranscript.ifBlank { "يستمع لصوتك الآن..." }
                    voice.phase == VoicePhase.SPEAKING -> "يتحدث الآن..."
                    agent.isRunning -> agent.statusText.ifBlank { "ينفذ المهمة..." }
                    else -> "جاهز للتحكم الفوري"
                }

                voiceBtn?.text = if (voice.handsFreeCallActive) "🎙 إنهاء" else "🎙 تحدّث"
            }
        }
    }

    companion object {
        private const val NOTIF_ID = 4401
        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, FloatingHudService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingHudService::class.java))
        }
    }
}
