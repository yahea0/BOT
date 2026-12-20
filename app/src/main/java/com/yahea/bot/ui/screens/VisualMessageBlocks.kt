package com.yahea.bot.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yahea.bot.ui.theme.GlassContainer
import com.yahea.bot.ui.theme.GlassSecondaryButton
import com.yahea.bot.ui.theme.MonoColors
import com.yahea.bot.utils.FileUtils
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import android.graphics.RectF as AndroidRectF

private val visualJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

private val CHART_PALETTE = intArrayOf(
    AndroidColor.parseColor("#7CE8FF"),
    AndroidColor.parseColor("#4ADE80"),
    AndroidColor.parseColor("#FBBF24"),
    AndroidColor.parseColor("#F472B6"),
    AndroidColor.parseColor("#A78BFA"),
    AndroidColor.parseColor("#FB923C"),
    AndroidColor.parseColor("#38BDF8"),
    AndroidColor.parseColor("#FFFFFF")
)

enum class TableAlign { START, CENTER, END }

private fun parseColorSafe(raw: String?, fallback: Int): Int {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return fallback
    return when (s.lowercase(Locale.US)) {
        "white" -> AndroidColor.WHITE
        "black" -> AndroidColor.BLACK
        "cyan", "aqua" -> AndroidColor.parseColor("#7CE8FF")
        "blue" -> AndroidColor.parseColor("#38BDF8")
        "indigo" -> AndroidColor.parseColor("#818CF8")
        "purple", "violet" -> AndroidColor.parseColor("#A78BFA")
        "pink" -> AndroidColor.parseColor("#F472B6")
        "red" -> AndroidColor.parseColor("#F87171")
        "orange" -> AndroidColor.parseColor("#FB923C")
        "amber", "yellow", "gold" -> AndroidColor.parseColor("#FBBF24")
        "green", "emerald" -> AndroidColor.parseColor("#4ADE80")
        "teal" -> AndroidColor.parseColor("#2DD4BF")
        "gray", "grey" -> AndroidColor.parseColor("#9CA3AF")
        "transparent", "none" -> AndroidColor.TRANSPARENT
        else -> runCatching {
            val normalized = if (s.startsWith("#") && s.length == 4) {
                "#${s[1]}${s[1]}${s[2]}${s[2]}${s[3]}${s[3]}"
            } else s
            AndroidColor.parseColor(normalized)
        }.getOrDefault(fallback)
    }
}

private fun JsonElement?.asFloatOrNull(): Float? = runCatching {
    this?.jsonPrimitive?.floatOrNull ?: this?.jsonPrimitive?.content?.toFloatOrNull()
}.getOrNull()

private fun JsonElement?.asStr(fallback: String = ""): String = runCatching {
    this?.jsonPrimitive?.content ?: fallback
}.getOrDefault(fallback)

private fun fmtNum(v: Float): String {
    return if (abs(v - v.roundToInt()) < 0.01f) {
        v.roundToInt().toString()
    } else {
        String.format(Locale.US, "%.1f", v)
    }
}

// =====================================================================
// نافذة تكبير وتصغير مشتركة بأصبعين (Pinch-to-Zoom + Pan + Double-Tap)
// =====================================================================
@Composable
fun ZoomableCanvasDialog(
    title: String,
    onSavePng: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    fun clampOffset(candidate: Offset, targetScale: Float): Offset {
        if (targetScale <= 1f || boxSize.width == 0 || boxSize.height == 0) return Offset.Zero
        val maxX = (boxSize.width * (targetScale - 1f)) / 2f
        val maxY = (boxSize.height * (targetScale - 1f)) / 2f
        return Offset(candidate.x.coerceIn(-maxX, maxX), candidate.y.coerceIn(-maxY, maxY))
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF505070A))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { boxSize = it }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = { tap ->
                                if (scale > 1.25f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    val target = 2.5f
                                    val center = Offset(boxSize.width / 2f, boxSize.height / 2f)
                                    scale = target
                                    offset = clampOffset((center - tap) * (target - 1f), target)
                                }
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            val oldScale = scale
                            val newScale = (oldScale * zoom).coerceIn(1f, 6f)
                            val k = newScale / oldScale
                            val center = Offset(boxSize.width / 2f, boxSize.height / 2f)
                            val c = centroid - center
                            val next = if (newScale > 1f) (offset - c) * k + c + pan else Offset.Zero
                            scale = newScale
                            offset = clampOffset(next, newScale)
                        }
                    }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
                contentAlignment = Alignment.Center
            ) {
                content()
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color(0xC8000000))
                    .padding(horizontal = 12.dp, vertical = 12.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = MonoColors.PureWhite,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "تكبير بأصبعين أو نقر مزدوج • ${(scale * 100).roundToInt()}%",
                        color = MonoColors.WhiteSecondary,
                        fontSize = 10.sp
                    )
                }
                if (scale > 1.05f) {
                    GlassSecondaryButton(onClick = { scale = 1f; offset = Offset.Zero }) {
                        Icon(Icons.Default.Refresh, "إعادة", modifier = Modifier.size(15.dp))
                    }
                }
                if (onSavePng != null) {
                    GlassSecondaryButton(onClick = onSavePng) {
                        Icon(Icons.Default.Download, "حفظ", modifier = Modifier.size(15.dp))
                    }
                }
                if (onCopy != null) {
                    GlassSecondaryButton(onClick = onCopy) {
                        Icon(Icons.Default.ContentCopy, "نسخ", modifier = Modifier.size(15.dp))
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(MonoColors.PureWhite)
                ) {
                    Icon(Icons.Default.Close, "إغلاق", tint = MonoColors.PureBlack, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun VisualCardHeader(
    badge: String,
    title: String,
    onZoom: (() -> Unit)? = null,
    onSave: (() -> Unit)? = null,
    onViewCode: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    extraIcon: (@Composable () -> Unit)? = null
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0x1EFFFFFF))
            .padding(horizontal = 10.dp, vertical = 7.dp)
    ) {
        Surface(color = Color(0x2E7CE8FF), shape = RoundedCornerShape(6.dp)) {
            Text(
                text = badge,
                color = Color(0xFF7CE8FF),
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
        Spacer(Modifier.width(7.dp))
        Text(
            text = title,
            color = MonoColors.PureWhite,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (extraIcon != null) {
            extraIcon()
            Spacer(Modifier.width(4.dp))
        }
        if (onZoom != null) {
            MiniHeaderIcon(Icons.Default.Fullscreen, "تكبير", onZoom)
        }
        if (onSave != null) {
            MiniHeaderIcon(Icons.Default.Download, "حفظ", onSave)
        }
        if (onViewCode != null) {
            MiniHeaderIcon(Icons.Default.Code, "المصدر", onViewCode)
        }
        if (onCopy != null) {
            MiniHeaderIcon(Icons.Default.ContentCopy, "نسخ", onCopy)
        }
    }
}

@Composable
private fun MiniHeaderIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .padding(start = 4.dp)
            .size(26.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MonoColors.GlassFrostMid)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, desc, tint = MonoColors.PureWhite, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun StreamingVisualPlaceholder(label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xD90B0E14))
            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
            .padding(14.dp)
    ) {
        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Color(0xFF7CE8FF))
        Spacer(Modifier.width(10.dp))
        Text(label, color = MonoColors.WhiteSecondary, fontSize = 12.sp)
    }
}

// =====================================================================
// 1) جداول Markdown الزجاجية التفاعلية
// =====================================================================
@Composable
fun MarkdownTableCard(
    headers: List<String>,
    alignments: List<TableAlign>,
    rows: List<List<String>>,
    onCopyCsv: (String) -> Unit,
    onToast: (String) -> Unit
) {
    var showZoom by remember { mutableStateOf(false) }

    val csvText = remember(headers, rows) {
        buildString {
            appendLine(headers.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
            rows.forEach { r ->
                appendLine(r.joinToString(",") { "\"${it.replace("\"", "\"\"")}\"" })
            }
        }.trim()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xEB0B0D12))
            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
    ) {
        VisualCardHeader(
            badge = "جدول",
            title = "${headers.size} أعمدة • ${rows.size} صفوف",
            onZoom = { showZoom = true },
            onCopy = {
                onCopyCsv(csvText)
                onToast("تم نسخ الجدول بصيغة CSV ✓")
            },
            extraIcon = {
                Icon(Icons.Default.TableChart, null, tint = MonoColors.WhiteSecondary, modifier = Modifier.size(14.dp))
            }
        )
        TableContentView(headers = headers, alignments = alignments, rows = rows, modifier = Modifier.fillMaxWidth())
    }

    if (showZoom) {
        ZoomableCanvasDialog(
            title = "معاينة الجدول الكامل (${rows.size} صف)",
            onCopy = { onCopyCsv(csvText); onToast("تم نسخ CSV ✓") },
            onDismiss = { showZoom = false }
        ) {
            Box(
                modifier = Modifier
                    .padding(16.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xF50B0D12))
                    .border(1.dp, MonoColors.BorderBright, RoundedCornerShape(14.dp))
            ) {
                TableContentView(headers = headers, alignments = alignments, rows = rows)
            }
        }
    }
}

