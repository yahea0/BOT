package com.yahea.bot.ui.screens

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yahea.bot.ui.theme.GlassContainer
import com.yahea.bot.ui.theme.GlassPrimaryButton
import com.yahea.bot.ui.theme.GlassSecondaryButton
import com.yahea.bot.ui.theme.MonoColors

sealed class MessageSegment {
    data class TextSegment(val text: String) : MessageSegment()
    data class TableSegment(
        val headers: List<String>,
        val alignments: List<TableAlign>,
        val rows: List<List<String>>
    ) : MessageSegment()
    data class CodeSegment(val language: String, val code: String) : MessageSegment()
    data class ChartSegment(val jsonCode: String, val isComplete: Boolean) : MessageSegment()
    data class GeometrySegment(val jsonCode: String, val isComplete: Boolean) : MessageSegment()
    data class MermaidSegment(val code: String, val isComplete: Boolean) : MessageSegment()
    data class SvgSegment(val svgCode: String, val isComplete: Boolean) : MessageSegment()
}

private val LuminousLinkColor = Color(0xFF7CE8FF)
private val TABLE_SEP_REGEX = Regex("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)+\\|?\\s*$")

private fun splitTableRow(line: String): List<String> {
    val trimmed = line.trim().removePrefix("|").removeSuffix("|")
    val cells = mutableListOf<String>()
    val cur = StringBuilder()
    var i = 0
    while (i < trimmed.length) {
        val ch = trimmed[i]
        if (ch == '\\' && i + 1 < trimmed.length && trimmed[i + 1] == '|') {
            cur.append('|')
            i += 2
        } else if (ch == '|') {
            cells.add(cur.toString().trim())
            cur.clear()
            i++
        } else {
            cur.append(ch)
            i++
        }
    }
    cells.add(cur.toString().trim())
    return cells
}

private fun parseTextAndTables(plainText: String, out: MutableList<MessageSegment>) {
    val lines = plainText.split("\n")
    val textBuf = StringBuilder()
    var i = 0

    fun flushPlain() {
        val t = textBuf.toString().trim()
        textBuf.clear()
        if (t.isNotEmpty()) out.add(MessageSegment.TextSegment(t))
    }

    while (i < lines.size) {
        val line = lines[i]
        val next = lines.getOrNull(i + 1)
        val looksLikeHeader = line.contains('|') && next != null && TABLE_SEP_REGEX.matches(next.trim())
        if (looksLikeHeader) {
            val headers = splitTableRow(line)
            val sepCells = splitTableRow(next!!)
            if (headers.size >= 2) {
                flushPlain()
                val alignments = sepCells.map { s ->
                    val tr = s.trim()
                    when {
                        tr.startsWith(':') && tr.endsWith(':') -> TableAlign.CENTER
                        tr.endsWith(':') -> TableAlign.END
                        else -> TableAlign.START
                    }
                }
                val rows = mutableListOf<List<String>>()
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].trim().isNotEmpty()) {
                    rows.add(splitTableRow(lines[i]))
                    i++
                }
                out.add(MessageSegment.TableSegment(headers, alignments, rows))
                continue
            }
        }
        if (textBuf.isNotEmpty()) textBuf.append('\n')
        textBuf.append(line)
        i++
    }
    flushPlain()
}

