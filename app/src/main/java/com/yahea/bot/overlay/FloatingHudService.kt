package com.yahea.bot.overlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

class FloatingHudService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private var rootContainer: LinearLayout? = null
    private var collapsedPill: LinearLayout? = null
    private var expandedPanel: LinearLayout? = null
    private var statusTextView: TextView? = null
    private var pillLabelView: TextView? = null
    private var liveVisionBtn: TextView? = null
    private var skydiveBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var activeBotId: String = "default-monolith-agent"
    private var isExpanded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }

        createOverlayViews()
        observeEngineState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val passedBotId = intent?.getStringExtra(EXTRA_BOT_ID)
        if (!passedBotId.isNullOrBlank()) {
            activeBotId = passedBotId
        }
        return START_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlayViews() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(220)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = createGlassDrawable(
                fillColor = Color.argb(220, 12, 12, 12),
                strokeColor = Color.argb(120, 255, 255, 255),
                radiusDp = 24f
            )
            elevation = dp(10).toFloat()
        }

        val dot = View(this).apply {
            val size = dp(9)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(8)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
        }

        val pillText = TextView(this).apply {
            text = "BOT"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        pillLabelView = pillText
        pill.addView(dot)
        pill.addView(pillText)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = createGlassDrawable(
                fillColor = Color.argb(232, 8, 8, 8),
                strokeColor = Color.argb(110, 255, 255, 255),
                radiusDp = 22f
            )
            elevation = dp(14).toFloat()
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "Monolith HUD"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val collapseBtn = createActionChip("تصغير", highlight = false) {
            toggleExpanded(false)
        }
        headerRow.addView(titleTv)
        headerRow.addView(collapseBtn)

        val statusTv = TextView(this).apply {
            text = "متصل • جاهز"
            setTextColor(Color.argb(185, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(6), 0, dp(10))
        }
        statusTextView = statusTv

        val container = (application as BotApplication).container

        val launchSkydiveBtn = createActionChip("⚡ Skydive بث مباشر وتنفيذ فوري", highlight = true) {
            toggleExpanded(false)
            container.skydiveEngine.startSession(activeBotId)
        }
        skydiveBtn = launchSkydiveBtn

        val talkBtn = createActionChip("تحدث مباشر الآن", highlight = false) {
            container.agentEngine.startDirectVoiceCommand(activeBotId)
        }
        val seeScreenBtn = createActionChip("رؤية وتحليل الشاشة الآن", highlight = false) {
            container.agentEngine.analyzeCurrentScreenImmediately(activeBotId)
        }
        val liveBtn = createActionChip("رؤية لحظية: متوقفة", highlight = false) {
            val next = !container.agentEngine.state.value.liveVisionActive
            container.agentEngine.setLiveVisionEnabled(next)
        }
        liveVisionBtn = liveBtn

        val cancelBtn = createActionChip("إيقاف المهمة الجارية", highlight = false) {
            container.agentEngine.cancelCurrentRun()
        }.apply { visibility = View.GONE }
        stopBtn = cancelBtn

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val openAppBtn = createActionChip("فتح التطبيق", highlight = false) {
            val i = Intent(this@FloatingHudService, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(i)
            toggleExpanded(false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val closeHudBtn = createActionChip("إغلاق", highlight = false) {
            stopSelf()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bottomRow.addView(openAppBtn)
        bottomRow.addView(closeHudBtn)

        panel.addView(headerRow)
        panel.addView(statusTv)
        panel.addView(launchSkydiveBtn, verticalSpacingParams())
        panel.addView(talkBtn, verticalSpacingParams())
        panel.addView(seeScreenBtn, verticalSpacingParams())
        panel.addView(liveBtn, verticalSpacingParams())
        panel.addView(cancelBtn, verticalSpacingParams())
        panel.addView(bottomRow)

        root.addView(pill)
        root.addView(panel)

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        pill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) moved = true
                    params.x = initX + dx
                    params.y = initY + dy
                    windowManager.updateViewLayout(root, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) toggleExpanded(true)
                    true
                }
                else -> false
            }
        }

        rootContainer = root
        collapsedPill = pill
        expandedPanel = panel
        windowManager.addView(root, params)
    }

    private fun toggleExpanded(expand: Boolean) {
        isExpanded = expand
        collapsedPill?.visibility = if (expand) View.GONE else View.VISIBLE
        expandedPanel?.visibility = if (expand) View.VISIBLE else View.GONE
    }

    private fun observeEngineState() {
        val container = (application as BotApplication).container
        serviceScope.launch {
            container.agentEngine.state.collect { st ->
                statusTextView?.text = st.statusText
                if (!container.skydiveEngine.state.value.isActive) {
                    pillLabelView?.text = if (st.isRunning) "يعمل…" else if (st.liveVisionActive) "يرى ◉" else "BOT"
                }
                liveVisionBtn?.text = if (st.liveVisionActive) "رؤية لحظية: نشطة ◉" else "رؤية لحظية: متوقفة"
                stopBtn?.visibility = if (st.isRunning) View.VISIBLE else View.GONE
            }
        }
        serviceScope.launch {
            container.skydiveEngine.state.collect { sd ->
                skydiveBtn?.text = if (sd.isActive) "⏹ إيقاف Skydive المباشر" else "⚡ Skydive بث مباشر وتنفيذ فوري"
                if (sd.isActive) {
                    pillLabelView?.text = "⚡ LIVE"
                }
            }
        }
    }

    private fun createActionChip(label: String, highlight: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(if (highlight) Color.BLACK else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = createGlassDrawable(
                fillColor = if (highlight) Color.WHITE else Color.argb(38, 255, 255, 255),
                strokeColor = Color.argb(85, 255, 255, 255),
                radiusDp = 14f
            )
            setOnClickListener { onClick() }
        }
    }

    private fun verticalSpacingParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(8)
        }
    }

    private fun createGlassDrawable(fillColor: Int, strokeColor: Int, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                radiusDp,
                resources.displayMetrics
            )
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, BotApplication.CHANNEL_HUD)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Monolith BOT")
            .setContentText("النافذة الزجاجية العائمة نشطة للاستجابة السريعة")
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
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
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 4401
        const val EXTRA_BOT_ID = "extra_bot_id"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context, botId: String) {
            val intent = Intent(context, FloatingHudService::class.java).apply {
                putExtra(EXTRA_BOT_ID, botId)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingHudService::class.java))
        }
    }
}