@Composable
private fun TableContentView(
    headers: List<String>,
    alignments: List<TableAlign>,
    rows: List<List<String>>,
    modifier: Modifier = Modifier
) {
    val hScroll = rememberScrollState()
    val colCount = maxOf(headers.size, rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)

    Column(modifier = modifier.horizontalScroll(hScroll)) {
        // الرأس
        Row(modifier = Modifier.background(Color(0x287CE8FF))) {
            for (c in 0 until colCount) {
                val cellText = headers.getOrNull(c).orEmpty()
                val align = when (alignments.getOrNull(c) ?: TableAlign.START) {
                    TableAlign.CENTER -> TextAlign.Center
                    TableAlign.END -> TextAlign.End
                    TableAlign.START -> TextAlign.Start
                }
                Text(
                    text = cellText,
                    color = MonoColors.PureWhite,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = align,
                    modifier = Modifier
                        .widthIn(min = 84.dp, max = 210.dp)
                        .border(0.5.dp, MonoColors.BorderHairline)
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                )
            }
        }
        HorizontalDivider(color = MonoColors.BorderSoft, thickness = 1.dp)
        // الصفوف
        rows.forEachIndexed { rIdx, row ->
            val bg = if (rIdx % 2 == 1) Color(0x0DFFFFFF) else Color.Transparent
            Row(modifier = Modifier.background(bg)) {
                for (c in 0 until colCount) {
                    val cellText = row.getOrNull(c).orEmpty()
                    val align = when (alignments.getOrNull(c) ?: TableAlign.START) {
                        TableAlign.CENTER -> TextAlign.Center
                        TableAlign.END -> TextAlign.End
                        TableAlign.START -> TextAlign.Start
                    }
                    Text(
                        text = cellText,
                        color = MonoColors.WhiteSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        textAlign = align,
                        modifier = Modifier
                            .widthIn(min = 84.dp, max = 210.dp)
                            .border(0.5.dp, MonoColors.BorderHairline)
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }
            }
        }
    }
}

// =====================================================================
// 2) الرسوم البيانية التفاعلية (bar / horizontal_bar / line / area / pie / donut / radar / scatter / progress)
// =====================================================================
private data class ChartSeries(
    val name: String,
    val values: List<Float>,
    val color: Int
)

private data class ChartSpec(
    val type: String,
    val title: String,
    val labels: List<String>,
    val series: List<ChartSeries>,
    val scatterPoints: List<Triple<Float, Float, String>> = emptyList(),
    val unit: String = ""
)

private fun parseChartSpec(rawJson: String): ChartSpec? {
    val root = runCatching { visualJson.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
    val type = root["type"].asStr("bar").lowercase(Locale.US).trim()
    val title = root["title"].asStr("رسم بياني")
    val unit = root["unit"].asStr("")
    val labels = mutableListOf<String>()
    root["labels"]?.let { el ->
        if (el is JsonArray) el.forEach { labels.add(it.asStr("")) }
    }

    val seriesList = mutableListOf<ChartSeries>()
    val rawSeries = root["series"] as? JsonArray
    if (rawSeries != null && rawSeries.isNotEmpty()) {
        rawSeries.forEachIndexed { idx, sEl ->
            val so = sEl as? JsonObject ?: return@forEachIndexed
            val sName = so["name"].asStr("سلسلة ${idx + 1}")
            val vals = (so["values"] as? JsonArray ?: so["data"] as? JsonArray)
                ?.mapNotNull { it.asFloatOrNull() }.orEmpty()
            val col = parseColorSafe(so["color"]?.asStr(), CHART_PALETTE[idx % CHART_PALETTE.size])
            if (vals.isNotEmpty()) seriesList.add(ChartSeries(sName, vals, col))
        }
    }

    val rawItems = root["items"] as? JsonArray ?: root["data"] as? JsonArray
    val scatterPts = mutableListOf<Triple<Float, Float, String>>()
    if (type == "scatter" && rawItems != null) {
        rawItems.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val x = o["x"].asFloatOrNull() ?: return@forEach
            val y = o["y"].asFloatOrNull() ?: return@forEach
            scatterPts.add(Triple(x, y, o["label"].asStr("")))
        }
    } else if (seriesList.isEmpty() && rawItems != null && rawItems.isNotEmpty()) {
        val vals = mutableListOf<Float>()
        var allNumbers = true
        rawItems.forEachIndexed { i, el ->
            if (el is JsonObject) {
                allNumbers = false
                val lbl = el["label"].asStr(el["name"].asStr("#${i + 1}"))
                val v = el["value"].asFloatOrNull() ?: el["y"].asFloatOrNull() ?: 0f
                if (labels.size <= i) labels.add(lbl)
                vals.add(v)
            } else {
                val f = el.asFloatOrNull()
                if (f != null) vals.add(f)
            }
        }
        if (vals.isNotEmpty()) {
            seriesList.add(ChartSeries(root["name"].asStr(title), vals, CHART_PALETTE[0]))
        }
        if (allNumbers && labels.isEmpty()) {
            vals.indices.forEach { labels.add("${it + 1}") }
        }
    }

    val fallbackVals = root["values"] as? JsonArray
    if (seriesList.isEmpty() && fallbackVals != null) {
        val vals = fallbackVals.mapNotNull { it.asFloatOrNull() }
        if (vals.isNotEmpty()) seriesList.add(ChartSeries(title, vals, CHART_PALETTE[0]))
    }

    if (seriesList.isEmpty() && scatterPts.isEmpty()) return null
    val neededLabels = seriesList.maxOfOrNull { it.values.size } ?: 0
    while (labels.size < neededLabels) labels.add("${labels.size + 1}")
    return ChartSpec(type = type, title = title, labels = labels, series = seriesList, scatterPoints = scatterPts, unit = unit)
}

@Composable
fun ChartBlockCard(
    jsonCode: String,
    isComplete: Boolean,
    onCopy: () -> Unit,
    onViewCode: () -> Unit,
    onToast: (String) -> Unit
) {
    if (!isComplete) {
        StreamingVisualPlaceholder("جاري رسم الرسم البياني...")
        return
    }
    val context = LocalContext.current
    val spec = remember(jsonCode) { parseChartSpec(jsonCode) }
    var showZoom by remember { mutableStateOf(false) }

    if (spec == null) {
        CodeFallbackCard("CHART JSON (تعذر التحليل)", jsonCode, onCopy, onViewCode)
        return
    }

    fun exportPng() {
        runCatching {
            val bmp = Bitmap.createBitmap(1280, 860, Bitmap.Config.ARGB_8888)
            drawChartOnNativeCanvas(AndroidCanvas(bmp), 1280f, 860f, spec)
            val ok = FileUtils.saveBitmapToGallery(context, bmp, "monolith_chart_${System.currentTimeMillis()}.png")
            bmp.recycle()
            onToast(if (ok) "تم حفظ الرسم البياني في المعرض (Pictures/MonolithBot) ✓" else "فشل حفظ الصورة")
        }.onFailure { onToast("خطأ أثناء تصدير الرسم: ${it.message}") }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0B0E14))
            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
    ) {
        VisualCardHeader(
            badge = spec.type.uppercase(Locale.US),
            title = spec.title,
            onZoom = { showZoom = true },
            onSave = { exportPng() },
            onViewCode = onViewCode,
            onCopy = onCopy
        )
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(255.dp)
                .clickable { showZoom = true }
        ) {
            drawChartOnNativeCanvas(drawContext.canvas.nativeCanvas, size.width, size.height, spec)
        }
    }

    if (showZoom) {
        ZoomableCanvasDialog(
            title = spec.title,
            onSavePng = { exportPng() },
            onCopy = onCopy,
            onDismiss = { showZoom = false }
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth(0.95f)
                    .height(340.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .border(1.dp, MonoColors.BorderBright, RoundedCornerShape(16.dp))
            ) {
                drawChartOnNativeCanvas(drawContext.canvas.nativeCanvas, size.width, size.height, spec)
            }
        }
    }
}