fun parseMessageIntoSegments(raw: String): List<MessageSegment> {
    if (raw.isBlank()) return emptyList()
    val segments = mutableListOf<MessageSegment>()
    val lines = raw.replace("\r\n", "\n").split("\n")

    val textBuf = StringBuilder()
    val codeBuf = StringBuilder()
    var inCode = false
    var codeLang = ""

    fun emitFenced(lang: String, body: String, complete: Boolean) {
        val cleanLang = lang.lowercase().trim()
        val trimmedBody = body.trimEnd()
        when {
            cleanLang == "chart" -> segments.add(MessageSegment.ChartSegment(trimmedBody, complete))
            cleanLang == "geometry" || cleanLang == "shapes" || cleanLang == "diagram" -> {
                segments.add(MessageSegment.GeometrySegment(trimmedBody, complete))
            }
            cleanLang == "mermaid" -> segments.add(MessageSegment.MermaidSegment(trimmedBody, complete))
            cleanLang == "svg" -> segments.add(MessageSegment.SvgSegment(trimmedBody, complete))
            else -> segments.add(
                MessageSegment.CodeSegment(
                    language = cleanLang.ifEmpty { detectLanguageHeuristic(trimmedBody) },
                    code = trimmedBody
                )
            )
        }
    }

    fun flushText() {
        val txt = textBuf.toString().trim()
        textBuf.clear()
        if (txt.isEmpty()) return

        // كشف HTML الخام أو SVG الخام خارج كتل ```
        val htmlMatch = Regex("(<!DOCTYPE\\s+html[\\s\\S]*?</html>|<html[\\s\\S]*?</html>)", RegexOption.IGNORE_CASE).find(txt)
        if (htmlMatch != null) {
            val before = txt.substring(0, htmlMatch.range.first).trim()
            val after = txt.substring(htmlMatch.range.last + 1).trim()
            if (before.isNotEmpty()) parseTextAndTables(before, segments)
            segments.add(MessageSegment.CodeSegment("html", htmlMatch.value.trim()))
            if (after.isNotEmpty()) parseTextAndTables(after, segments)
            return
        }

        val svgMatch = Regex("<svg\\b[\\s\\S]*?</svg>", RegexOption.IGNORE_CASE).find(txt)
        if (svgMatch != null) {
            val before = txt.substring(0, svgMatch.range.first).trim()
            val after = txt.substring(svgMatch.range.last + 1).trim()
            if (before.isNotEmpty()) parseTextAndTables(before, segments)
            segments.add(MessageSegment.SvgSegment(svgMatch.value.trim(), true))
            if (after.isNotEmpty()) parseTextAndTables(after, segments)
            return
        }

        parseTextAndTables(txt, segments)
    }

    for (line in lines) {
        val trimmed = line.trim()
        if (!inCode) {
            if (trimmed.startsWith("```")) {
                flushText()
                inCode = true
                codeLang = trimmed.removePrefix("```").trim().lowercase()
                codeBuf.clear()
            } else {
                if (textBuf.isNotEmpty()) textBuf.append("\n")
                textBuf.append(line)
            }
        } else {
            if (trimmed == "```") {
                emitFenced(codeLang, codeBuf.toString(), complete = true)
                codeBuf.clear()
                codeLang = ""
                inCode = false
            } else {
                if (codeBuf.isNotEmpty()) codeBuf.append("\n")
                codeBuf.append(line)
            }
        }
    }

    if (inCode && codeBuf.isNotEmpty()) {
        emitFenced(codeLang, codeBuf.toString(), complete = false)
    }
    flushText()
    return segments
}

private fun detectLanguageHeuristic(code: String): String {
    val l = code.trimStart().lowercase()
    return when {
        l.startsWith("<!doctype html") || l.startsWith("<html") -> "html"
        l.startsWith("<svg") -> "svg"
        l.contains("function ") || l.contains("const ") || l.contains("let ") -> "js"
        l.contains("def ") && l.contains(":") -> "python"
        l.contains("fun ") || l.contains("val ") -> "kotlin"
        l.startsWith("{") && l.contains("\":") -> "json"
        else -> "code"
    }
}

private fun isHtmlCode(language: String, code: String): Boolean {
    val lang = language.lowercase()
    if (lang == "html" || lang == "htm") return true
    val trimmed = code.trimStart().lowercase()
    return trimmed.startsWith("<!doctype html") || trimmed.startsWith("<html")
}

