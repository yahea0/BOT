package com.yahea.bot.automation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

class SkydiveOverlayController(
    private val context: Context,
    private val onToggleMic: () -> Unit,
    private val onToggleSpeaker: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onSteerSubmit: (String) -> Unit,
    private val onStop: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager: WindowManager?
        get() = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

    private var cursorView: SkydiveCursorView? = null
    private var panelRoot: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null

    private var modeBadgeTv: TextView? = null
    private var statusTv: TextView? = null
    private var transcriptTv: TextView? = null
    private var micBtn: TextView? = null
    private var speakerBtn: TextView? = null
    private var pauseBtn: TextView? = null
    private var steerBox: LinearLayout? = null
    private var steerInput: EditText? = null
    private var dotView: View? = null

    private var isShowing = false
    private var isSteerExpanded = false

    fun show() {
        mainHandler.post {
            if (isShowing || !Settings.canDrawOverlays(context)) return@post
            val wm = windowManager ?: return@post
            isShowing = true

            // 1) طبقة المؤشر والتأثير البصري (تمرر اللمسات 100% للتطبيقات بالأسفل)
            runCatching {
                val cView = SkydiveCursorView(context)
                val cParams = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                cView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                wm.addView(cView, cParams)
                cursorView = cView
            }

            // 2) شريط Skydive العائم أعلى الشاشة للتحكم والتوجيه اللحظي
            runCatching {
                val root = buildControlPanel()
                val pParams = WindowManager.LayoutParams(
                    (context.resources.displayMetrics.widthPixels * 0.92f).toInt().coerceAtMost(dp(420)),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    x = 0
                    y = dp(38)
                    softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                }
                root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                wm.addView(root, pParams)
                panelRoot = root
                panelParams = pParams
            }
        }
    }

    fun hide() {
        mainHandler.post {
            isShowing = false
            isSteerExpanded = false
            val wm = windowManager
            hideSoftKeyboard()
            cursorView?.let { v -> runCatching { wm?.removeView(v) } }
            panelRoot?.let { v -> runCatching { wm?.removeView(v) } }
            cursorView = null
            panelRoot = null
            panelParams = null
            steerBox = null
            steerInput = null
        }
    }

    fun updateState(
        modeBadge: String,
        status: String,
        transcript: String,
        micMuted: Boolean,
        speakerMuted: Boolean,
        paused: Boolean,
        activePulse: Boolean
    ) {
        mainHandler.post {
            if (!isShowing) return@post
            modeBadgeTv?.text = modeBadge
            statusTv?.text = status
            if (transcript.isNotBlank()) {
                transcriptTv?.visibility = View.VISIBLE
                transcriptTv?.text = transcript
            } else {
                transcriptTv?.visibility = View.GONE
            }
            dotView?.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(
                    when {
                        paused -> Color.parseColor("#FBBF24")
                        activePulse -> Color.parseColor("#7CE8FF")
                        else -> Color.parseColor("#4ADE80")
                    }
                )
            }
            micBtn?.text = if (micMuted) "🔇 مايك" else "🎙 مايك"
            micBtn?.background = chipBg(if (micMuted) Color.argb(65, 248, 113, 113) else Color.argb(46, 124, 232, 255))

            speakerBtn?.text = if (speakerMuted) "🔕 صامت" else "🔊 صوت"
            speakerBtn?.background = chipBg(if (speakerMuted) Color.argb(55, 255, 255, 255) else Color.argb(38, 255, 255, 255))

            pauseBtn?.text = if (paused) "▶ متابعة" else "⏸ تحكمي"
            pauseBtn?.background = chipBg(if (paused) Color.WHITE else Color.argb(38, 255, 255, 255))
            pauseBtn?.setTextColor(if (paused) Color.BLACK else Color.WHITE)
        }
    }

    fun showTap(x: Float, y: Float, label: String, isReflexWatcher: Boolean = false) {
        mainHandler.post {
            cursorView?.triggerTap(x, y, label, isReflexWatcher)
        }
    }

    fun showSwipe(sx: Float, sy: Float, ex: Float, ey: Float, label: String) {
        mainHandler.post {
            cursorView?.triggerSwipe(sx, sy, ex, ey, label)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildControlPanel(): LinearLayout {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.argb(232, 10, 12, 16))
                setStroke(dp(1), Color.argb(120, 124, 232, 255))
                cornerRadius = dpF(20f)
            }
            elevation = dpF(16f)
        }

        // الصف العلوي (قابل للسحب)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginEnd = dp(7)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#7CE8FF"))
            }
        }
        dotView = dot

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleTv = TextView(context).apply {
            text = "⚡ Skydive"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
        }

        val badge = TextView(context).apply {
            text = "LIVE"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(5), dp(1), dp(5), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#7CE8FF"))
                cornerRadius = dpF(6f)
            }
        }
        modeBadgeTv = badge

        topLine.addView(titleTv)
        topLine.addView(badge)

        val status = TextView(context).apply {
            text = "جاري تشغيل البث الحي..."
            setTextColor(Color.argb(215, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusTv = status

        titleCol.addView(topLine)
        titleCol.addView(status)

        val closeTv = TextView(context).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            setOnClickListener { onStop() }
        }

        header.addView(dot)
        header.addView(titleCol)
        header.addView(closeTv)

        var startX = 0
        var startY = 0
        var rawStartX = 0f
        var rawStartY = 0f
        header.setOnTouchListener { _, event ->
            val pp = panelParams ?: return@setOnTouchListener false
            val wm = windowManager ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = pp.x
                    startY = pp.y
                    rawStartX = event.rawX
                    rawStartY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - rawStartX).toInt()
                    val dy = (event.rawY - rawStartY).toInt()
                    if (abs(dx) > 4 || abs(dy) > 4) {
                        pp.x = startX + dx
                        pp.y = (startY + dy).coerceAtLeast(dp(12))
                        runCatching { wm.updateViewLayout(root, pp) }
                    }
                    true
                }
                else -> false
            }
        }

        val transcript = TextView(context).apply {
            visibility = View.GONE
            setTextColor(Color.argb(200, 124, 232, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.START
            setPadding(0, dp(4), 0, dp(2))
        }
        transcriptTv = transcript

        // صف الأزرار السريعة
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7) }
        }

        val mic = makeChip("🎙 مايك", Color.argb(46, 124, 232, 255)) { onToggleMic() }
        val spk = makeChip("🔊 صوت", Color.argb(38, 255, 255, 255)) { onToggleSpeaker() }
        val pause = makeChip("⏸ تحكمي", Color.argb(38, 255, 255, 255)) { onTogglePause() }
        val steer = makeChip("✎ توجيه", Color.argb(45, 255, 255, 255)) { toggleSteerInput() }

        micBtn = mic
        speakerBtn = spk
        pauseBtn = pause

        listOf(mic, spk, pause, steer).forEachIndexed { idx, v ->
            v.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx < 3) marginEnd = dp(5)
            }
            actionsRow.addView(v)
        }

        // صندوق التوجيه الكتابي السريع لتعديل الخطة في منتصف التنفيذ
        val sBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(7) }
        }

        val edit = EditText(context).apply {
            hint = "غيّر الخطة الآن (مثال: لا تضغط هنا، افتح...) "
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(145, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 2
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = chipBg(Color.argb(40, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitSteerText()
                    true
                } else false
            }
        }
        steerInput = edit

        val sendChip = TextView(context).apply {
            text = "إرسال ⚡"
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#7CE8FF"))
                cornerRadius = dpF(11f)
            }
            setOnClickListener { submitSteerText() }
        }

        sBox.addView(edit)
        sBox.addView(sendChip)
        steerBox = sBox

        root.addView(header)
        root.addView(transcript)
        root.addView(actionsRow)
        root.addView(sBox)
        return root
    }

    private fun toggleSteerInput() {
        isSteerExpanded = !isSteerExpanded
        steerBox?.visibility = if (isSteerExpanded) View.VISIBLE else View.GONE
        val pp = panelParams ?: return
        val root = panelRoot ?: return
        val wm = windowManager ?: return

        if (isSteerExpanded) {
            pp.flags = pp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            runCatching { wm.updateViewLayout(root, pp) }
            steerInput?.postDelayed({
                steerInput?.requestFocus()
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(steerInput, InputMethodManager.SHOW_IMPLICIT)
            }, 80L)
        } else {
            hideSoftKeyboard()
            pp.flags = pp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            runCatching { wm.updateViewLayout(root, pp) }
        }
    }

    private fun submitSteerText() {
        val text = steerInput?.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            steerInput?.setText("")
            onSteerSubmit(text)
        }
        if (isSteerExpanded) {
            toggleSteerInput()
        }
    }

    private fun hideSoftKeyboard() {
        val edit = steerInput ?: return
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(edit.windowToken, 0)
    }

    private fun makeChip(label: String, bgColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(6), dp(4), dp(6))
            background = chipBg(bgColor)
            setOnClickListener { onClick() }
        }
    }

    private fun chipBg(fillColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            setStroke(dp(1), Color.argb(72, 255, 255, 255))
            cornerRadius = dpF(11f)
        }
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics
    ).toInt()

    private fun dpF(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        context.resources.displayMetrics
    )

    private class SkydiveCursorView(context: Context) : View(context) {
        private var startX = -100f
        private var startY = -100f
        private var targetX = -100f
        private var targetY = -100f
        private var moveStartMs = 0L

        private var rippleX = -100f
        private var rippleY = -100f
        private var rippleStartMs = 0L
        private var rippleIsReflex = false

        private var swipeSx = 0f
        private var swipeSy = 0f
        private var swipeEx = 0f
        private var swipeEy = 0f
        private var swipeStartMs = 0L

        private var activeLabel = ""
        private var lastActivityMs = 0L

        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpLocal(2.5f)
        }
        private val swipePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dpLocal(4f)
            strokeCap = Paint.Cap.ROUND
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = dpLocal(11f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        private fun dpLocal(v: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
        )

        fun triggerTap(x: Float, y: Float, label: String, isReflex: Boolean) {
            val now = SystemClock.uptimeMillis()
            if (targetX < 0f) {
                startX = x
                startY = y
            } else {
                startX = currentX(now)
                startY = currentY(now)
            }
            targetX = x
            targetY = y
            moveStartMs = now
            rippleX = x
            rippleY = y
            rippleStartMs = now
            rippleIsReflex = isReflex
            activeLabel = label.take(28)
            lastActivityMs = now
            invalidate()
        }

        fun triggerSwipe(sx: Float, sy: Float, ex: Float, ey: Float, label: String) {
            val now = SystemClock.uptimeMillis()
            swipeSx = sx
            swipeSy = sy
            swipeEx = ex
            swipeEy = ey
            swipeStartMs = now
            startX = sx
            startY = sy
            targetX = ex
            targetY = ey
            moveStartMs = now
            activeLabel = label.take(28)
            lastActivityMs = now
            invalidate()
        }

        private fun currentX(now: Long): Float {
            val t = ((now - moveStartMs).toFloat() / 130f).coerceIn(0f, 1f)
            val e = 1f - (1f - t) * (1f - t)
            return startX + (targetX - startX) * e
        }

        private fun currentY(now: Long): Float {
            val t = ((now - moveStartMs).toFloat() / 130f).coerceIn(0f, 1f)
            val e = 1f - (1f - t) * (1f - t)
            return startY + (targetY - startY) * e
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val now = SystemClock.uptimeMillis()
            val idleMs = now - lastActivityMs
            if (lastActivityMs == 0L || idleMs > 1600L) return

            val masterAlpha = if (idleMs > 1100L) {
                ((1600L - idleMs) / 500f).coerceIn(0f, 1f)
            } else 1f

            val accent = if (rippleIsReflex) Color.parseColor("#4ADE80") else Color.parseColor("#7CE8FF")
            var keepAnimating = idleMs <= 1600L

            // مسار السحب
            val swipeAge = now - swipeStartMs
            if (swipeStartMs > 0L && swipeAge < 420L) {
                val frac = 1f - (swipeAge / 420f)
                swipePaint.color = Color.argb((frac * 210).toInt(), 124, 232, 255)
                canvas.drawLine(swipeSx, swipeSy, swipeEx, swipeEy, swipePaint)
                keepAnimating = true
            }

            // موجة الضغط
            val rippleAge = now - rippleStartMs
            if (rippleStartMs > 0L && rippleAge < 380L) {
                val frac = (rippleAge / 380f).coerceIn(0f, 1f)
                val r = dpLocal(9f + 30f * frac)
                ringPaint.color = accent
                ringPaint.alpha = ((1f - frac) * 235).toInt()
                canvas.drawCircle(rippleX, rippleY, r, ringPaint)
                keepAnimating = true
            }

            // المؤشر الحي
            val cx = currentX(now)
            val cy = currentY(now)
            dotPaint.color = accent
            dotPaint.alpha = (masterAlpha * 235).toInt()
            canvas.drawCircle(cx, cy, dpLocal(7f), dotPaint)
            ringPaint.color = Color.WHITE
            ringPaint.alpha = (masterAlpha * 255).toInt()
            canvas.drawCircle(cx, cy, dpLocal(9.5f), ringPaint)

            // شارة الإجراء
            if (activeLabel.isNotBlank()) {
                val textW = textPaint.measureText(activeLabel)
                val padH = dpLocal(8f)
                val pillW = textW + padH * 2
                val pillH = dpLocal(20f)
                val px = (cx - pillW / 2f).coerceIn(dpLocal(8f), width - pillW - dpLocal(8f))
                val py = (cy - dpLocal(32f)).let { if (it < dpLocal(8f)) cy + dpLocal(16f) else it }
                pillPaint.color = accent
                pillPaint.alpha = (masterAlpha * 240).toInt()
                textPaint.alpha = (masterAlpha * 255).toInt()
                canvas.drawRoundRect(RectF(px, py, px + pillW, py + pillH), dpLocal(10f), dpLocal(10f), pillPaint)
                val fm = textPaint.fontMetrics
                val textY = py + pillH / 2f - (fm.ascent + fm.descent) / 2f
                canvas.drawText(activeLabel, px + pillW / 2f, textY, textPaint)
            }

            if (keepAnimating) {
                postInvalidateOnAnimation()
            }
        }
    }
}