private fun drawChartOnNativeCanvas(canvas: AndroidCanvas, w: Float, h: Float, spec: ChartSpec) {
    canvas.drawColor(AndroidColor.parseColor("#0B0E14"))
    val scaleFactor = (w / 760f).coerceIn(0.65f, 1.9f)

    val titlePaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.WHITE
        textSize = 24f * scaleFactor
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = AndroidPaint.Align.CENTER
    }
    val labelPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.parseColor("#CBD5E1")
        textSize = 16f * scaleFactor
        textAlign = AndroidPaint.Align.CENTER
    }
    val valuePaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.WHITE
        textSize = 15f * scaleFactor
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = AndroidPaint.Align.CENTER
    }
    val gridPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.parseColor("#24FFFFFF")
        strokeWidth = 1.2f * scaleFactor
        style = AndroidPaint.Style.STROKE
    }
    val axisPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        color = AndroidColor.parseColor("#66FFFFFF")
        strokeWidth = 1.8f * scaleFactor
    }

    val topPad = 48f * scaleFactor
    canvas.drawText(spec.title, w / 2f, 30f * scaleFactor, titlePaint)

    when (spec.type) {
        "pie", "donut", "doughnut" -> {
            val vals = spec.series.first().values
            val total = vals.sumOf { it.toDouble().coerceAtLeast(0.0) }.toFloat().coerceAtLeast(0.001f)
            val isDonut = spec.type != "pie"
            val radius = minOf(w * 0.25f, (h - topPad - 20f * scaleFactor) * 0.42f).coerceAtLeast(30f)
            val cx = w * 0.34f
            val cy = topPad + (h - topPad) * 0.50f
            val rect = AndroidRectF(cx - radius, cy - radius, cx + radius, cy + radius)
            var startAngle = -90f
            val slicePaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
            vals.forEachIndexed { idx, v ->
                val safeV = v.coerceAtLeast(0f)
                val sweep = (safeV / total) * 360f
                slicePaint.color = CHART_PALETTE[idx % CHART_PALETTE.size]
                canvas.drawArc(rect, startAngle, sweep, true, slicePaint)
                startAngle += sweep
            }
            if (isDonut) {
                slicePaint.color = AndroidColor.parseColor("#0B0E14")
                canvas.drawCircle(cx, cy, radius * 0.54f, slicePaint)
                valuePaint.textSize = 20f * scaleFactor
                canvas.drawText(fmtNum(total) + spec.unit, cx, cy + 6f * scaleFactor, valuePaint)
            }
            // وسيلة الإيضاح (Legend)
            val legX = w * 0.62f
            var legY = topPad + 24f * scaleFactor
            val rowH = 26f * scaleFactor
            labelPaint.textAlign = AndroidPaint.Align.LEFT
            vals.take(10).forEachIndexed { idx, v ->
                if (legY < h - 14f * scaleFactor) {
                    slicePaint.color = CHART_PALETTE[idx % CHART_PALETTE.size]
                    canvas.drawRoundRect(AndroidRectF(legX, legY - 12f * scaleFactor, legX + 14f * scaleFactor, legY + 2f * scaleFactor), 4f, 4f, slicePaint)
                    val pct = (v.coerceAtLeast(0f) / total * 100f).roundToInt()
                    val txt = "${spec.labels.getOrNull(idx).orEmpty().take(18)} ($pct%)"
                    canvas.drawText(txt, legX + 22f * scaleFactor, legY, labelPaint)
                    legY += rowH
                }
            }
        }

        "horizontal_bar", "hbar", "progress" -> {
            val vals = spec.series.first().values
            val maxV = if (spec.type == "progress") 100f else (vals.maxOrNull() ?: 1f).coerceAtLeast(1f)
            val padX = 24f * scaleFactor
            val labelW = w * 0.28f
            val barMaxW = (w - padX * 2 - labelW - 60f * scaleFactor).coerceAtLeast(40f)
            val count = vals.size.coerceAtLeast(1)
            val slotH = ((h - topPad - 20f * scaleFactor) / count).coerceAtMost(48f * scaleFactor)
            val barH = slotH * 0.56f
            val barPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
            val trackPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#1FFFFFFF") }

            vals.forEachIndexed { i, v ->
                val y = topPad + 12f * scaleFactor + i * slotH
                val barLeft = padX + labelW
                val ratio = (v.coerceAtLeast(0f) / maxV).coerceIn(0f, 1f)
                labelPaint.textAlign = AndroidPaint.Align.RIGHT
                canvas.drawText(spec.labels.getOrNull(i).orEmpty().take(16), barLeft - 10f * scaleFactor, y + barH * 0.72f, labelPaint)
                canvas.drawRoundRect(AndroidRectF(barLeft, y, barLeft + barMaxW, y + barH), 8f, 8f, trackPaint)
                barPaint.color = CHART_PALETTE[i % CHART_PALETTE.size]
                canvas.drawRoundRect(AndroidRectF(barLeft, y, barLeft + maxOf(6f, barMaxW * ratio), y + barH), 8f, 8f, barPaint)
                valuePaint.textAlign = AndroidPaint.Align.LEFT
                canvas.drawText(fmtNum(v) + spec.unit, barLeft + barMaxW + 8f * scaleFactor, y + barH * 0.72f, valuePaint)
            }
        }

        "radar" -> {
            val n = maxOf(3, spec.labels.size)
            val maxV = spec.series.flatMap { it.values }.maxOrNull()?.coerceAtLeast(1f) ?: 100f
            val cx = w / 2f
            val cy = topPad + (h - topPad) * 0.52f
            val radius = minOf(w, h - topPad) * 0.34f
            for (lvl in 1..4) {
                val r = radius * (lvl / 4f)
                val p = AndroidPath()
                for (i in 0 until n) {
                    val ang = -PI / 2 + i * (2 * PI / n)
                    val x = cx + (r * cos(ang)).toFloat()
                    val y = cy + (r * sin(ang)).toFloat()
                    if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                p.close()
                canvas.drawPath(p, gridPaint)
            }
            for (i in 0 until n) {
                val ang = -PI / 2 + i * (2 * PI / n)
                val ex = cx + (radius * cos(ang)).toFloat()
                val ey = cy + (radius * sin(ang)).toFloat()
                canvas.drawLine(cx, cy, ex, ey, gridPaint)
                val lx = cx + ((radius + 22f * scaleFactor) * cos(ang)).toFloat()
                val ly = cy + ((radius + 22f * scaleFactor) * sin(ang)).toFloat() + 5f * scaleFactor
                canvas.drawText(spec.labels.getOrNull(i).orEmpty().take(12), lx, ly, labelPaint)
            }
            spec.series.forEach { s ->
                val poly = AndroidPath()
                for (i in 0 until n) {
                    val v = s.values.getOrElse(i) { 0f }.coerceAtLeast(0f)
                    val r = radius * (v / maxV).coerceIn(0f, 1f)
                    val ang = -PI / 2 + i * (2 * PI / n)
                    val x = cx + (r * cos(ang)).toFloat()
                    val y = cy + (r * sin(ang)).toFloat()
                    if (i == 0) poly.moveTo(x, y) else poly.lineTo(x, y)
                }
                poly.close()
                val fillP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = s.color
                    alpha = 65
                    style = AndroidPaint.Style.FILL
                }
                val strokeP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = s.color
                    strokeWidth = 2.6f * scaleFactor
                    style = AndroidPaint.Style.STROKE
                }
                canvas.drawPath(poly, fillP)
                canvas.drawPath(poly, strokeP)
            }
        }

        "scatter" -> {
            val padL = 62f * scaleFactor
            val padR = 28f * scaleFactor
            val padB = 46f * scaleFactor
            val chartW = (w - padL - padR).coerceAtLeast(40f)
            val chartH = (h - topPad - padB).coerceAtLeast(40f)
            val pts = spec.scatterPoints
            val minX = pts.minOfOrNull { it.first } ?: 0f
            val maxX = (pts.maxOfOrNull { it.first } ?: 1f).let { if (it <= minX) minX + 1f else it }
            val minY = pts.minOfOrNull { it.second } ?: 0f
            val maxY = (pts.maxOfOrNull { it.second } ?: 1f).let { if (it <= minY) minY + 1f else it }

            for (g in 0..4) {
                val gy = topPad + chartH * (g / 4f)
                canvas.drawLine(padL, gy, padL + chartW, gy, gridPaint)
                labelPaint.textAlign = AndroidPaint.Align.RIGHT
                canvas.drawText(fmtNum(maxY - (maxY - minY) * (g / 4f)), padL - 8f * scaleFactor, gy + 5f * scaleFactor, labelPaint)
            }
            canvas.drawLine(padL, topPad + chartH, padL + chartW, topPad + chartH, axisPaint)
            canvas.drawLine(padL, topPad, padL, topPad + chartH, axisPaint)
            val dotPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = CHART_PALETTE[0] }
            labelPaint.textAlign = AndroidPaint.Align.CENTER
            pts.forEach { (px, py, lbl) ->
                val sx = padL + ((px - minX) / (maxX - minX)) * chartW
                val sy = topPad + chartH - ((py - minY) / (maxY - minY)) * chartH
                canvas.drawCircle(sx, sy, 6.5f * scaleFactor, dotPaint)
                if (lbl.isNotBlank()) canvas.drawText(lbl.take(10), sx, sy - 10f * scaleFactor, labelPaint)
            }
        }

        else -> {
            // bar, line, area
            val legendH = if (spec.series.size > 1) 24f * scaleFactor else 0f
            val padL = 62f * scaleFactor
            val padR = 24f * scaleFactor
            val padB = 48f * scaleFactor + legendH
            val chartW = (w - padL - padR).coerceAtLeast(40f)
            val chartH = (h - topPad - padB).coerceAtLeast(40f)

            val allVals = spec.series.flatMap { it.values }
            val minV = minOf(0f, allVals.minOrNull() ?: 0f)
            val maxV = (allVals.maxOrNull() ?: 1f).let { if (it <= minV) minV + 1f else it * 1.12f }
            val range = (maxV - minV).coerceAtLeast(1f)

            for (g in 0..4) {
                val frac = g / 4f
                val gy = topPad + chartH * frac
                canvas.drawLine(padL, gy, padL + chartW, gy, gridPaint)
                labelPaint.textAlign = AndroidPaint.Align.RIGHT
                canvas.drawText(fmtNum(maxV - range * frac), padL - 8f * scaleFactor, gy + 5f * scaleFactor, labelPaint)
            }
            val zeroY = topPad + chartH - ((0f - minV) / range) * chartH
            canvas.drawLine(padL, zeroY, padL + chartW, zeroY, axisPaint)

            val count = spec.labels.size.coerceAtLeast(1)
            val slotW = chartW / count

            if (spec.type == "line" || spec.type == "area") {
                spec.series.forEach { s ->
                    val path = AndroidPath()
                    val fillPath = AndroidPath()
                    val coords = mutableListOf<Pair<Float, Float>>()
                    s.values.forEachIndexed { idx, v ->
                        val x = padL + idx * slotW + slotW / 2f
                        val y = topPad + chartH - ((v - minV) / range) * chartH
                        coords.add(x to y)
                        if (idx == 0) {
                            path.moveTo(x, y)
                            fillPath.moveTo(x, zeroY)
                            fillPath.lineTo(x, y)
                        } else {
                            path.lineTo(x, y)
                            fillPath.lineTo(x, y)
                        }
                    }
                    if (spec.type == "area" && coords.isNotEmpty()) {
                        fillPath.lineTo(coords.last().first, zeroY)
                        fillPath.close()
                        val grad = LinearGradient(
                            0f, topPad, 0f, topPad + chartH,
                            AndroidColor.argb(115, AndroidColor.red(s.color), AndroidColor.green(s.color), AndroidColor.blue(s.color)),
                            AndroidColor.TRANSPARENT,
                            Shader.TileMode.CLAMP
                        )
                        val fp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { shader = grad }
                        canvas.drawPath(fillPath, fp)
                    }
                    val lp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                        color = s.color
                        strokeWidth = 3f * scaleFactor
                        style = AndroidPaint.Style.STROKE
                    }
                    canvas.drawPath(path, lp)
                    val dp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = s.color }
                    coords.forEachIndexed { i, (x, y) ->
                        canvas.drawCircle(x, y, 5f * scaleFactor, dp)
                        if (spec.series.size == 1 || coords.size <= 7) {
                            valuePaint.textAlign = AndroidPaint.Align.CENTER
                            canvas.drawText(fmtNum(s.values[i]), x, y - 10f * scaleFactor, valuePaint)
                        }
                    }
                }
            } else {
                // vertical bars
                val sCount = spec.series.size.coerceAtLeast(1)
                val groupW = slotW * 0.72f
                val barW = (groupW / sCount).coerceAtLeast(6f)
                val bp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
                for (i in 0 until count) {
                    val groupStart = padL + i * slotW + (slotW - groupW) / 2f
                    spec.series.forEachIndexed { sIdx, s ->
                        val v = s.values.getOrNull(i) ?: 0f
                        val yVal = topPad + chartH - ((v - minV) / range) * chartH
                        val top = minOf(yVal, zeroY)
                        val bottom = maxOf(yVal, zeroY)
                        val left = groupStart + sIdx * barW + 1f
                        val right = left + barW - 2f
                        bp.color = if (sCount == 1) CHART_PALETTE[i % CHART_PALETTE.size] else s.color
                        canvas.drawRoundRect(AndroidRectF(left, top, right, bottom), 6f, 6f, bp)
                        if (sCount == 1 && count <= 10) {
                            valuePaint.textAlign = AndroidPaint.Align.CENTER
                            canvas.drawText(fmtNum(v), (left + right) / 2f, top - 6f * scaleFactor, valuePaint)
                        }
                    }
                }
            }

            labelPaint.textAlign = AndroidPaint.Align.CENTER
            val step = if (count > 8) (count / 6).coerceAtLeast(2) else 1
            for (i in 0 until count step step) {
                val x = padL + i * slotW + slotW / 2f
                canvas.drawText(spec.labels[i].take(10), x, topPad + chartH + 22f * scaleFactor, labelPaint)
            }

            if (spec.series.size > 1) {
                var lx = padL
                val ly = h - 14f * scaleFactor
                val dotP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG)
                labelPaint.textAlign = AndroidPaint.Align.LEFT
                spec.series.forEach { s ->
                    dotP.color = s.color
                    canvas.drawRoundRect(AndroidRectF(lx, ly - 11f * scaleFactor, lx + 12f * scaleFactor, ly + 1f * scaleFactor), 3f, 3f, dotP)
                    canvas.drawText(s.name.take(14), lx + 17f * scaleFactor, ly, labelPaint)
                    lx += (s.name.take(14).length * 9f + 42f) * scaleFactor
                }
            }
        }
    }
}