private fun isolateEnglishInMixedArabic(input: String, hasArabic: Boolean): String {
    if (!hasArabic || input.isEmpty()) return input
    val englishIslandRegex = Regex(
        "([A-Za-z][A-Za-z0-9_./:+\\-*=()\\[\\]{} ]*[A-Za-z0-9_.)\\]]|\\d+(?:\\.\\d+)?\\s*[A-Za-z]+|[A-Za-z]{2,})"
    )
    return englishIslandRegex.replace(input) { m ->
        "\u2066${m.value}\u2069"
    }
}

@Composable
fun RichMessageContent(
    rawText: String,
    onOpenUrl: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    onPreviewHtml: (htmlCode: String, title: String) -> Unit,
    onViewFullCode: (title: String, code: String) -> Unit,
    onSaveCodeAsFile: (language: String, code: String) -> Unit = { _, _ -> },
    onToast: (String) -> Unit = {}
) {
    val segments = remember(rawText) { parseMessageIntoSegments(rawText) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        segments.forEach { seg ->
            when (seg) {
                is MessageSegment.TextSegment -> {
                    RichTextWithGlowingLinks(text = seg.text, onOpenUrl = onOpenUrl)
                }
                is MessageSegment.TableSegment -> {
                    MarkdownTableCard(
                        headers = seg.headers,
                        alignments = seg.alignments,
                        rows = seg.rows,
                        onCopyCsv = onCopyCode,
                        onToast = onToast
                    )
                }
                is MessageSegment.ChartSegment -> {
                    ChartBlockCard(
                        jsonCode = seg.jsonCode,
                        isComplete = seg.isComplete,
                        onCopy = { onCopyCode(seg.jsonCode) },
                        onViewCode = { onViewFullCode("بيانات الرسم البياني (JSON)", seg.jsonCode) },
                        onToast = onToast
                    )
                }
                is MessageSegment.GeometrySegment -> {
                    GeometryBlockCard(
                        jsonCode = seg.jsonCode,
                        isComplete = seg.isComplete,
                        onCopy = { onCopyCode(seg.jsonCode) },
                        onViewCode = { onViewFullCode("بيانات الرسم الهندسي (JSON)", seg.jsonCode) },
                        onToast = onToast
                    )
                }
                is MessageSegment.MermaidSegment -> {
                    MermaidBlockCard(
                        mermaidCode = seg.code,
                        isComplete = seg.isComplete,
                        onCopy = { onCopyCode(seg.code) },
                        onViewCode = { onViewFullCode("مصدر مخطط Mermaid", seg.code) },
                        onToast = onToast
                    )
                }
                is MessageSegment.SvgSegment -> {
                    SvgBlockCard(
                        svgCode = seg.svgCode,
                        isComplete = seg.isComplete,
                        onCopy = { onCopyCode(seg.svgCode) },
                        onViewCode = { onViewFullCode("كود SVG", seg.svgCode) },
                        onSaveSvgFile = { onSaveCodeAsFile("svg", seg.svgCode) },
                        onToast = onToast
                    )
                }
                is MessageSegment.CodeSegment -> {
                    CodeBlockGlassBox(
                        language = seg.language,
                        code = seg.code,
                        onCopy = { onCopyCode(seg.code) },
                        onPreviewHtml = { onPreviewHtml(seg.code, "معاينة صفحة HTML") },
                        onViewFullCode = { onViewFullCode("الكود الكامل (${seg.language.uppercase()})", seg.code) },
                        onSaveAsFile = { onSaveCodeAsFile(seg.language, seg.code) }
                    )
                }
            }
        }
    }
}

@Composable
private fun RichTextWithGlowingLinks(
    text: String,
    onOpenUrl: (String) -> Unit
) {
    val annotated = remember(text) { buildStyledTextWithLinks(text, onOpenUrl) }
    SelectionContainer {
        Text(
            text = annotated,
            style = TextStyle(
                color = MonoColors.PureWhite,
                fontSize = 14.sp,
                lineHeight = 22.sp,
                textDirection = TextDirection.ContentOrRtl
            )
        )
    }
}

