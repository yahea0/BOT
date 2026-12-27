package com.yahea.bot.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

data class InstalledAppInfo(
    val appName: String,
    val packageName: String,
    val isSystemApp: Boolean = false,
    val isLaunchable: Boolean = true
)

data class CapturedNotification(
    val packageName: String,
    val title: String,
    val text: String,
    val timestampMs: Long
)

data class FastScreenEvent(
    val packageName: String,
    val eventType: Int,
    val timestampMs: Long
)

data class FastUiSnapshot(
    val packageName: String,
    val hash: Int,
    val width: Int,
    val height: Int,
    val compactText: String,
    val interactiveCount: Int
)

data class FastClickResult(
    val ok: Boolean,
    val message: String,
    val x: Float = -1f,
    val y: Float = -1f
)

data class AutoClickWatcher(
    val id: String,
    val targets: List<String>,
    val exactMatch: Boolean,
    val once: Boolean,
    val label: String,
    val expiresAtMs: Long,
    @Volatile var lastHitSignature: String = "",
    @Volatile var lastHitAtMs: Long = 0L,
    @Volatile var hitCount: Int = 0
)

class BotAccessibilityService : AccessibilityService() {

    private val watcherExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SkydiveReflexWatcher").apply { isDaemon = true }
    }
    private val lastScreenshotReqMs = AtomicLong(0L)
    private val screenshotInFlight = AtomicBoolean(false)
    @Volatile
    private var lastCachedJpegBase64: String? = null
    private val lastWatcherScanMs = AtomicLong(0L)

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        _isRunning.value = true
        _lastScreenEventMs.value = System.currentTimeMillis()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString().orEmpty()
        if (pkg.isNotBlank()) {
            _currentPackage.value = pkg
        }

        val type = event?.eventType ?: 0
        if (type == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED && event != null) {
            captureNotificationEvent(event)
        }

        val now = System.currentTimeMillis()
        _lastScreenEventMs.value = now

        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            _fastEvents.tryEmit(FastScreenEvent(pkg, type, now))

            // رد الفعل المحلي الفوري (<15ms) عند وجود مراقبي أزرار نشطين
            if (autoClickWatchers.isNotEmpty() && pkg != packageName) {
                val forceScan = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                val last = lastWatcherScanMs.get()
                if (forceScan || (now - last >= 35L)) {
                    if (lastWatcherScanMs.compareAndSet(last, now) || forceScan) {
                        watcherExecutor.execute {
                            runCatching { scanAndTriggerAutoClickWatchers() }
                        }
                    }
                }
            }
        }
    }

    private fun scanAndTriggerAutoClickWatchers() {
        val now = System.currentTimeMillis()
        // تنظيف المراقبين المنتهية صلاحيتهم
        for (w in autoClickWatchers) {
            if (now > w.expiresAtMs) autoClickWatchers.remove(w)
        }
        if (autoClickWatchers.isEmpty()) return

        val startNano = SystemClock.elapsedRealtime()
        val nodes = collectInteractiveAppNodes()
        if (nodes.isEmpty()) return

        val rect = Rect()
        for (watcher in autoClickWatchers) {
            if (now > watcher.expiresAtMs) {
                autoClickWatchers.remove(watcher)
                continue
            }
            for (node in nodes) {
                if (!node.isVisibleToUser) continue
                if (node.packageName?.toString() == packageName) continue

                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val viewId = node.viewIdResourceName?.trim().orEmpty()
                val viewIdShort = viewId.substringAfterLast('/')

                if (text.isEmpty() && desc.isEmpty() && viewIdShort.isEmpty()) continue

                val matched = watcher.targets.firstOrNull { rawTarget ->
                    val tgt = rawTarget.trim()
                    if (tgt.isEmpty()) false
                    else if (tgt.contains(":id/")) {
                        viewId.equals(tgt, ignoreCase = true)
                    } else if (watcher.exactMatch) {
                        text.equals(tgt, ignoreCase = true) ||
                            desc.equals(tgt, ignoreCase = true) ||
                            viewIdShort.equals(tgt, ignoreCase = true)
                    } else {
                        text.contains(tgt, ignoreCase = true) ||
                            desc.contains(tgt, ignoreCase = true) ||
                            viewIdShort.equals(tgt, ignoreCase = true)
                    }
                } ?: continue

                node.getBoundsInScreen(rect)
                if (rect.isEmpty) continue

                val sig = "${text}_${desc}_${rect.centerX()}_${rect.centerY()}"
                if (!watcher.once && sig == watcher.lastHitSignature && (now - watcher.lastHitAtMs) < 900L) {
                    continue
                }

                // منع تكرار الضغط للمراقب ذي المرة الواحدة
                if (watcher.once && !autoClickWatchers.remove(watcher)) {
                    continue
                }

                watcher.lastHitSignature = sig
                watcher.lastHitAtMs = now
                watcher.hitCount++

                var clickable: AccessibilityNodeInfo? = node
                while (clickable != null && !clickable.isClickable) {
                    clickable = clickable.parent
                }
                val actionOk = clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                if (!actionOk) {
                    dispatchInstantTapNoWait(rect.exactCenterX(), rect.exactCenterY())
                }

                val latencyMs = (SystemClock.elapsedRealtime() - startNano).coerceAtLeast(1L)
                val shownLabel = (text.ifBlank { desc.ifBlank { matched } }).take(24)
                watcherTriggeredListener?.invoke(watcher, shownLabel, rect.exactCenterX(), rect.exactCenterY(), latencyMs)
                return
            }
        }
    }

    private fun dispatchInstantTapNoWait(x: Float, y: Float) {
        val (cx, cy) = clampToScreen(x, y)
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 35L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun captureNotificationEvent(event: AccessibilityEvent) {
        try {
            val pkg = event.packageName?.toString() ?: return
            if (pkg == packageName) return

            val parcelable = event.parcelableData
            var title = ""
            var body = ""

            if (parcelable is Notification) {
                val extras = parcelable.extras
                title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
                val normalText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
                body = (bigText?.takeIf { it.isNotEmpty() } ?: normalText).orEmpty()
            }

            if (body.isBlank() && event.text.isNotEmpty()) {
                body = event.text.joinToString(" | ") { it?.toString().orEmpty() }.trim()
            }

            if (title.isBlank() && body.isBlank()) return

            synchronized(notificationBuffer) {
                val last = notificationBuffer.lastOrNull()
                val now = System.currentTimeMillis()
                if (last != null && last.packageName == pkg && last.title == title && last.text == body && now - last.timestampMs < 2000L) {
                    return
                }
                if (notificationBuffer.size >= 100) {
                    notificationBuffer.removeFirst()
                }
                notificationBuffer.addLast(
                    CapturedNotification(
                        packageName = pkg,
                        title = title,
                        text = body.take(600),
                        timestampMs = now
                    )
                )
            }
        } catch (_: Exception) {
        }
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        activeInstance = null
        _isRunning.value = false
        clearAutoClickWatchers()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        activeInstance = null
        _isRunning.value = false
        clearAutoClickWatchers()
        runCatching { watcherExecutor.shutdownNow() }
        super.onDestroy()
    }

    /**
     * التقاط سريع جداً بصيغة JPEG مع احترام حد Android 13 (333ms) تلقائياً.
     */
    suspend fun captureScreenFastJpegBase64(
        maxDim: Int = 540,
        quality: Int = 46,
        waitForSlot: Boolean = false
    ): String? {
        val now = System.currentTimeMillis()
        val elapsed = now - lastScreenshotReqMs.get()
        if (elapsed < 370L) {
            if (!waitForSlot) return lastCachedJpegBase64
            delay(370L - elapsed)
        }
        if (!screenshotInFlight.compareAndSet(false, true)) {
            return lastCachedJpegBase64
        }
        lastScreenshotReqMs.set(System.currentTimeMillis())

        return try {
            val fresh = withTimeoutOrNull(2200L) {
                suspendCancellableCoroutine<String?> { cont ->
                    try {
                        takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            mainExecutor,
                            object : TakeScreenshotCallback {
                                override fun onSuccess(screenshot: ScreenshotResult) {
                                    var encoded: String? = null
                                    val buffer = screenshot.hardwareBuffer
                                    try {
                                        val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                        if (hwBitmap != null) {
                                            val sw = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                            hwBitmap.recycle()
                                            if (sw != null) {
                                                val w = sw.width
                                                val h = sw.height
                                                val scaled = if (w > maxDim || h > maxDim) {
                                                    val ratio = maxDim.toFloat() / maxOf(w, h).toFloat()
                                                    Bitmap.createScaledBitmap(
                                                        sw,
                                                        (w * ratio).toInt().coerceAtLeast(1),
                                                        (h * ratio).toInt().coerceAtLeast(1),
                                                        true
                                                    )
                                                } else sw
                                                val out = ByteArrayOutputStream(28 * 1024)
                                                scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(25, 85), out)
                                                if (scaled !== sw) sw.recycle()
                                                scaled.recycle()
                                                encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                            }
                                        }
                                    } catch (_: Exception) {
                                    } finally {
                                        buffer.close()
                                    }
                                    if (cont.isActive) cont.resume(encoded)
                                }

                                override fun onFailure(errorCode: Int) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        )
                    } catch (_: Exception) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
            if (!fresh.isNullOrBlank()) {
                lastCachedJpegBase64 = fresh
                fresh
            } else {
                lastCachedJpegBase64
            }
        } finally {
            screenshotInFlight.set(false)
        }
    }

    fun dumpFastUiSnapshot(): FastUiSnapshot {
        val dm = resources.displayMetrics
        val pkg = rootInActiveWindow?.packageName?.toString() ?: _currentPackage.value
        val sb = StringBuilder(1600)
        val nodes = collectInteractiveAppNodes()
        var count = 0
        val rect = Rect()

        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            val isPass = node.isPassword
            val text = if (isPass) "***" else node.text?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val hint = node.hintText?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()

            val interactive = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable
            if (text.isEmpty() && desc.isEmpty() && hint.isEmpty() && !interactive) continue

            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val cls = node.className?.toString()?.substringAfterLast(".") ?: "V"
            val fl = buildString {
                if (node.isClickable) append('C')
                if (node.isEditable) append('E')
                if (node.isScrollable) append('S')
                if (node.isChecked) append('K')
            }
            sb.append(cls.take(10))
            if (text.isNotEmpty()) sb.append(" \"${text.take(42)}\"")
            if (desc.isNotEmpty() && desc != text) sb.append(" d=\"${desc.take(32)}\"")
            if (hint.isNotEmpty() && text.isEmpty()) sb.append(" h=\"${hint.take(24)}\"")
            if (viewId.isNotEmpty()) sb.append(" #$viewId")
            if (fl.isNotEmpty()) sb.append(" [$fl]")
            sb.append(" (${rect.centerX()},${rect.centerY()})\n")
            count++
            if (count >= 75) break
        }
        val compact = sb.toString().trim()
        return FastUiSnapshot(
            packageName = pkg,
            hash = ("$pkg|$compact").hashCode(),
            width = dm.widthPixels,
            height = dm.heightPixels,
            compactText = compact,
            interactiveCount = count
        )
    }

    suspend fun tapFast(x: Float, y: Float, durationMs: Long = 35L): Boolean {
        val (cx, cy) = clampToScreen(x, y)
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(25L, 120L))
        return dispatchSingleGestureFast(GestureDescription.Builder().addStroke(stroke).build(), timeoutMs = 800L)
    }

    suspend fun tapNormalizedFast(xThousand: Float, yThousand: Float): Pair<Boolean, Pair<Int, Int>> {
        val dm = resources.displayMetrics
        val realX = (xThousand.coerceIn(0f, 1000f) / 1000f) * dm.widthPixels.toFloat()
        val realY = (yThousand.coerceIn(0f, 1000f) / 1000f) * dm.heightPixels.toFloat()
        val ok = tapFast(realX, realY)
        return ok to (realX.toInt() to realY.toInt())
    }

    suspend fun swipeFast(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 170L
    ): Boolean {
        val (sx, sy) = clampToScreen(startX, startY)
        val (ex, ey) = clampToScreen(endX, endY)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 600L))
        return dispatchSingleGestureFast(GestureDescription.Builder().addStroke(stroke).build(), timeoutMs = 1100L)
    }

    suspend fun clickElementFast(query: String, exactMatch: Boolean = false): FastClickResult {
        val alternatives = query.split('|').map { it.trim() }.filter { it.isNotEmpty() }
        if (alternatives.isEmpty()) return FastClickResult(false, "نص البحث فارغ.")

        val allNodes = collectInteractiveAppNodes()
        var targetNode: AccessibilityNodeInfo? = null

        // المرحلة 1: مطابقة دقيقة
        for (alt in alternatives) {
            targetNode = allNodes.firstOrNull { node ->
                if (!node.isVisibleToUser) return@firstOrNull false
                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                val idShort = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()
                t.equals(alt, true) || d.equals(alt, true) || idShort.equals(alt, true)
            }
            if (targetNode != null) break
        }

        // المرحلة 2: مطابقة جزئية إن لم يكن exactMatch
        if (targetNode == null && !exactMatch) {
            for (alt in alternatives) {
                targetNode = allNodes.firstOrNull { node ->
                    if (!node.isVisibleToUser) return@firstOrNull false
                    val t = node.text?.toString()?.trim().orEmpty()
                    val d = node.contentDescription?.toString()?.trim().orEmpty()
                    val h = node.hintText?.toString()?.trim().orEmpty()
                    t.contains(alt, true) || d.contains(alt, true) || h.contains(alt, true)
                }
                if (targetNode != null) break
            }
        }

        if (targetNode == null) {
            return FastClickResult(false, "لم يظهر العنصر \"$query\" بعد على الشاشة.")
        }

        val rect = Rect()
        targetNode.getBoundsInScreen(rect)

        var clickable: AccessibilityNodeInfo? = targetNode
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return FastClickResult(true, "تم النقر الفوري على \"$query\".", rect.exactCenterX(), rect.exactCenterY())
        }
        if (!rect.isEmpty) {
            val tapped = tapFast(rect.exactCenterX(), rect.exactCenterY())
            return FastClickResult(tapped, "نقر بالإحداثيات (${rect.centerX()},${rect.centerY()}) على \"$query\".", rect.exactCenterX(), rect.exactCenterY())
        }
        return FastClickResult(false, "تعذر النقر على \"$query\".")
    }

    suspend fun clickByViewIdFast(viewIdQuery: String): FastClickResult {
        val clean = viewIdQuery.trim().removePrefix("#")
        if (clean.isEmpty()) return FastClickResult(false, "view_id فارغ.")

        val nodes = collectInteractiveAppNodes()
        val matched = nodes.firstOrNull { n ->
            if (!n.isVisibleToUser) return@firstOrNull false
            val fullId = n.viewIdResourceName.orEmpty()
            val shortId = fullId.substringAfterLast('/')
            fullId.equals(clean, true) || shortId.equals(clean, true) || fullId.endsWith("/$clean", true)
        } ?: return FastClickResult(false, "لم يُعثر على ID: $clean")

        val rect = Rect()
        matched.getBoundsInScreen(rect)
        var clickable: AccessibilityNodeInfo? = matched
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return FastClickResult(true, "تم النقر الفوري على #$clean.", rect.exactCenterX(), rect.exactCenterY())
        }
        if (!rect.isEmpty) {
            val tapped = tapFast(rect.exactCenterX(), rect.exactCenterY())
            return FastClickResult(tapped, "نقر بالإحداثيات على #$clean.", rect.exactCenterX(), rect.exactCenterY())
        }
        return FastClickResult(false, "تعذر النقر على #$clean.")
    }

    suspend fun captureScreenBitmap(): Bitmap? {
        return withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine { cont ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                var resultBitmap: Bitmap? = null
                                val buffer = screenshot.hardwareBuffer
                                try {
                                    val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    if (hwBitmap != null) {
                                        resultBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                        hwBitmap.recycle()
                                    }
                                } catch (_: Exception) {
                                } finally {
                                    buffer.close()
                                }
                                if (cont.isActive) cont.resume(resultBitmap)
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    suspend fun tap(x: Float, y: Float, durationMs: Long = 65L): Boolean {
        val (cx, cy) = clampToScreen(x, y)
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(30L, 400L))
        return dispatchSingleGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun tapNormalized(xThousand: Float, yThousand: Float): Pair<Boolean, Pair<Int, Int>> {
        val dm = resources.displayMetrics
        val realX = (xThousand.coerceIn(0f, 1000f) / 1000f) * dm.widthPixels.toFloat()
        val realY = (yThousand.coerceIn(0f, 1000f) / 1000f) * dm.heightPixels.toFloat()
        val ok = tap(realX, realY)
        return ok to (realX.toInt() to realY.toInt())
    }

    suspend fun doubleTap(x: Float, y: Float): Boolean {
        val (cx, cy) = clampToScreen(x, y)
        val path1 = Path().apply { moveTo(cx, cy) }
        val path2 = Path().apply { moveTo(cx, cy) }
        val s1 = GestureDescription.StrokeDescription(path1, 0L, 55L)
        val s2 = GestureDescription.StrokeDescription(path2, 120L, 55L)
        return dispatchSingleGesture(
            GestureDescription.Builder().addStroke(s1).addStroke(s2).build()
        )
    }

    suspend fun longPress(x: Float, y: Float, durationMs: Long = 700L): Boolean {
        val (cx, cy) = clampToScreen(x, y)
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(400L, 2500L))
        return dispatchSingleGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 340L
    ): Boolean {
        val (sx, sy) = clampToScreen(startX, startY)
        val (ex, ey) = clampToScreen(endX, endY)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(100L, 2000L))
        return dispatchSingleGesture(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun scrollDirection(direction: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        return when (direction.lowercase()) {
            "down" -> swipe(w * 0.5f, h * 0.72f, w * 0.5f, h * 0.28f, 320L)
            "up" -> swipe(w * 0.5f, h * 0.28f, w * 0.5f, h * 0.72f, 320L)
            "left" -> swipe(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f, 300L)
            "right" -> swipe(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f, 300L)
            else -> swipe(w * 0.5f, h * 0.70f, w * 0.5f, h * 0.30f, 320L)
        }
    }

    suspend fun clickByText(query: String): String {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return "نص البحث فارغ."

        val allNodes = collectAllAccessibleNodes()
        val exactMatch = allNodes.firstOrNull { node ->
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            t.equals(cleanQuery, ignoreCase = true) || d.equals(cleanQuery, ignoreCase = true)
        }
        val partialMatch = exactMatch ?: allNodes.firstOrNull { node ->
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            t.contains(cleanQuery, ignoreCase = true) || d.contains(cleanQuery, ignoreCase = true)
        }

        if (partialMatch == null) {
            return "لم يتم العثور على عنصر بالنص: \"$cleanQuery\" على الشاشة الحالية."
        }

        var clickableNode: AccessibilityNodeInfo? = partialMatch
        while (clickableNode != null && !clickableNode.isClickable) {
            clickableNode = clickableNode.parent
        }
        if (clickableNode != null && clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return "تم النقر بنجاح على العنصر: \"$cleanQuery\"."
        }

        val rect = Rect()
        partialMatch.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            val tapped = tap(rect.exactCenterX(), rect.exactCenterY())
            return if (tapped) {
                "تم النقر بالإحداثيات (${rect.centerX()}, ${rect.centerY()}) على: \"$cleanQuery\"."
            } else {
                "فشل النقر على العنصر: \"$cleanQuery\"."
            }
        }
        return "تعذر النقر على العنصر: \"$cleanQuery\"."
    }

    suspend fun inputText(text: String, replaceExisting: Boolean = true, submitEnter: Boolean = false): String {
        val root = rootInActiveWindow ?: return "لا توجد نافذة نشطة للكتابة."
        var target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target == null || !target.isEditable) {
            target = collectAllAccessibleNodes().firstOrNull { it.isEditable && it.isVisibleToUser }
        }
        if (target == null) {
            return "لم يتم العثور على حقل نصي مفعّل على الشاشة. انقر على مربع الكتابة أولاً."
        }

        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val rect = Rect()
        target.getBoundsInScreen(rect)
        if (!rect.isEmpty && !target.isFocused) {
            tap(rect.exactCenterX(), rect.exactCenterY())
        }

        val finalText = if (replaceExisting) {
            text
        } else {
            val current = target.text?.toString().orEmpty()
            if (current.isEmpty()) text else "$current$text"
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        var ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        if (!ok) {
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("bot_input", finalText))
            if (replaceExisting) {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, target.text?.length ?: 0)
                }
                target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            }
            ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }

        if (ok && submitEnter) {
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        return if (ok) {
            "تم إدخال النص بنجاح${if (submitEnter) " مع الضغط على زر الإرسال" else ""}."
        } else {
            "تعذر إدخال النص تلقائياً داخل الحقل المحدد."
        }
    }

    fun executeGlobalActionName(action: String): Boolean {
        return when (action.lowercase()) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            else -> false
        }
    }

    fun openAppByName(query: String): String = openAppByNameStatic(this, query)

    fun getInstalledLaunchableApps(includeSystem: Boolean = false): List<InstalledAppInfo> {
        return queryInstalledApps(this, includeSystem)
    }

    fun dumpScreenHierarchyText(): String {
        val dm = resources.displayMetrics
        val pkg = rootInActiveWindow?.packageName?.toString() ?: _currentPackage.value
        val sb = StringBuilder()
        sb.append("الشاشة الحقيقية: ${dm.widthPixels}x${dm.heightPixels} | التطبيق: $pkg\n")

        val nodes = collectAllAccessibleNodes()
        var count = 0
        val rect = Rect()

        for (node in nodes) {
            if (!node.isVisibleToUser) continue
            val text = node.text?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val hint = node.hintText?.toString()?.replace("\n", " ")?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()

            val isInteractive = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable
            if (text.isEmpty() && desc.isEmpty() && hint.isEmpty() && !isInteractive) continue

            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val cls = node.className?.toString()?.substringAfterLast(".") ?: "View"
            val flags = buildList {
                if (node.isClickable) add("click")
                if (node.isEditable) add("edit")
                if (node.isScrollable) add("scroll")
                if (node.isChecked) add("checked")
            }.joinToString(",")

            sb.append("[$count] $cls")
            if (text.isNotEmpty()) sb.append(" t=\"${text.take(60)}\"")
            if (desc.isNotEmpty()) sb.append(" d=\"${desc.take(50)}\"")
            if (hint.isNotEmpty()) sb.append(" h=\"${hint.take(30)}\"")
            if (viewId.isNotEmpty()) sb.append(" id=$viewId")
            if (flags.isNotEmpty()) sb.append(" [$flags]")
            sb.append(" center=(${rect.centerX()},${rect.centerY()})\n")

            count++
            if (count >= 100) break
        }
        return sb.toString()
    }

    private fun collectInteractiveAppNodes(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows.forEach { w ->
                if (w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                    w.root?.let { r ->
                        if (r.packageName?.toString() != packageName || w.isActive) {
                            roots.add(r)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { roots.add(it) }
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>(roots)
        var visited = 0
        while (queue.isNotEmpty() && visited < 340) {
            val current = queue.removeFirst()
            visited++
            result.add(current)
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return result
    }

    private fun collectAllAccessibleNodes(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            windows.forEach { w -> w.root?.let { roots.add(it) } }
        } catch (_: Exception) {
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { roots.add(it) }
        }
        val queue = ArrayDeque<AccessibilityNodeInfo>(roots)
        var visited = 0
        while (queue.isNotEmpty() && visited < 420) {
            val current = queue.removeFirst()
            visited++
            result.add(current)
            for (i in 0 until current.childCount) {
                current.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return result
    }

    private suspend fun dispatchSingleGestureFast(gesture: GestureDescription, timeoutMs: Long): Boolean {
        return withTimeoutOrNull(timeoutMs) {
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

    private suspend fun dispatchSingleGesture(gesture: GestureDescription): Boolean {
        return dispatchSingleGestureFast(gesture, 3500L)
    }

    private fun clampToScreen(x: Float, y: Float): Pair<Float, Float> {
        val dm = resources.displayMetrics
        val maxW = (dm.widthPixels - 2).coerceAtLeast(10).toFloat()
        val maxH = (dm.heightPixels - 2).coerceAtLeast(10).toFloat()
        return x.coerceIn(2f, maxW) to y.coerceIn(2f, maxH)
    }

    companion object {
        @Volatile
        private var activeInstance: BotAccessibilityService? = null
        val instance: BotAccessibilityService?
            get() = activeInstance

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastScreenEventMs = MutableStateFlow(0L)
        val lastScreenEventMs: StateFlow<Long> = _lastScreenEventMs.asStateFlow()

        private val _currentPackage = MutableStateFlow("")
        val currentPackage: StateFlow<String> = _currentPackage.asStateFlow()

        private val _fastEvents = MutableSharedFlow<FastScreenEvent>(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        val fastEvents: SharedFlow<FastScreenEvent> = _fastEvents.asSharedFlow()

        private val autoClickWatchers = CopyOnWriteArrayList<AutoClickWatcher>()

        @Volatile
        private var watcherTriggeredListener: ((AutoClickWatcher, String, Float, Float, Long) -> Unit)? = null

        fun setWatcherTriggeredListener(listener: ((AutoClickWatcher, String, Float, Float, Long) -> Unit)?) {
            watcherTriggeredListener = listener
        }

        fun registerAutoClickWatcher(
            targetsRaw: String,
            exactMatch: Boolean = false,
            once: Boolean = true,
            timeoutMs: Long = 20_000L,
            label: String = ""
        ): AutoClickWatcher? {
            val targets = targetsRaw.split('|').map { it.trim() }.filter { it.isNotEmpty() }
            if (targets.isEmpty()) return null
            val watcher = AutoClickWatcher(
                id = UUID.randomUUID().toString().take(8),
                targets = targets,
                exactMatch = exactMatch,
                once = once,
                label = label.ifBlank { targets.first() },
                expiresAtMs = System.currentTimeMillis() + timeoutMs.coerceIn(1500L, 120_000L)
            )
            autoClickWatchers.add(watcher)
            // فحص فوري في حالة كان الزر ظاهراً أصلاً على الشاشة الآن!
            activeInstance?.let { svc ->
                svc.watcherExecutor.execute {
                    runCatching { svc.scanAndTriggerAutoClickWatchers() }
                }
            }
            return watcher
        }

        fun removeAutoClickWatcher(id: String) {
            autoClickWatchers.removeAll { it.id == id }
        }

        fun clearAutoClickWatchers() {
            autoClickWatchers.clear()
        }

        fun listAutoClickWatchers(): List<AutoClickWatcher> {
            val now = System.currentTimeMillis()
            autoClickWatchers.removeAll { now > it.expiresAtMs }
            return autoClickWatchers.toList()
        }

        /**
         * انتظار ذكي مبني على أول حدث UI حقيقي بدلاً من sleep أعمى!
         */
        suspend fun awaitUiChange(timeoutMs: Long, ignorePackage: String = ""): Boolean {
            return withTimeoutOrNull(timeoutMs) {
                fastEvents.first { ev ->
                    ignorePackage.isBlank() || ev.packageName != ignorePackage
                }
                true
            } ?: false
        }

        private val notificationBuffer = ArrayDeque<CapturedNotification>(100)

        fun queryInstalledApps(context: Context, includeSystem: Boolean = false): List<InstalledAppInfo> {
            val pm = context.packageManager
            val map = linkedMapOf<String, InstalledAppInfo>()

            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val launchableResolves = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    mainIntent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            }

            for (info in launchableResolves) {
                val ai = info.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
                val isSys = (ai.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                map[pkg] = InstalledAppInfo(
                    appName = label,
                    packageName = pkg,
                    isSystemApp = isSys,
                    isLaunchable = true
                )
            }

            val installedApps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
            }

            for (appInfo in installedApps) {
                val pkg = appInfo.packageName ?: continue
                if (map.containsKey(pkg)) continue
                val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val isUpdatedSys = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                val hasLaunch = pm.getLaunchIntentForPackage(pkg) != null

                if (includeSystem || !isSys || isUpdatedSys || hasLaunch) {
                    val label = runCatching { pm.getApplicationLabel(appInfo).toString().trim() }
                        .getOrDefault(pkg).ifBlank { pkg }
                    map[pkg] = InstalledAppInfo(
                        appName = label,
                        packageName = pkg,
                        isSystemApp = isSys && !isUpdatedSys,
                        isLaunchable = hasLaunch
                    )
                }
            }

            return map.values.sortedWith(
                compareByDescending<InstalledAppInfo> { it.isLaunchable }
                    .thenBy { it.isSystemApp }
                    .thenBy { it.appName.lowercase(Locale.ROOT) }
            )
        }

        fun openAppByNameStatic(context: Context, query: String): String {
            val pm = context.packageManager
            val clean = query.trim()
            val directIntent = pm.getLaunchIntentForPackage(clean)
            if (directIntent != null) {
                directIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(directIntent)
                return "تم فتح الحزمة: $clean"
            }

            val apps = queryInstalledApps(context, includeSystem = true)
            val normalized = normalizeArabicAlias(clean)

            val matched = apps.firstOrNull {
                it.appName.equals(clean, ignoreCase = true) ||
                    it.appName.equals(normalized, ignoreCase = true)
            } ?: apps.firstOrNull {
                it.isLaunchable && (
                    it.appName.contains(clean, ignoreCase = true) ||
                        it.appName.contains(normalized, ignoreCase = true) ||
                        it.packageName.contains(normalized, ignoreCase = true)
                    )
            } ?: apps.firstOrNull {
                it.appName.contains(clean, ignoreCase = true) ||
                    it.packageName.contains(normalized, ignoreCase = true)
            }

            if (matched != null) {
                val launch = pm.getLaunchIntentForPackage(matched.packageName)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                    return "تم فتح تطبيق: ${matched.appName} (${matched.packageName})"
                }
            }
            return "لم أجد تطبيقاً باسم \"$query\" مثبتاً على الهاتف."
        }

        private fun normalizeArabicAlias(input: String): String {
            return when (input.lowercase(Locale.ROOT)) {
                "واتساب", "الواتساب", "واتس" -> "WhatsApp"
                "يوتيوب", "اليوتيوب" -> "YouTube"
                "انستغرام", "انستقرام" -> "Instagram"
                "تيليجرام", "تليجرام", "تلغرام" -> "Telegram"
                "تيك توك", "تيكتوك" -> "TikTok"
                "فيسبوك", "فيس بوك" -> "Facebook"
                "سناب", "سناب شات" -> "Snapchat"
                "اكس", "تويتر" -> "X"
                "الاعدادات", "الإعدادات", "الضبط" -> "Settings"
                "الكاميرا", "كاميرا" -> "Camera"
                "الهاتف", "الاتصال" -> "Phone"
                "الرسائل" -> "Messages"
                "المعرض", "الصور" -> "Photos"
                "كروم", "المتصفح" -> "Chrome"
                "الخرائط", "خرائط جوجل" -> "Maps"
                "جيميل" -> "Gmail"
                "المتجر", "بلاي ستور", "متجر بلاي" -> "Play Store"
                "المنبه", "الساعة" -> "Clock"
                "الحاسبة", "الالة الحاسبة" -> "Calculator"
                "الملفات", "مدير الملفات" -> "Files"
                "تيرمكس", "تيرميكس" -> "Termux"
                "سبوتيفاي" -> "Spotify"
                "ديسكورد" -> "Discord"
                else -> input
            }
        }

        fun getCapturedNotifications(limit: Int = 20, packageFilter: String = ""): List<CapturedNotification> {
            synchronized(notificationBuffer) {
                return notificationBuffer
                    .filter { packageFilter.isBlank() || it.packageName.contains(packageFilter, ignoreCase = true) }
                    .takeLast(limit.coerceIn(1, 100))
                    .reversed()
            }
        }

        fun clearCapturedNotifications() {
            synchronized(notificationBuffer) {
                notificationBuffer.clear()
            }
        }

        fun getClipboardText(context: Context): Pair<Boolean, String> {
            return try {
                val cm = context.getSystemService(ClipboardManager::class.java)
                val clip = cm?.primaryClip
                if (clip == null || clip.itemCount == 0) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        false to "الحافظة فارغة أو محمية بسياسة التركيز في Android 13 عندما يكون التطبيق في الخلفية."
                    } else {
                        true to "(الحافظة فارغة)"
                    }
                } else {
                    val txt = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                    true to txt
                }
            } catch (e: Exception) {
                false to (e.message ?: "تعذر قراءة الحافظة")
            }
        }

        fun setClipboardText(context: Context, text: String, label: String = "Monolith"): Pair<Boolean, String> {
            return try {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText(label, text))
                true to "تم نسخ النص إلى الحافظة (${text.length} حرف)."
            } catch (e: Exception) {
                false to (e.message ?: "تعذر الكتابة في الحافظة")
            }
        }

        fun launchSystemIntent(
            context: Context,
            actionType: String,
            target: String,
            extraText: String = ""
        ): Pair<Boolean, String> {
            return try {
                val intent: Intent = when (actionType.lowercase()) {
                    "url", "deep_link", "uri" -> Intent(Intent.ACTION_VIEW, Uri.parse(target.trim()))
                    "dial", "phone" -> {
                        val num = target.trim().removePrefix("tel:")
                        Intent(Intent.ACTION_DIAL, Uri.parse("tel:$num"))
                    }
                    "sms" -> {
                        val num = target.trim().removePrefix("smsto:").removePrefix("sms:")
                        Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$num")).apply {
                            if (extraText.isNotBlank()) putExtra("sms_body", extraText)
                        }
                    }
                    "mailto", "email" -> {
                        val mail = target.trim().removePrefix("mailto:")
                        Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$mail")).apply {
                            if (extraText.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, extraText)
                        }
                    }
                    "geo", "map", "maps" -> {
                        val q = if (target.startsWith("geo:")) target else "geo:0,0?q=${Uri.encode(target.trim())}"
                        Intent(Intent.ACTION_VIEW, Uri.parse(q))
                    }
                    "share_text" -> {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, extraText.ifBlank { target })
                        }
                        Intent.createChooser(send, "مشاركة")
                    }
                    "settings" -> {
                        when (target.lowercase().trim()) {
                            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
                            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
                            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
                            "battery" -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
                            "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
                            "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
                            "app_details" -> Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${extraText.ifBlank { context.packageName }}")
                            )
                            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            "overlay" -> Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                            "developer" -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                            "network", "wireless" -> Intent(Settings.ACTION_WIRELESS_SETTINGS)
                            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                            else -> Intent(Settings.ACTION_SETTINGS)
                        }
                    }
                    else -> Intent(Intent.ACTION_VIEW, Uri.parse(target.trim()))
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                true to "تم تنفيذ Intent بنجاح ($actionType -> $target)"
            } catch (e: Exception) {
                false to "فشل تنفيذ Intent: ${e.message}"
            }
        }
    }
}