// =====================================================================
// 3) جميع الأشكال الهندسية والمخططات (geometry / shapes / diagram)
// =====================================================================
private data class GeometrySpec(
    val title: String,
    val width: Float,
    val height: Float,
    val background: Int,
    val showGrid: Boolean,
    val showAxes: Boolean,
    val shapes: List<JsonObject>
)

private fun parseGeometrySpec(rawJson: String): GeometrySpec? {
    val root = runCatching { visualJson.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return null
    val shapesArr = root["shapes"] as? JsonArray ?: root["elements"] as? JsonArray ?: return null
    val shapes = shapesArr.mapNotNull { it as? JsonObject }
    if (shapes.isEmpty()) return null
    return GeometrySpec(
        title = root["title"].asStr("رسم هندسي"),
        width = (root["width"].asFloatOrNull() ?: 400f).coerceAtLeast(100f),
        height = (root["height"].asFloatOrNull() ?: 300f).coerceAtLeast(100f),
        background = parseColorSafe(root["background"]?.asStr(), AndroidColor.parseColor("#0B0E14")),
        showGrid = root["showGrid"]?.jsonPrimitive?.booleanOrNull ?: true,
        showAxes = root["showAxes"]?.jsonPrimitive?.booleanOrNull ?: false,
        shapes = shapes
    )
}

@Composable
fun GeometryBlockCard(
    jsonCode: String,
    isComplete: Boolean,
    onCopy: () -> Unit,
    onViewCode: () -> Unit,
    onToast: (String) -> Unit
) {
    if (!isComplete) {
        StreamingVisualPlaceholder("جاري رسم الأشكال الهندسية...")
        return
    }
    val context = LocalContext.current
    val spec = remember(jsonCode) { parseGeometrySpec(jsonCode) }
    var showZoom by remember { mutableStateOf(false) }

    if (spec == null) {
        CodeFallbackCard("GEOMETRY JSON (تعذر التحليل)", jsonCode, onCopy, onViewCode)
        return
    }

    fun exportPng() {
        runCatching {
            val bmp = Bitmap.createBitmap(1280, 960, Bitmap.Config.ARGB_8888)
            drawGeometryOnNativeCanvas(AndroidCanvas(bmp), 1280f, 960f, spec)
            val ok = FileUtils.saveBitmapToGallery(context, bmp, "monolith_geometry_${System.currentTimeMillis()}.png")
            bmp.recycle()
            onToast(if (ok) "تم حفظ الرسم الهندسي في المعرض ✓" else "فشل حفظ الصورة")
        }.onFailure { onToast("تعذر التصدير: ${it.message}") }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(spec.background))
            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
    ) {
        VisualCardHeader(
            badge = "هندسة",
            title = spec.title,
            onZoom = { showZoom = true },
            onSave = { exportPng() },
            onViewCode = onViewCode,
            onCopy = onCopy
        )
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(255.dp)
                .clickable { showZoom = true }
        ) {
            drawGeometryOnNativeCanvas(drawContext.canvas.nativeCanvas, size.width, size.height, spec)
        }
    }

    if (showZoom) {
        ZoomableCanvasDialog(
            title = spec.title,
            onSavePng = { exportPng() },
            onCopy = onCopy,
            onDismiss = { showZoom = false }
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth(0.95f)
                    .height(360.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .border(1.dp, MonoColors.BorderBright, RoundedCornerShape(16.dp))
            ) {
                drawGeometryOnNativeCanvas(drawContext.canvas.nativeCanvas, size.width, size.height, spec)
            }
        }
    }
}