private fun buildStyledTextWithLinks(
    raw: String,
    onOpenUrl: (String) -> Unit
): AnnotatedString {
    val hasArabic = Regex("[\\u0600-\\u06FF]").containsMatchIn(raw)
    val urlRegex = Regex("https?://[^\\s\\)\\]>\"'،]+")
    val inlineTokenRegex = Regex("(\\*\\*[^*]+\\*\\*|`[^`]+`|https?://[^\\s\\)\\]>\"'،]+|^#{1,4}\\s+.+$)", RegexOption.MULTILINE)

    return buildAnnotatedString {
        var cursor = 0
        for (match in inlineTokenRegex.findAll(raw)) {
            if (match.range.first > cursor) {
                append(isolateEnglishInMixedArabic(raw.substring(cursor, match.range.first), hasArabic))
            }
            val token = match.value
            when {
                urlRegex.matches(token) -> {
                    withLink(
                        LinkAnnotation.Url(
                            url = token,
                            styles = TextLinkStyles(
                                style = SpanStyle(
                                    color = LuminousLinkColor,
                                    textDecoration = TextDecoration.Underline,
                                    fontWeight = FontWeight.SemiBold
                                )
                            ),
                            linkInteractionListener = { link ->
                                val target = (link as? LinkAnnotation.Url)?.url
                                if (!target.isNullOrBlank()) onOpenUrl(target)
                            }
                        )
                    ) {
                        append("\u2066$token\u2069")
                    }
                }
                token.startsWith("**") && token.endsWith("**") && token.length > 4 -> {
                    val inner = token.substring(2, token.length - 2)
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = MonoColors.PureWhite)) {
                        append(isolateEnglishInMixedArabic(inner, hasArabic))
                    }
                }
                token.startsWith("`") && token.endsWith("`") && token.length > 2 -> {
                    val inner = token.substring(1, token.length - 1)
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = Color(0x33FFFFFF),
                            color = MonoColors.PureWhite,
                            fontSize = 12.sp
                        )
                    ) {
                        append("\u2066 $inner \u2069")
                    }
                }
                token.startsWith("#") -> {
                    val headingText = token.replace(Regex("^#{1,4}\\s+"), "")
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 15.sp, color = MonoColors.PureWhite)) {
                        append(isolateEnglishInMixedArabic(headingText, hasArabic))
                    }
                }
                else -> append(isolateEnglishInMixedArabic(token, hasArabic))
            }
            cursor = match.range.last + 1
        }
        if (cursor < raw.length) {
            append(isolateEnglishInMixedArabic(raw.substring(cursor), hasArabic))
        }
    }
}

