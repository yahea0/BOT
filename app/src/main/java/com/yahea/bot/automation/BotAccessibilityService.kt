package com.yahea.bot.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class ScreenNodeInfo(
    val index: Int,
    val className: String,
    val text: String,
    val contentDesc: String,
    val viewId: String,
    val bounds: Rect,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean,
    val focused: Boolean
)

data class ScreenChangeSignal(
    val packageName: String,
    val eventType: Int,
    val timestampMs: Long
)

class BotAccessibilityService : AccessibilityService() {

    private var lastScreenshotTimestampMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        _instance.value = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotEmpty()) {
            _currentPackageName.value = pkg
            _screenSignals.tryEmit(
                ScreenChangeSignal(
                    packageName = pkg,
                    eventType = event.eventType,
                    timestampMs = System.currentTimeMillis()
                )
            )
        }
    }

    override fun onInterrupt() {
        // الخدمة تبقى نشطة عند المقاطعة
    }

    override fun onDestroy() {
        _instance.value = null
        _isConnected.value = false
        super.onDestroy()
    }

    fun getScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(WindowManager::class.java)
        val bounds = wm.currentWindowMetrics.bounds
        return bounds.width().coerceAtLeast(1080) to bounds.height().coerceAtLeast(2400)
    }

    fun resolveCoordinates(x: Float, y: Float, normalized1000: Boolean): Pair<Float, Float> {
        val (w, h) = getScreenDimensions()
        val px = if (normalized1000) (x.coerceIn(0f, 1000f) / 1000f) * w else x
        val py = if (normalized1000) (y.coerceIn(0f, 1000f) / 1000f) * h else y
        return px.coerceIn(1f, (w - 1).toFloat()) to py.coerceIn(1f, (h - 1).toFloat())
    }

    suspend fun tapAt(x: Float, y: Float, normalized1000: Boolean = false): Boolean {
        val (px, py) = resolveCoordinates(x, y, normalized1000)
        val path = Path().apply { moveTo(px, py) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        return performGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun doubleTapAt(x: Float, y: Float, normalized1000: Boolean = false): Boolean {
        val (px, py) = resolveCoordinates(x, y, normalized1000)
        val first = tapAt(px, py, normalized1000 = false)
        delay(95L)
        val second = tapAt(px, py, normalized1000 = false)
        return first && second
    }

    suspend fun longPressAt(
        x: Float,
        y: Float,
        durationMs: Long = 750L,
        normalized1000: Boolean = false
    ): Boolean {
        val (px, py) = resolveCoordinates(x, y, normalized1000)
        val safeDuration = durationMs.coerceIn(450L, 3500L)
        val path = Path().apply { moveTo(px, py) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        return performGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipePoints(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 380L,
        normalized1000: Boolean = false
    ): Boolean {
        val (sx, sy) = resolveCoordinates(startX, startY, normalized1000)
        val (ex, ey) = resolveCoordinates(endX, endY, normalized1000)
        val safeDuration = durationMs.coerceIn(120L, 2500L)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        return performGestureSuspend(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun scrollDirection(direction: String): Boolean {
        val (w, h) = getScreenDimensions()
        val cx = w * 0.5f
        val cy = h * 0.5f
        return when (direction.uppercase()) {
            "DOWN" -> swipePoints(cx, h * 0.76f, cx, h * 0.24f, 380L, false)
            "UP" -> swipePoints(cx, h * 0.28f, cx, h * 0.78f, 380L, false)
            "LEFT" -> swipePoints(w * 0.82f, cy, w * 0.18f, cy, 340L, false)
            "RIGHT" -> swipePoints(w * 0.18f, cy, w * 0.82f, cy, 340L, false)
            else -> swipePoints(cx, h * 0.75f, cx, h * 0.25f, 380L, false)
        }
    }

    suspend fun tapElementByQuery(query: String, matchIndex: Int = 0): Pair<Boolean, String> {
        val nodes = collectVisibleNodes()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return false to "النص المطلوب للنقر فارغ."

        val matches = nodes.filter { node ->
            node.text.lowercase().contains(q) ||
                node.contentDesc.lowercase().contains(q) ||
                node.viewId.lowercase().contains(q)
        }

        if (matches.isEmpty()) {
            return false to "لم يتم العثور على عنصر يطابق '$query' على الشاشة الحالية."
        }

        val target = matches.getOrElse(matchIndex.coerceAtLeast(0)) { matches.first() }
        val cx = target.bounds.centerX().toFloat()
        val cy = target.bounds.centerY().toFloat()
        val tapped = tapAt(cx, cy, normalized1000 = false)
        return tapped to "تم النقر على '${target.text.ifBlank { target.contentDesc.ifBlank { target.viewId } }}' عند ($cx, $cy)."
    }

    fun typeTextSmart(text: String, pressEnter: Boolean = false, clearFirst: Boolean = false): Pair<Boolean, String> {
        val roots = collectRootNodes()
        var targetNode: AccessibilityNodeInfo? = null

        for (root in roots) {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                targetNode = focused
                break
            }
        }

        if (targetNode == null) {
            targetNode = findFirstEditableNode(roots)
        }

        if (targetNode == null) {
            return false to "لا يوجد حقل كتابة نشط على الشاشة. انقر أولاً على حقل الإدخال."
        }

        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (clearFirst) {
            val emptyArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
            }
            targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, emptyArgs)
        }

        val setArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var success = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)

        if (!success) {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("monolith_input", text))
            success = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }

        if (success && pressEnter) {
            targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        return if (success) {
            true to "تم إدخال النص (${text.take(40)})${if (pressEnter) " مع الضغط على إدخال" else ""}."
        } else {
            false to "تعذر حقن النص في هذا الحقل."
        }
    }

    fun executeGlobalActionName(actionName: String): Boolean {
        return when (actionName.uppercase()) {
            "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "QUICK_SETTINGS" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "LOCK_SCREEN" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            "TAKE_SCREENSHOT_SYSTEM" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            else -> false
        }
    }

    fun openApp(query: String): Pair<Boolean, String> {
        val pm = packageManager
        val q = query.trim().lowercase()

        // محاولة مباشرة كاسم حزمة
        pm.getLaunchIntentForPackage(query.trim())?.let { directIntent ->
            directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(directIntent)
            return true to "تم فتح الحزمة ${query.trim()}."
        }

        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        var bestMatch: Pair<ApplicationInfo, String>? = null

        for (app in apps) {
            if (pm.getLaunchIntentForPackage(app.packageName) == null) continue
            val label = pm.getApplicationLabel(app).toString()
            val lowerLabel = label.lowercase()
            val lowerPkg = app.packageName.lowercase()

            if (lowerLabel == q || lowerPkg == q) {
                bestMatch = app to label
                break
            }
            if (lowerLabel.contains(q) || lowerPkg.contains(q)) {
                if (bestMatch == null) {
                    bestMatch = app to label
                }
            }
        }

        if (bestMatch == null) {
            return false to "لم يتم العثور على تطبيق يطابق '$query'."
        }

        val launchIntent = pm.getLaunchIntentForPackage(bestMatch.first.packageName)
            ?: return false to "التطبيق ${bestMatch.second} لا يمتلك واجهة تشغيل."

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launchIntent)
        return true to "تم فتح تطبيق ${bestMatch.second} (${bestMatch.first.packageName})."
    }

    fun listLaunchableApps(filter: String = ""): String {
        val pm = packageManager
        val q = filter.trim().lowercase()
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            .mapNotNull { app ->
                if (pm.getLaunchIntentForPackage(app.packageName) == null) return@mapNotNull null
                val label = pm.getApplicationLabel(app).toString()
                label to app.packageName
            }
            .filter { (label, pkg) ->
                q.isEmpty() || label.lowercase().contains(q) || pkg.lowercase().contains(q)
            }
            .sortedBy { it.first.lowercase() }
            .take(80)

        return if (apps.isEmpty()) {
            "لا توجد تطبيقات مطابقة لـ '$filter'."
        } else {
            apps.joinToString("\n") { "${it.first} -> ${it.second}" }
        }
    }

    fun dumpScreenHierarchyText(): String {
        val (w, h) = getScreenDimensions()
        val pkg = _currentPackageName.value.ifBlank { rootInActiveWindow?.packageName?.toString().orEmpty() }
        val nodes = collectVisibleNodes()
        val sb = StringBuilder()
        sb.append("Package: $pkg | Screen: ${w}x${h}px\n")
        if (nodes.isEmpty()) {
            sb.append("لا توجد عناصر نصوص مقروءة (ربما شاشة لعبة أو رسم، اعتمد على الصورة).\n")
            return sb.toString()
        }

        for (n in nodes.take(120)) {
            val flags = buildList {
                if (n.clickable) add("click")
                if (n.editable) add("edit")
                if (n.scrollable) add("scroll")
                if (n.focused) add("focus")
                if (n.checked) add("checked")
            }.joinToString(",")

            sb.append("[${n.index}] ")
            if (n.text.isNotBlank()) sb.append("text=\"${n.text.take(70)}\" ")
            if (n.contentDesc.isNotBlank()) sb.append("desc=\"${n.contentDesc.take(60)}\" ")
            if (n.viewId.isNotBlank()) sb.append("id=\"${n.viewId.substringAfterLast('/')}\" ")
            sb.append("center=(${n.bounds.centerX()},${n.bounds.centerY()}) ")
            if (flags.isNotEmpty()) sb.append("[$flags]")
            sb.append("\n")
        }
        return sb.toString()
    }

    suspend fun captureScreenBitmap(): Bitmap? {
        val elapsed = System.currentTimeMillis() - lastScreenshotTimestampMs
        if (elapsed < 1050L) {
            delay(1050L - elapsed)
        }

        return withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine { cont ->
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            lastScreenshotTimestampMs = System.currentTimeMillis()
                            try {
                                val buffer = screenshot.hardwareBuffer
                                val space = screenshot.colorSpace
                                val hardwareBmp = Bitmap.wrapHardwareBuffer(buffer, space)
                                val softBmp = hardwareBmp?.copy(Bitmap.Config.ARGB_8888, false)
                                hardwareBmp?.recycle()
                                buffer.close()
                                if (cont.isActive) cont.resume(softBmp)
                            } catch (_: Exception) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            lastScreenshotTimestampMs = System.currentTimeMillis()
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            }
        }
    }

    private suspend fun performGestureSuspend(gesture: GestureDescription): Boolean {
        return withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null
                )
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    private fun collectRootNodes(): List<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows?.forEach { win ->
                val pkg = win.root?.packageName?.toString()
                if (pkg != packageName) {
                    win.root?.let { list.add(it) }
                }
            }
        } catch (_: Exception) {
        }
        if (list.isEmpty()) {
            rootInActiveWindow?.let { list.add(it) }
        }
        return list
    }

    private fun collectVisibleNodes(): List<ScreenNodeInfo> {
        val roots = collectRootNodes()
        val result = mutableListOf<ScreenNodeInfo>()
        var idx = 0

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 28 || result.size >= 160) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val txt = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName.orEmpty()

            val meaningful = node.isVisibleToUser &&
                rect.width() > 4 &&
                rect.height() > 4 &&
                (txt.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable || node.isScrollable)

            if (meaningful) {
                result.add(
                    ScreenNodeInfo(
                        index = idx++,
                        className = node.className?.toString()?.substringAfterLast('.') ?: "View",
                        text = txt,
                        contentDesc = desc,
                        viewId = viewId,
                        bounds = rect,
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        checked = node.isChecked,
                        focused = node.isFocused
                    )
                )
            }

            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }

        for (r in roots) {
            walk(r, 0)
        }
        return result
    }

    private fun findFirstEditableNode(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        fun search(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 24) return null
            if (node.isVisibleToUser && node.isEditable) return node
            for (i in 0 until node.childCount) {
                search(node.getChild(i), depth + 1)?.let { return it }
            }
            return null
        }
        for (r in roots) {
            search(r, 0)?.let { return it }
        }
        return null
    }

    companion object {
        private val _instance = MutableStateFlow<BotAccessibilityService?>(null)
        val instance = _instance.asStateFlow()

        private val _isConnected = MutableStateFlow(false)
        val isConnected = _isConnected.asStateFlow()

        private val _currentPackageName = MutableStateFlow("")
        val currentPackageName = _currentPackageName.asStateFlow()

        private val _screenSignals = MutableSharedFlow<ScreenChangeSignal>(extraBufferCapacity = 32)
        val screenSignals = _screenSignals.asSharedFlow()
    }
}