private fun drawGeometryOnNativeCanvas(canvas: AndroidCanvas, viewW: Float, viewH: Float, spec: GeometrySpec) {
    canvas.drawColor(spec.background)
    val pad = minOf(viewW, viewH) * 0.08f
    val s = minOf((viewW - pad * 2) / spec.width, (viewH - pad * 2) / spec.height).coerceAtLeast(0.1f)
    val offX = (viewW - spec.width * s) / 2f
    val offY = (viewH - spec.height * s) / 2f
    fun tx(x: Float) = offX + x * s
    fun ty(y: Float) = offY + y * s

    if (spec.showGrid) {
        val gp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.parseColor("#18FFFFFF")
            strokeWidth = 1f
        }
        val step = (maxOf(spec.width, spec.height) / 10f).coerceAtLeast(20f)
        var gx = 0f
        while (gx <= spec.width + 0.1f) {
            canvas.drawLine(tx(gx), ty(0f), tx(gx), ty(spec.height), gp)
            gx += step
        }
        var gy = 0f
        while (gy <= spec.height + 0.1f) {
            canvas.drawLine(tx(0f), ty(gy), tx(spec.width), ty(gy), gp)
            gy += step
        }
    }

    if (spec.showAxes) {
        val ap = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.parseColor("#77FFFFFF")
            strokeWidth = 2f
        }
        canvas.drawLine(tx(0f), ty(spec.height / 2f), tx(spec.width), ty(spec.height / 2f), ap)
        canvas.drawLine(tx(spec.width / 2f), ty(0f), tx(spec.width / 2f), ty(spec.height), ap)
    }

    fun makeStroke(obj: JsonObject, fallbackCol: Int): AndroidPaint {
        val col = parseColorSafe(obj["stroke"]?.asStr(obj["color"]?.asStr("")), fallbackCol)
        val sw = (obj["strokeWidth"].asFloatOrNull() ?: 2.4f) * s.coerceIn(0.6f, 2.2f)
        val dashed = obj["dashed"]?.jsonPrimitive?.booleanOrNull == true
        return AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = col
            strokeWidth = sw
            style = AndroidPaint.Style.STROKE
            if (dashed) pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
        }
    }

    fun makeFill(obj: JsonObject): AndroidPaint? {
        val rawFill = obj["fill"]?.asStr().orEmpty()
        if (rawFill.isBlank() || rawFill.equals("none", true) || rawFill.equals("transparent", true)) return null
        val col = parseColorSafe(rawFill, AndroidColor.TRANSPARENT)
        if (col == AndroidColor.TRANSPARENT) return null
        val op = (obj["opacity"].asFloatOrNull() ?: 1f).coerceIn(0.05f, 1f)
        return AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = col
            alpha = (AndroidColor.alpha(col) * op).roundToInt().coerceIn(10, 255)
            style = AndroidPaint.Style.FILL
        }
    }

    fun drawLabel(obj: JsonObject, cx: Float, cy: Float) {
        val lbl = obj["label"]?.asStr().orEmpty()
        if (lbl.isBlank()) return
        val lp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = parseColorSafe(obj["labelColor"]?.asStr(), AndroidColor.WHITE)
            textSize = (obj["fontSize"].asFloatOrNull() ?: 14f) * s.coerceIn(0.85f, 1.8f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = AndroidPaint.Align.CENTER
        }
        canvas.drawText(lbl, cx, cy + lp.textSize * 0.35f, lp)
    }

    spec.shapes.forEach { o ->
        val t = o["type"].asStr("").lowercase(Locale.US).trim()
        val fillP = makeFill(o)
        val strokeP = makeStroke(o, AndroidColor.parseColor("#7CE8FF"))

        when (t) {
            "line" -> {
                val x1 = tx(o["x1"].asFloatOrNull() ?: 0f)
                val y1 = ty(o["y1"].asFloatOrNull() ?: 0f)
                val x2 = tx(o["x2"].asFloatOrNull() ?: spec.width)
                val y2 = ty(o["y2"].asFloatOrNull() ?: spec.height)
                canvas.drawLine(x1, y1, x2, y2, strokeP)
                drawLabel(o, (x1 + x2) / 2f, (y1 + y2) / 2f - 10f)
            }

            "arrow" -> {
                val x1 = tx(o["x1"].asFloatOrNull() ?: 0f)
                val y1 = ty(o["y1"].asFloatOrNull() ?: 0f)
                val x2 = tx(o["x2"].asFloatOrNull() ?: 100f)
                val y2 = ty(o["y2"].asFloatOrNull() ?: 100f)
                canvas.drawLine(x1, y1, x2, y2, strokeP)
                drawArrowHead(canvas, x1, y1, x2, y2, strokeP.color, 13f * s.coerceIn(0.7f, 1.6f))
                drawLabel(o, (x1 + x2) / 2f, (y1 + y2) / 2f - 10f)
            }

            "rect", "square", "rounded_rect" -> {
                val x = tx(o["x"].asFloatOrNull() ?: 50f)
                val y = ty(o["y"].asFloatOrNull() ?: 50f)
                val w = (o["w"].asFloatOrNull() ?: o["width"].asFloatOrNull() ?: 80f) * s
                val h = (o["h"].asFloatOrNull() ?: o["height"].asFloatOrNull() ?: (if (t == "square") w / s else 60f)) * s
                val rx = (o["rx"].asFloatOrNull() ?: o["radius"].asFloatOrNull() ?: if (t == "rounded_rect") 12f else 0f) * s
                val rect = AndroidRectF(x, y, x + w, y + h)
                if (fillP != null) canvas.drawRoundRect(rect, rx, rx, fillP)
                canvas.drawRoundRect(rect, rx, rx, strokeP)
                drawLabel(o, rect.centerX(), rect.centerY())
            }

            "circle" -> {
                val cx = tx(o["cx"].asFloatOrNull() ?: o["x"].asFloatOrNull() ?: spec.width / 2f)
                val cy = ty(o["cy"].asFloatOrNull() ?: o["y"].asFloatOrNull() ?: spec.height / 2f)
                val r = (o["r"].asFloatOrNull() ?: o["radius"].asFloatOrNull() ?: 45f) * s
                if (fillP != null) canvas.drawCircle(cx, cy, r, fillP)
                canvas.drawCircle(cx, cy, r, strokeP)
                drawLabel(o, cx, cy)
            }

            "ellipse", "oval" -> {
                val cx = tx(o["cx"].asFloatOrNull() ?: o["x"].asFloatOrNull() ?: spec.width / 2f)
                val cy = ty(o["cy"].asFloatOrNull() ?: o["y"].asFloatOrNull() ?: spec.height / 2f)
                val rx = (o["rx"].asFloatOrNull() ?: 60f) * s
                val ry = (o["ry"].asFloatOrNull() ?: 35f) * s
                val rect = AndroidRectF(cx - rx, cy - ry, cx + rx, cy + ry)
                if (fillP != null) canvas.drawOval(rect, fillP)
                canvas.drawOval(rect, strokeP)
                drawLabel(o, cx, cy)
            }

            "triangle" -> {
                val pts = parsePointList(o["points"])
                val p = AndroidPath()
                if (pts.size >= 3) {
                    p.moveTo(tx(pts[0].first), ty(pts[0].second))
                    p.lineTo(tx(pts[1].first), ty(pts[1].second))
                    p.lineTo(tx(pts[2].first), ty(pts[2].second))
                    p.close()
                    if (fillP != null) canvas.drawPath(p, fillP)
                    canvas.drawPath(p, strokeP)
                    drawLabel(o, tx((pts[0].first + pts[1].first + pts[2].first) / 3f), ty((pts[0].second + pts[1].second + pts[2].second) / 3f))
                } else {
                    val x1 = tx(o["x1"].asFloatOrNull() ?: 120f); val y1 = ty(o["y1"].asFloatOrNull() ?: 220f)
                    val x2 = tx(o["x2"].asFloatOrNull() ?: 280f); val y2 = ty(o["y2"].asFloatOrNull() ?: 220f)
                    val x3 = tx(o["x3"].asFloatOrNull() ?: 200f); val y3 = ty(o["y3"].asFloatOrNull() ?: 70f)
                    p.moveTo(x1, y1); p.lineTo(x2, y2); p.lineTo(x3, y3); p.close()
                    if (fillP != null) canvas.drawPath(p, fillP)
                    canvas.drawPath(p, strokeP)
                    drawLabel(o, (x1 + x2 + x3) / 3f, (y1 + y2 + y3) / 3f)
                }
            }

            "polygon" -> {
                val pts = parsePointList(o["points"])
                if (pts.size >= 3) {
                    val p = AndroidPath()
                    pts.forEachIndexed { idx, (px, py) ->
                        if (idx == 0) p.moveTo(tx(px), ty(py)) else p.lineTo(tx(px), ty(py))
                    }
                    p.close()
                    if (fillP != null) canvas.drawPath(p, fillP)
                    canvas.drawPath(p, strokeP)
                    val avgX = pts.map { tx(it.first) }.average().toFloat()
                    val avgY = pts.map { ty(it.second) }.average().toFloat()
                    drawLabel(o, avgX, avgY)
                }
            }

            "diamond", "rhombus" -> {
                val cx = tx(o["cx"].asFloatOrNull() ?: o["x"].asFloatOrNull() ?: spec.width / 2f)
                val cy = ty(o["cy"].asFloatOrNull() ?: o["y"].asFloatOrNull() ?: spec.height / 2f)
                val hw = ((o["w"].asFloatOrNull() ?: o["width"].asFloatOrNull() ?: 90f) * s) / 2f
                val hh = ((o["h"].asFloatOrNull() ?: o["height"].asFloatOrNull() ?: 60f) * s) / 2f
                val p = AndroidPath().apply {
                    moveTo(cx, cy - hh); lineTo(cx + hw, cy); lineTo(cx, cy + hh); lineTo(cx - hw, cy); close()
                }
                if (fillP != null) canvas.drawPath(p, fillP)
                canvas.drawPath(p, strokeP)
                drawLabel(o, cx, cy)
            }

            "star" -> {
                val cx = tx(o["cx"].asFloatOrNull() ?: o["x"].asFloatOrNull() ?: spec.width / 2f)
                val cy = ty(o["cy"].asFloatOrNull() ?: o["y"].asFloatOrNull() ?: spec.height / 2f)
                val outerR = (o["outerR"].asFloatOrNull() ?: o["r"].asFloatOrNull() ?: 55f) * s
                val innerR = (o["innerR"].asFloatOrNull() ?: (outerR / s) * 0.45f) * s
                val spikes = (o["spikes"]?.jsonPrimitive?.intOrNull ?: 5).coerceIn(3, 16)
                val p = AndroidPath()
                for (i in 0 until spikes * 2) {
                    val r = if (i % 2 == 0) outerR else innerR
                    val ang = -PI / 2 + i * (PI / spikes)
                    val px = cx + (r * cos(ang)).toFloat()
                    val py = cy + (r * sin(ang)).toFloat()
                    if (i == 0) p.moveTo(px, py) else p.lineTo(px, py)
                }
                p.close()
                if (fillP != null) canvas.drawPath(p, fillP)
                canvas.drawPath(p, strokeP)
                drawLabel(o, cx, cy)
            }

            "arc" -> {
                val cx = tx(o["cx"].asFloatOrNull() ?: spec.width / 2f)
                val cy = ty(o["cy"].asFloatOrNull() ?: spec.height / 2f)
                val r = (o["r"].asFloatOrNull() ?: o["radius"].asFloatOrNull() ?: 50f) * s
                val start = o["startAngle"].asFloatOrNull() ?: 0f
                val sweep = o["sweepAngle"].asFloatOrNull() ?: 120f
                canvas.drawArc(AndroidRectF(cx - r, cy - r, cx + r, cy + r), start, sweep, false, strokeP)
            }

            "bezier", "curve" -> {
                val p = AndroidPath().apply {
                    moveTo(tx(o["x1"].asFloatOrNull() ?: 20f), ty(o["y1"].asFloatOrNull() ?: 200f))
                    cubicTo(
                        tx(o["cx1"].asFloatOrNull() ?: 120f), ty(o["cy1"].asFloatOrNull() ?: 50f),
                        tx(o["cx2"].asFloatOrNull() ?: 260f), ty(o["cy2"].asFloatOrNull() ?: 250f),
                        tx(o["x2"].asFloatOrNull() ?: 360f), ty(o["y2"].asFloatOrNull() ?: 100f)
                    )
                }
                canvas.drawPath(p, strokeP)
            }

            "angle" -> {
                val vx = tx(o["vx"].asFloatOrNull() ?: o["x"].asFloatOrNull() ?: 120f)
                val vy = ty(o["vy"].asFloatOrNull() ?: o["y"].asFloatOrNull() ?: 200f)
                val r = (o["r"].asFloatOrNull() ?: 45f) * s
                val a1 = o["startAngle"].asFloatOrNull() ?: 0f
                val sweep = o["sweepAngle"].asFloatOrNull() ?: 60f
                canvas.drawArc(AndroidRectF(vx - r, vy - r, vx + r, vy + r), -a1 - sweep, sweep, false, strokeP)
                drawLabel(o, vx + r * 1.15f, vy - r * 0.45f)
            }

            "point", "dot" -> {
                val cx = tx(o["x"].asFloatOrNull() ?: spec.width / 2f)
                val cy = ty(o["y"].asFloatOrNull() ?: spec.height / 2f)
                val r = (o["r"].asFloatOrNull() ?: 5f) * s.coerceIn(0.8f, 1.8f)
                val dp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = parseColorSafe(o["color"]?.asStr(o["fill"]?.asStr("")), AndroidColor.WHITE)
                }
                canvas.drawCircle(cx, cy, r, dp)
                drawLabel(o, cx, cy - r - 10f)
            }

            "text" -> {
                val cx = tx(o["x"].asFloatOrNull() ?: spec.width / 2f)
                val cy = ty(o["y"].asFloatOrNull() ?: spec.height / 2f)
                val txt = o["text"].asStr(o["label"].asStr(""))
                val tp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = parseColorSafe(o["color"]?.asStr(), AndroidColor.WHITE)
                    textSize = (o["fontSize"].asFloatOrNull() ?: 16f) * s.coerceIn(0.85f, 2f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textAlign = when (o["align"].asStr("center").lowercase(Locale.US)) {
                        "left" -> AndroidPaint.Align.LEFT
                        "right" -> AndroidPaint.Align.RIGHT
                        else -> AndroidPaint.Align.CENTER
                    }
                }
                canvas.drawText(txt, cx, cy, tp)
            }
        }
    }
}