@Composable
private fun CodeBlockGlassBox(
    language: String,
    code: String,
    onCopy: () -> Unit,
    onPreviewHtml: () -> Unit,
    onViewFullCode: () -> Unit,
    onSaveAsFile: () -> Unit
) {
    val isHtml = remember(language, code) { isHtmlCode(language, code) }
    val allLines = remember(code) { code.split("\n") }
    val isHugeCode = allLines.size > 110
    val previewCode = remember(code, isHugeCode) {
        if (isHugeCode) allLines.take(75).joinToString("\n") else code
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xF0050505))
                .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0x1EFFFFFF))
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "${language.uppercase()} • ${allLines.size}L",
                    color = MonoColors.WhiteSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f)
                )

                if (isHtml) {
                    Surface(
                        color = MonoColors.PureWhite,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .padding(end = 5.dp)
                            .clickable { onPreviewHtml() }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, null, tint = MonoColors.PureBlack, modifier = Modifier.size(12.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("معاينة", color = MonoColors.PureBlack, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                if (isHtml || isHugeCode) {
                    Surface(
                        color = MonoColors.GlassFrostMid,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, MonoColors.BorderSoft),
                        modifier = Modifier
                            .padding(end = 5.dp)
                            .clickable { onViewFullCode() }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                        ) {
                            Icon(Icons.Default.Code, null, tint = MonoColors.PureWhite, modifier = Modifier.size(12.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("كاملاً", color = MonoColors.PureWhite, fontSize = 10.sp)
                        }
                    }
                }

                Surface(
                    color = MonoColors.GlassFrostMid,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, MonoColors.BorderSoft),
                    modifier = Modifier
                        .padding(end = 5.dp)
                        .clickable { onSaveAsFile() }
                ) {
                    Icon(
                        Icons.Default.Download,
                        contentDescription = "حفظ كملف",
                        tint = MonoColors.PureWhite,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp).size(13.dp)
                    )
                }

                Surface(
                    color = MonoColors.GlassFrostMid,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, MonoColors.BorderSoft),
                    modifier = Modifier.clickable { onCopy() }
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, null, tint = MonoColors.PureWhite, modifier = Modifier.size(12.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("نسخ", color = MonoColors.PureWhite, fontSize = 10.sp)
                    }
                }
            }

            SelectionContainer {
                Text(
                    text = previewCode,
                    color = Color(0xFFF2F2F2),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp)
                )
            }

            if (isHugeCode) {
                Surface(
                    color = Color(0x22FFFFFF),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onViewFullCode() }
                ) {
                    Text(
                        text = "... باقي الأسطر (${allLines.size} سطر) — اضغط لعرض الكود كاملاً بسلاسة",
                        color = MonoColors.PureWhite,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun HtmlPreviewDialog(
    htmlContent: String,
    title: String,
    onOpenFullCode: () -> Unit,
    onDismiss: () -> Unit
) {
    var reloadNonce by remember { mutableIntStateOf(0) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        GlassContainer(
            shape = RoundedCornerShape(22.dp),
            padding = 12.dp,
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .fillMaxSize(0.90f)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                ) {
                    Text(
                        text = title,
                        color = MonoColors.PureWhite,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f)
                    )
                    GlassSecondaryButton(onClick = onOpenFullCode) {
                        Icon(Icons.Default.Code, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("الكود كاملاً", fontSize = 11.sp)
                    }
                    Spacer(Modifier.width(6.dp))
                    IconButton(onClick = { reloadNonce++ }) {
                        Icon(Icons.Default.Refresh, "إعادة تحميل", tint = MonoColors.PureWhite)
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

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White)
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                settings.builtInZoomControls = true
                                settings.displayZoomControls = false
                                settings.allowFileAccess = true
                                webChromeClient = WebChromeClient()
                                webViewClient = WebViewClient()
                                loadDataWithBaseURL("https://localhost/", htmlContent, "text/html", "UTF-8", null)
                            }
                        },
                        update = { webView ->
                            if (webView.tag != "$reloadNonce::${htmlContent.hashCode()}") {
                                webView.tag = "$reloadNonce::${htmlContent.hashCode()}"
                                webView.loadDataWithBaseURL("https://localhost/", htmlContent, "text/html", "UTF-8", null)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun FullCodeDialog(
    title: String,
    code: String,
    onCopy: () -> Unit,
    onSaveAsFile: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val lineChunks = remember(code) {
        code.split("\n").chunked(40).map { it.joinToString("\n") }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        GlassContainer(
            shape = RoundedCornerShape(22.dp),
            padding = 14.dp,
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxSize(0.90f)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(title, color = MonoColors.PureWhite, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    if (onSaveAsFile != null) {
                        IconButton(onClick = onSaveAsFile) {
                            Icon(Icons.Default.Download, "حفظ كملف", tint = MonoColors.PureWhite)
                        }
                    }
                    GlassPrimaryButton(onClick = onCopy) {
                        Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("نسخ الكل", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, "إغلاق", tint = MonoColors.PureWhite)
                    }
                }
                Spacer(Modifier.height(8.dp))
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xF5050505))
                            .border(1.dp, MonoColors.BorderSoft, RoundedCornerShape(14.dp))
                    ) {
                        SelectionContainer {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(12.dp)
                            ) {
                                items(lineChunks) { chunk ->
                                    Text(
                                        text = chunk,
                                        color = MonoColors.PureWhite,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        lineHeight = 18.sp
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