private fun parsePointList(el: JsonElement?): List<Pair<Float, Float>> {
    val arr = el as? JsonArray ?: return emptyList()
    return arr.mapNotNull { item ->
        when (item) {
            is JsonArray -> {
                val x = item.getOrNull(0).asFloatOrNull()
                val y = item.getOrNull(1).asFloatOrNull()
                if (x != null && y != null) x to y else null
            }
            is JsonObject -> {
                val x = item["x"].asFloatOrNull()
                val y = item["y"].asFloatOrNull()
                if (x != null && y != null) x to y else null
            }
            else -> null
        }
    }
}

private fun drawArrowHead(canvas: AndroidCanvas, x1: Float, y1: Float, x2: Float, y2: Float, colorInt: Int, size: Float) {
    val ang = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
    val p = AndroidPath().apply {
        moveTo(x2, y2)
        lineTo((x2 - size * cos(ang - PI / 6)).toFloat(), (y2 - size * sin(ang - PI / 6)).toFloat())
        lineTo((x2 - size * cos(ang + PI / 6)).toFloat(), (y2 - size * sin(ang + PI / 6)).toFloat())
        close()
    }
    canvas.drawPath(p, AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = colorInt; style = AndroidPaint.Style.FILL })
}

// =====================================================================
// 4) مخططات Mermaid بدون إنترنت (flowchart/graph TD/LR + pie + sequenceDiagram)
// =====================================================================
@Composable
fun MermaidBlockCard(
    mermaidCode: String,
    isComplete: Boolean,
    onCopy: () -> Unit,
    onViewCode: () -> Unit,
    onToast: (String) -> Unit
) {
    if (!isComplete) {
        StreamingVisualPlaceholder("جاري رسم مخطط التدفق Mermaid...")
        return
    }
    val context = LocalContext.current
    var showZoom by remember { mutableStateOf(false) }

    fun exportPng() {
        runCatching {
            val bmp = Bitmap.createBitmap(1280, 900, Bitmap.Config.ARGB_8888)
            drawMermaidOnNativeCanvas(AndroidCanvas(bmp), 1280f, 900f, mermaidCode)
            val ok = FileUtils.saveBitmapToGallery(context, bmp, "monolith_mermaid_${System.currentTimeMillis()}.png")
            bmp.recycle()
            onToast(if (ok) "تم حفظ المخطط في المعرض ✓" else "فشل حفظ المخطط")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0B0E14))
            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
    ) {
        VisualCardHeader(
            badge = "MERMAID",
            title = "مخطط تدفق / علاقات",
            onZoom = { showZoom = true },
            onSave = { exportPng() },
            onViewCode = onViewCode,
            onCopy = onCopy
        )
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(275.dp)
                .clickable { showZoom = true }
        ) {
            drawMermaidOnNativeCanvas(drawContext.canvas.nativeCanvas, size.width, size.height, mermaidCode)
        }
    }

    if (showZoom) {
        ZoomableCanvasDialog(
            title = "مخطط Mermaid",
            onSavePng = { exportPng() },
            onCopy = onCopy,
            onDismiss = { showZoom = false }
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth(0.96f)
                    .height(420.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .border(1.dp, MonoColors.BorderBright, RoundedCornerShape(16.dp))
            ) {
                drawMermaidOnNativeCanvas(drawContext.canvas.nativeCanvas, size.width, size.height, mermaidCode)
            }
        }
    }
}

private data class MNode(val id: String, var label: String, var shape: String = "box", var layer: Int = 0)
private data class MEdge(val from: String, val to: String, val label: String = "", val dashed: Boolean = false)

private fun drawMermaidOnNativeCanvas(canvas: AndroidCanvas, w: Float, h: Float, rawCode: String) {
    val lines = rawCode.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("%%") }
    if (lines.isEmpty()) {
        canvas.drawColor(AndroidColor.parseColor("#0B0E14"))
        return
    }
    val header = lines.first().lowercase(Locale.US)

    if (header.startsWith("pie")) {
        val title = header.removePrefix("pie").replace("title", "").trim().ifBlank { "مخطط دائري" }
        val labels = mutableListOf<String>()
        val vals = mutableListOf<Float>()
        val rx = Regex("\"([^\"]+)\"\\s*:\\s*([0-9]+(?:\\.[0-9]+)?)")
        lines.drop(1).forEach { l ->
            rx.find(l)?.let { m ->
                labels.add(m.groupValues[1])
                vals.add(m.groupValues[2].toFloatOrNull() ?: 0f)
            }
        }
        if (vals.isNotEmpty()) {
            drawChartOnNativeCanvas(canvas, w, h, ChartSpec("pie", title, labels, listOf(ChartSeries(title, vals, CHART_PALETTE[0]))))
            return
        }
    }

    canvas.drawColor(AndroidColor.parseColor("#0B0E14"))

    if (header.startsWith("sequencediagram")) {
        val participants = linkedMapOf<String, String>()
        val messages = mutableListOf<Triple<String, String, Pair<String, Boolean>>>()
        val msgRx = Regex("^(\\w+)\\s*(->>|-->>|->|-->)\\s*(\\w+)\\s*:\\s*(.+)$")
        val partRx = Regex("^participant\\s+(\\w+)(?:\\s+as\\s+(.+))?$", RegexOption.IGNORE_CASE)
        lines.drop(1).forEach { l ->
            partRx.find(l)?.let { m ->
                participants[m.groupValues[1]] = m.groupValues[2].ifBlank { m.groupValues[1] }
            } ?: msgRx.find(l)?.let { m ->
                val a = m.groupValues[1]; val arr = m.groupValues[2]; val b = m.groupValues[3]; val txt = m.groupValues[4]
                participants.putIfAbsent(a, a)
                participants.putIfAbsent(b, b)
                messages.add(Triple(a, b, txt to arr.contains("--")))
            }
        }
        if (participants.isNotEmpty()) {
            val keys = participants.keys.toList()
            val colW = (w - 40f) / keys.size
            val boxY = 34f
            val boxP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#1E293B") }
            val strokeP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#7CE8FF"); style = AndroidPaint.Style.STROKE; strokeWidth = 2f }
            val txtP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.WHITE; textSize = 16f; textAlign = AndroidPaint.Align.CENTER }
            val dashP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#44FFFFFF"); strokeWidth = 1.5f; pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f) }
            val xOf = keys.mapIndexed { i, k -> k to (20f + colW * i + colW / 2f) }.toMap()
            keys.forEach { k ->
                val cx = xOf[k]!!
                val r = AndroidRectF(cx - minOf(colW * 0.4f, 68f), boxY - 16f, cx + minOf(colW * 0.4f, 68f), boxY + 18f)
                canvas.drawRoundRect(r, 8f, 8f, boxP); canvas.drawRoundRect(r, 8f, 8f, strokeP)
                canvas.drawText(participants[k]!!.take(12), cx, boxY + 6f, txtP)
                canvas.drawLine(cx, boxY + 18f, cx, h - 20f, dashP)
            }
            val rowStep = ((h - 90f) / maxOf(1, messages.size)).coerceIn(28f, 52f)
            messages.forEachIndexed { idx, (a, b, pair) ->
                val y = 78f + idx * rowStep
                val ax = xOf[a] ?: return@forEachIndexed
                val bx = xOf[b] ?: return@forEachIndexed
                val lineP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                    color = AndroidColor.parseColor(if (pair.second) "#FBBF24" else "#7CE8FF")
                    strokeWidth = 2f
                    if (pair.second) pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
                }
                canvas.drawLine(ax, y, bx, y, lineP)
                drawArrowHead(canvas, ax, y, bx, y, lineP.color, 10f)
                txtP.textSize = 14f
                canvas.drawText(pair.first.take(26), (ax + bx) / 2f, y - 7f, txtP)
            }
            return
        }
    }

    // flowchart / graph
    val isHoriz = header.contains(" lr") || header.contains(" rl")
    val nodes = linkedMapOf<String, MNode>()
    val edges = mutableListOf<MEdge>()

    fun registerNodeToken(raw: String): String {
        val t = raw.trim()
        val shapes = listOf(
            Regex("^([A-Za-z0-9_]+)\\(\\[([^\\]]+)\\]\\)$") to "stadium",
            Regex("^([A-Za-z0-9_]+)\\(\\(([^\\)]+)\\)\\)$") to "circle",
            Regex("^([A-Za-z0-9_]+)\\[([^\\]]+)\\]$") to "box",
            Regex("^([A-Za-z0-9_]+)\\(([^\\)]+)\\)$") to "round",
            Regex("^([A-Za-z0-9_]+)\\{([^\\}]+)\\}$") to "diamond"
        )
        for ((rx, sh) in shapes) {
            rx.find(t)?.let { m ->
                val id = m.groupValues[1]
                val lbl = m.groupValues[2].trim()
                nodes[id] = MNode(id, lbl, sh)
                return id
            }
        }
        val cleanId = t.replace(Regex("[^A-Za-z0-9_]"), "")
        if (cleanId.isNotEmpty()) {
            nodes.putIfAbsent(cleanId, MNode(cleanId, cleanId))
        }
        return cleanId
    }

    val edgeRx = Regex("^(.+?)\\s*(-->|==>|-\\.->|---)(?:\\|([^|]+)\\|)?\\s*(.+)$")
    val labeledDashRx = Regex("^(.+?)\\s*--\\s+([^-]+?)\\s+-->\\s*(.+)$")
    lines.drop(1).forEach { l ->
        val m2 = labeledDashRx.find(l)
        if (m2 != null) {
            val a = registerNodeToken(m2.groupValues[1])
            val lbl = m2.groupValues[2].trim()
            val b = registerNodeToken(m2.groupValues[3])
            if (a.isNotEmpty() && b.isNotEmpty()) edges.add(MEdge(a, b, lbl))
        } else {
            val m = edgeRx.find(l)
            if (m != null) {
                val a = registerNodeToken(m.groupValues[1])
                val arrow = m.groupValues[2]
                val lbl = m.groupValues[3].trim()
                val b = registerNodeToken(m.groupValues[4])
                if (a.isNotEmpty() && b.isNotEmpty()) edges.add(MEdge(a, b, lbl, arrow.contains(".")))
            } else {
                registerNodeToken(l)
            }
        }
    }

    if (nodes.isEmpty()) {
        val p = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.WHITE; textSize = 18f; textAlign = AndroidPaint.Align.CENTER }
        canvas.drawText("تعذر تحليل عقد مخطط Mermaid", w / 2f, h / 2f, p)
        return
    }

    // حساب الطبقات (BFS)
    val inDeg = nodes.keys.associateWith { 0 }.toMutableMap()
    val adj = nodes.keys.associateWith { mutableListOf<String>() }
    edges.forEach { e ->
        adj[e.from]?.add(e.to)
        inDeg[e.to] = (inDeg[e.to] ?: 0) + 1
    }
    val queue = ArrayDeque<String>()
    nodes.keys.filter { (inDeg[it] ?: 0) == 0 }.forEach { queue.add(it) }
    if (queue.isEmpty()) queue.add(nodes.keys.first())
    val visited = mutableSetOf<String>()
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        if (!visited.add(cur)) continue
        val l = nodes[cur]?.layer ?: 0
        adj[cur]?.forEach { nxt ->
            nodes[nxt]?.let { it.layer = maxOf(it.layer, minOf(l + 1, 10)) }
            if (nxt !in visited) queue.add(nxt)
        }
    }

    val layers = nodes.values.groupBy { it.layer }.toSortedMap()
    val layerCount = layers.size.coerceAtLeast(1)
    val pos = mutableMapOf<String, AndroidRectF>()

    val boxPad = 24f
    layers.entries.forEachIndexed { li, (_, list) ->
        val itemsCount = list.size.coerceAtLeast(1)
        list.forEachIndexed { ii, node ->
            val nw = if (isHoriz) ((w - boxPad * 2) / layerCount * 0.68f).coerceIn(72f, 150f)
            else ((w - boxPad * 2) / itemsCount * 0.72f).coerceIn(82f, 175f)
            val nh = if (node.shape == "diamond") 54f else 42f
            val cx = if (isHoriz) boxPad + (w - boxPad * 2) * (li + 0.5f) / layerCount
            else boxPad + (w - boxPad * 2) * (ii + 0.5f) / itemsCount
            val cy = if (isHoriz) boxPad + (h - boxPad * 2) * (ii + 0.5f) / itemsCount
            else boxPad + (h - boxPad * 2) * (li + 0.5f) / layerCount
            pos[node.id] = AndroidRectF(cx - nw / 2f, cy - nh / 2f, cx + nw / 2f, cy + nh / 2f)
        }
    }

    // رسم الأسهم أولاً
    edges.forEach { e ->
        val rf = pos[e.from] ?: return@forEach
        val rt = pos[e.to] ?: return@forEach
        val sx = if (isHoriz) rf.right else rf.centerX()
        val sy = if (isHoriz) rf.centerY() else rf.bottom
        val ex = if (isHoriz) rt.left else rt.centerX()
        val ey = if (isHoriz) rt.centerY() else rt.top
        val lp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.parseColor("#94A3B8")
            strokeWidth = 2.2f
            if (e.dashed) pathEffect = DashPathEffect(floatArrayOf(10f, 6f), 0f)
        }
        canvas.drawLine(sx, sy, ex, ey, lp)
        drawArrowHead(canvas, sx, sy, ex, ey, AndroidColor.parseColor("#7CE8FF"), 10f)
        if (e.label.isNotBlank()) {
            val tp = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                color = AndroidColor.parseColor("#FBBF24")
                textSize = 13f
                textAlign = AndroidPaint.Align.CENTER
            }
            canvas.drawText(e.label.take(18), (sx + ex) / 2f, (sy + ey) / 2f - 6f, tp)
        }
    }

    // رسم العقد
    val fillP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#182030") }
    val borderP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#7CE8FF"); strokeWidth = 2f; style = AndroidPaint.Style.STROKE }
    val txtP = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.WHITE; textSize = 14f; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); textAlign = AndroidPaint.Align.CENTER }
    nodes.values.forEach { n ->
        val r = pos[n.id] ?: return@forEach
        when (n.shape) {
            "diamond" -> {
                val p = AndroidPath().apply {
                    moveTo(r.centerX(), r.top); lineTo(r.right, r.centerY()); lineTo(r.centerX(), r.bottom); lineTo(r.left, r.centerY()); close()
                }
                canvas.drawPath(p, fillP); canvas.drawPath(p, borderP)
            }
            "circle" -> {
                val rad = minOf(r.width(), r.height()) * 0.55f
                canvas.drawCircle(r.centerX(), r.centerY(), rad, fillP)
                canvas.drawCircle(r.centerX(), r.centerY(), rad, borderP)
            }
            "stadium" -> {
                canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, fillP)
                canvas.drawRoundRect(r, r.height() / 2f, r.height() / 2f, borderP)
            }
            "round" -> {
                canvas.drawRoundRect(r, 16f, 16f, fillP)
                canvas.drawRoundRect(r, 16f, 16f, borderP)
            }
            else -> {
                canvas.drawRoundRect(r, 8f, 8f, fillP)
                canvas.drawRoundRect(r, 8f, 8f, borderP)
            }
        }
        canvas.drawText(n.label.take(18), r.centerX(), r.centerY() + 5f, txtP)
    }
}

// =====================================================================
// 5) رسومات SVG المتجهة (مع تكبير بأصبعين وتبديل خلفية داكنة/فاتحة وحفظ ملف .svg)
// =====================================================================
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SvgBlockCard(
    svgCode: String,
    isComplete: Boolean,
    onCopy: () -> Unit,
    onViewCode: () -> Unit,
    onSaveSvgFile: () -> Unit,
    onToast: (String) -> Unit
) {
    if (!isComplete) {
        StreamingVisualPlaceholder("جاري رسم SVG المتجه...")
        return
    }
    var lightBg by remember { mutableStateOf(false) }
    var showZoom by remember { mutableStateOf(false) }

    val bgHex = if (lightBg) "#FFFFFF" else "#0B0E14"
    val wrappedHtml = remember(svgCode, bgHex) {
        """
        <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1.0,maximum-scale=8.0,user-scalable=yes">
        <style>html,body{margin:0;padding:8px;width:100%;height:100%;box-sizing:border-box;background:$bgHex;display:flex;align-items:center;justify-content:center;overflow:hidden;}svg{max-width:100%;max-height:100%;width:auto;height:auto;}</style>
        </head><body>$svgCode</body></html>
        """.trimIndent()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (lightBg) Color.White else Color(0xFF0B0E14))
            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
    ) {
        VisualCardHeader(
            badge = "SVG",
            title = "رسم متجه عالي الدقة",
            onZoom = { showZoom = true },
            onSave = { onSaveSvgFile(); onToast("تم حفظ ملف SVG في التنزيلات ✓") },
            onViewCode = onViewCode,
            onCopy = onCopy,
            extraIcon = {
                MiniHeaderIcon(Icons.Default.WbSunny, "تبديل الخلفية") { lightBg = !lightBg }
            }
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(230.dp)
                .clickable { showZoom = true }
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        settings.javaScriptEnabled = false
                        settings.allowFileAccess = false
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        setBackgroundColor(AndroidColor.TRANSPARENT)
                        webViewClient = WebViewClient()
                        loadDataWithBaseURL(null, wrappedHtml, "text/html", "UTF-8", null)
                    }
                },
                update = { wv ->
                    if (wv.tag != wrappedHtml.hashCode()) {
                        wv.tag = wrappedHtml.hashCode()
                        wv.loadDataWithBaseURL(null, wrappedHtml, "text/html", "UTF-8", null)
                    }
                }
            )
        }
    }

    if (showZoom) {
        Dialog(onDismissRequest = { showZoom = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(modifier = Modifier.fillMaxSize().background(if (lightBg) Color.White else Color(0xFF05070A))) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            settings.javaScriptEnabled = false
                            settings.allowFileAccess = false
                            settings.setSupportZoom(true)
                            settings.builtInZoomControls = true
                            settings.displayZoomControls = false
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            webViewClient = WebViewClient()
                            loadDataWithBaseURL(null, wrappedHtml, "text/html", "UTF-8", null)
                        }
                    }
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().background(Color(0xB8000000)).padding(12.dp)
                ) {
                    Text("SVG (تكبير بأصبعين)", color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    GlassSecondaryButton(onClick = { lightBg = !lightBg }) {
                        Icon(Icons.Default.WbSunny, null, modifier = Modifier.size(15.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    GlassSecondaryButton(onClick = { onSaveSvgFile(); onToast("تم حفظ SVG ✓") }) {
                        Icon(Icons.Default.Download, null, modifier = Modifier.size(15.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    IconButton(onClick = { showZoom = false }, modifier = Modifier.size(34.dp).clip(CircleShape).background(MonoColors.PureWhite)) {
                        Icon(Icons.Default.Close, "إغلاق", tint = MonoColors.PureBlack, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeFallbackCard(title: String, code: String, onCopy: () -> Unit, onViewCode: () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xF0050505))
                .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(12.dp))
        ) {
            VisualCardHeader(badge = "CODE", title = title, onViewCode = onViewCode, onCopy = onCopy)
            Text(
                text = code.take(600),
                color = MonoColors.WhiteSecondary,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.padding(10.dp)
            )
        }
    }
}
