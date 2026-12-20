package com.yahea.bot.network

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yahea.bot.data.GroundingSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class GoogleWebViewSearcher(
    private val context: Context,
    private val json: Json
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun hasGoogleSessionCookies(): Boolean {
        return try {
            val cm = CookieManager.getInstance()
            val c1 = cm.getCookie("https://www.google.com").orEmpty()
            val c2 = cm.getCookie("https://accounts.google.com").orEmpty()
            val authTokens = listOf("SID=", "HSID=", "SSID=", "APISID=", "SAPISID=", "__Secure-1PSID=", "__Secure-3PSID=")
            authTokens.any { c1.contains(it) || c2.contains(it) }
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun searchGoogle(query: String): Result<Pair<String, List<GroundingSource>>> =
        withContext(Dispatchers.Main) {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val hasArabic = Regex("[\\u0600-\\u06FF]").containsMatchIn(query)
            val hl = if (hasArabic) "ar" else "en"
            val searchUrl = "https://www.google.com/search?q=$encoded&hl=$hl&num=10"

            val rawJson = withTimeoutOrNull(18_000L) {
                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    var webView: WebView? = null

                    fun finish(result: String?) {
                        if (resumed.compareAndSet(false, true)) {
                            try {
                                webView?.stopLoading()
                                webView?.destroy()
                            } catch (_: Exception) {
                            }
                            if (cont.isActive) cont.resume(result)
                        }
                    }

                    val extractJs = """
                        (function() {
                            try {
                                var hrefNow = (location.href || "").toLowerCase();
                                var titleLower = (document.title || "").toLowerCase();
                                var bodyText = (document.body ? document.body.innerText : "") || "";
                                if (hrefNow.indexOf("/sorry") !== -1 ||
                                    titleLower.indexOf("sorry") !== -1 ||
                                    bodyText.indexOf("unusual traffic") !== -1 ||
                                    bodyText.indexOf("not a robot") !== -1 ||
                                    bodyText.indexOf("حركة مرور غير عادية") !== -1) {
                                    return JSON.stringify({ blocked: true, answerBox: "", items: [] });
                                }

                                var answerBox = "";
                                var boxSelectors = [
                                    "div.V3FYCf", "div.Z0LcW", "div.hgKElc", "span.hgKElc",
                                    "div[data-attrid='wa:/description']", "div.BNeawe.iBp4i", "div.kp-blk"
                                ];
                                for (var b = 0; b < boxSelectors.length; b++) {
                                    var bx = document.querySelector(boxSelectors[b]);
                                    if (bx && bx.innerText && bx.innerText.trim().length > 8) {
                                        answerBox = bx.innerText.replace(/\s+/g, " ").trim().substring(0, 650);
                                        break;
                                    }
                                }

                                var results = [];
                                var seen = {};
                                var headings = document.querySelectorAll("h3, div[role='heading'][aria-level='3']");
                                for (var i = 0; i < headings.length; i++) {
                                    var h = headings[i];
                                    var title = (h.innerText || "").trim();
                                    if (!title || title.length < 2) continue;

                                    var a = h.closest ? h.closest("a") : null;
                                    if (!a) {
                                        var p = h.parentElement;
                                        var steps = 0;
                                        while (p && p.tagName !== "A" && steps < 6) {
                                            p = p.parentElement;
                                            steps++;
                                        }
                                        if (p && p.tagName === "A") a = p;
                                    }
                                    if (!a) {
                                        var container = h.closest ? h.closest("div.MjjYud, div.g, div.xpd, div.Ww4FFb, div[data-hveid]") : null;
                                        if (container) a = container.querySelector("a[href^='http'], a[href^='/url?']");
                                    }
                                    if (!a) continue;

                                    var rawHref = a.getAttribute("href") || a.href || "";
                                    if (rawHref.indexOf("/url?") !== -1) {
                                        try {
                                            var uObj = new URL(rawHref, "https://www.google.com");
                                            rawHref = uObj.searchParams.get("q") || uObj.searchParams.get("url") || rawHref;
                                        } catch (_e) {}
                                    }
                                    if (rawHref.indexOf("http") !== 0) continue;
                                    if (rawHref.indexOf("google.com/search") !== -1 || rawHref.indexOf("accounts.google.com") !== -1) continue;
                                    if (seen[rawHref]) continue;
                                    seen[rawHref] = true;

                                    var card = h.closest ? h.closest("div.MjjYud, div.g, div.xpd, div.Ww4FFb, div[data-hveid]") : null;
                                    if (!card && h.parentElement) card = h.parentElement.parentElement;
                                    var snippet = card ? (card.innerText || "").replace(/\s+/g, " ").trim() : "";

                                    results.push({
                                        title: title,
                                        url: rawHref,
                                        snippet: snippet.substring(0, 400)
                                    });
                                    if (results.length >= 9) break;
                                }
                                return JSON.stringify({ blocked: false, answerBox: answerBox, items: results });
                            } catch (e) {
                                return JSON.stringify({ blocked: false, answerBox: "", items: [], err: String(e) });
                            }
                        })();
                    """.trimIndent()

                    fun pollExtract(view: WebView?, attempt: Int) {
                        if (resumed.get() || view == null) return
                        view.evaluateJavascript(extractJs) { jsRes ->
                            if (resumed.get()) return@evaluateJavascript
                            val unwrapped = unwrapJsString(jsRes)
                            val parsed = runCatching { json.parseToJsonElement(unwrapped).jsonObject }.getOrNull()
                            val blocked = parsed?.get("blocked")?.jsonPrimitive?.content == "true"
                            val itemsCount = parsed?.get("items")?.jsonArray?.size ?: 0
                            val hasAnswer = parsed?.get("answerBox")?.jsonPrimitive?.content?.isNotBlank() == true

                            if (blocked || itemsCount > 0 || hasAnswer || attempt >= 4) {
                                finish(unwrapped)
                            } else {
                                mainHandler.postDelayed({ pollExtract(view, attempt + 1) }, 550L)
                            }
                        }
                    }

                    try {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)

                        webView = WebView(context.applicationContext).apply {
                            cm.setAcceptThirdPartyCookies(this, true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadsImagesAutomatically = false
                            settings.blockNetworkImage = true
                            settings.userAgentString =
                                "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (url == null || url == "about:blank" || resumed.get()) return
                                    if (url.contains("consent.google.com", ignoreCase = true)) {
                                        finish(JSONObject().apply { put("blocked", true) }.toString())
                                        return
                                    }
                                    mainHandler.postDelayed({ pollExtract(view, 1) }, 450L)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    if (request?.isForMainFrame == true && error?.errorCode == ERROR_HOST_LOOKUP) {
                                        finish(null)
                                    }
                                }
                            }
                            loadUrl(searchUrl)
                        }

                        cont.invokeOnCancellation {
                            try {
                                webView?.stopLoading()
                                webView?.destroy()
                            } catch (_: Exception) {
                            }
                        }
                    } catch (_: Exception) {
                        finish(null)
                    }
                }
            }

            if (rawJson.isNullOrBlank() || rawJson == "null") {
                return@withContext Result.failure(Exception("انتهت مهلة Google WebView"))
            }

            try {
                val obj = json.parseToJsonElement(rawJson).jsonObject
                if (obj["blocked"]?.jsonPrimitive?.content == "true") {
                    return@withContext Result.failure(
                        Exception("طلب Google تحقق CAPTCHA أو موافقة؛ جارٍ استخدام المحركات البديلة تلقائياً.")
                    )
                }

                val answerBox = obj["answerBox"]?.jsonPrimitive?.content.orEmpty()
                val items = obj["items"]?.jsonArray ?: JsonArray(emptyList())
                val sources = mutableListOf<GroundingSource>()
                val sb = StringBuilder()

                if (answerBox.isNotBlank()) {
                    sb.append("[إجابة Google المباشرة]:\n$answerBox\n\n")
                }

                for (itemEl in items) {
                    val item = itemEl.jsonObject
                    val title = item["title"]?.jsonPrimitive?.content.orEmpty()
                    val url = item["url"]?.jsonPrimitive?.content.orEmpty()
                    val snippet = item["snippet"]?.jsonPrimitive?.content.orEmpty()
                    if (title.isNotEmpty() && url.startsWith("http")) {
                        sources.add(GroundingSource(title = title, uri = url))
                        sb.append("• $title\n")
                        if (snippet.isNotBlank()) sb.append("  $snippet\n")
                        sb.append("  $url\n\n")
                    }
                }

                if (sb.isBlank()) {
                    Result.failure(Exception("لم يُرجع Google WebView نتائج"))
                } else {
                    Result.success(sb.toString().trim() to sources)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchRenderedWebpage(url: String, waitMs: Long = 2200L): Result<String> =
        withContext(Dispatchers.Main) {
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return@withContext Result.failure(IllegalArgumentException("الرابط يجب أن يبدأ بـ http:// أو https://"))
            }

            val safeWait = waitMs.coerceIn(700L, 6500L)
            val rawJson = withTimeoutOrNull(22_000L) {
                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    var webView: WebView? = null
                    var scheduledExtract = false

                    fun finish(res: String?) {
                        if (resumed.compareAndSet(false, true)) {
                            try {
                                webView?.stopLoading()
                                webView?.destroy()
                            } catch (_: Exception) {
                            }
                            if (cont.isActive) cont.resume(res)
                        }
                    }

                    val extractPageJs = """
                        (function() {
                            try {
                                var clone = document.body ? document.body.cloneNode(true) : null;
                                if (clone) {
                                    var junk = clone.querySelectorAll("script, style, noscript, svg, iframe");
                                    for (var j = 0; j < junk.length; j++) junk[j].remove();
                                }
                                var mainEl = clone ? (clone.querySelector("article, main, [role='main']") || clone) : null;
                                var mainText = mainEl ? (mainEl.innerText || "").trim() : "";
                                var fullText = clone ? (clone.innerText || "").trim() : "";
                                var finalBody = (mainText.length >= 250) ? mainText : fullText;

                                var metaDesc = "";
                                var m = document.querySelector("meta[name='description'], meta[property='og:description']");
                                if (m) metaDesc = m.getAttribute("content") || "";

                                var links = [];
                                var seen = {};
                                var anchors = document.querySelectorAll("a[href]");
                                for (var i = 0; i < anchors.length; i++) {
                                    var href = anchors[i].href || "";
                                    var label = (anchors[i].innerText || "").replace(/\s+/g, " ").trim();
                                    if (href.indexOf("http") === 0 && label.length >= 2 && !seen[href]) {
                                        seen[href] = true;
                                        links.push(label.substring(0, 60) + " -> " + href);
                                        if (links.length >= 25) break;
                                    }
                                }

                                return JSON.stringify({
                                    title: document.title || "",
                                    url: location.href || "",
                                    description: metaDesc,
                                    text: finalBody.substring(0, 28000),
                                    links: links
                                });
                            } catch (e) {
                                return JSON.stringify({ error: String(e) });
                            }
                        })();
                    """.trimIndent()

                    try {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        webView = WebView(context.applicationContext).apply {
                            cm.setAcceptThirdPartyCookies(this, true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadsImagesAutomatically = false
                            settings.blockNetworkImage = true
                            settings.userAgentString =
                                "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                                    if (finishedUrl == null || finishedUrl == "about:blank" || resumed.get()) return
                                    if (scheduledExtract) return
                                    scheduledExtract = true
                                    mainHandler.postDelayed({
                                        if (resumed.get()) return@postDelayed
                                        view?.evaluateJavascript(extractPageJs) { out ->
                                            finish(unwrapJsString(out))
                                        }
                                    }, safeWait)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    if (request?.isForMainFrame == true &&
                                        (error?.errorCode == ERROR_HOST_LOOKUP || error?.errorCode == ERROR_CONNECT)
                                    ) {
                                        finish(null)
                                    }
                                }
                            }
                            loadUrl(url)
                        }
                        cont.invokeOnCancellation {
                            try {
                                webView?.stopLoading()
                                webView?.destroy()
                            } catch (_: Exception) {
                            }
                        }
                    } catch (_: Exception) {
                        finish(null)
                    }
                }
            }

            if (rawJson.isNullOrBlank() || rawJson == "null") {
                return@withContext Result.failure(Exception("تعذر تحميل وتصيير الصفحة في WebView: $url"))
            }

            try {
                val obj = json.parseToJsonElement(rawJson).jsonObject
                val err = obj["error"]?.jsonPrimitive?.content
                if (!err.isNullOrBlank()) {
                    return@withContext Result.failure(Exception("خطأ في استخراج الصفحة: $err"))
                }
                val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
                val finalUrl = obj["url"]?.jsonPrimitive?.content.orEmpty()
                val desc = obj["description"]?.jsonPrimitive?.content.orEmpty()
                val text = obj["text"]?.jsonPrimitive?.content.orEmpty()
                val links = obj["links"]?.jsonArray?.joinToString("\n") { "• ${it.jsonPrimitive.content}" }.orEmpty()

                if (text.isBlank() && desc.isBlank()) {
                    return@withContext Result.failure(Exception("الصفحة فارغة أو محمية بجدار حماية يمنع العرض."))
                }

                val out = buildString {
                    if (title.isNotBlank()) append("العنوان: $title\n")
                    if (finalUrl.isNotBlank()) append("الرابط الفعلي: $finalUrl\n")
                    if (desc.isNotBlank()) append("الوصف: $desc\n")
                    append("\n[المحتوى المصيّر]:\n$text\n")
                    if (links.isNotBlank()) append("\n[أهم الروابط في الصفحة]:\n$links")
                }.trim()
                Result.success(out.take(32_000))
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * أتمتة متصفح حقيقية (Headless Chromium Automation):
     * تدعم تسلسل أوامر (goto, wait, wait_for, click, type, select, scroll, eval, screenshot)
     * مع التقاط مستمر لطلبات Network (fetch/XHR/resources) وأخطاء Console وUncaught Exceptions!
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun automateBrowserWebView(
        urlOrRelativePath: String,
        actionsJsonArray: JsonArray?,
        workspaceRoot: File,
        viewportWidth: Int = 720,
        viewportHeight: Int = 1280,
        captureScreenshot: Boolean = true,
        timeoutSeconds: Int = 45
    ): Triple<Boolean, String, List<Pair<String, String>>> = withContext(Dispatchers.Main) {
        val w = viewportWidth.coerceIn(360, 1080)
        val h = viewportHeight.coerceIn(480, 1920)
        val baseCanonical = workspaceRoot.canonicalFile
        val startUrl = when {
            urlOrRelativePath.startsWith("http://") || urlOrRelativePath.startsWith("https://") -> urlOrRelativePath.trim()
            else -> "https://workspace.monolith.local/${urlOrRelativePath.trimStart('/')}"
        }

        val outcome = withTimeoutOrNull(timeoutSeconds.coerceIn(10, 120) * 1000L) {
            suspendCancellableCoroutine<Triple<Boolean, String, List<Pair<String, String>>>> { cont ->
                val resumed = AtomicBoolean(false)
                val consoleLogs = Collections.synchronizedList(mutableListOf<String>())
                val resourceLog = Collections.synchronizedList(mutableListOf<String>())
                val screenshots = mutableListOf<Pair<String, String>>()
                var errorCount = 0
                var webView: WebView? = null
                var automationStarted = false

                fun complete(res: Triple<Boolean, String, List<Pair<String, String>>>) {
                    if (resumed.compareAndSet(false, true)) {
                        try {
                            webView?.stopLoading()
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resume(res)
                    }
                }

                val hooksJs = """
                    (function() {
                        if (window.__mlHooksInstalled) return;
                        window.__mlHooksInstalled = true;
                        window.__mlUncaught = window.__mlUncaught || [];
                        window.__mlNetLogs = window.__mlNetLogs || [];
                        window.addEventListener('error', function(e) {
                            window.__mlUncaught.push('Uncaught: ' + (e.message || e.type) + (e.lineno ? ' @L' + e.lineno : ''));
                        });
                        window.addEventListener('unhandledrejection', function(e) {
                            window.__mlUncaught.push('PromiseRejection: ' + String(e.reason));
                        });
                        if (window.fetch) {
                            const _f = window.fetch;
                            window.fetch = async function(input, init) {
                                const url = (typeof input === 'string') ? input : (input && input.url ? input.url : String(input));
                                const method = (init && init.method) ? init.method.toUpperCase() : 'GET';
                                const t0 = Date.now();
                                try {
                                    const r = await _f.apply(this, arguments);
                                    if (window.__mlNetLogs.length < 60) {
                                        window.__mlNetLogs.push(method + ' ' + url.substring(0, 140) + ' -> HTTP ' + r.status + ' (' + (Date.now() - t0) + 'ms)');
                                    }
                                    return r;
                                } catch (err) {
                                    if (window.__mlNetLogs.length < 60) {
                                        window.__mlNetLogs.push(method + ' ' + url.substring(0, 140) + ' -> FAIL: ' + String(err));
                                    }
                                    throw err;
                                }
                            };
                        }
                        if (window.XMLHttpRequest) {
                            const _open = XMLHttpRequest.prototype.open;
                            const _send = XMLHttpRequest.prototype.send;
                            XMLHttpRequest.prototype.open = function(m, u) {
                                this.__mlM = m; this.__mlU = String(u || '').substring(0, 140);
                                return _open.apply(this, arguments);
                            };
                            XMLHttpRequest.prototype.send = function() {
                                const self = this;
                                self.addEventListener('loadend', function() {
                                    if (window.__mlNetLogs.length < 60) {
                                        window.__mlNetLogs.push((self.__mlM || 'XHR') + ' ' + (self.__mlU || '') + ' -> HTTP ' + self.status);
                                    }
                                });
                                return _send.apply(this, arguments);
                            };
                        }
                    })();
                """.trimIndent()

                val actionsRunnerJs = """
                    window.__mlRunAction = async function(act) {
                      const t = String(act.type || '').toLowerCase();
                      const sel = act.selector || '';
                      function findByText(txt) {
                        const q = String(txt || '').toLowerCase();
                        const all = document.querySelectorAll('button, a, [role="button"], input[type="submit"], label, li, span, div');
                        for (const el of all) {
                          const s = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                          if (s && s === q && el.offsetParent !== null) return el;
                        }
                        for (const el of all) {
                          const s = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                          if (s && s.indexOf(q) !== -1 && el.offsetParent !== null) return el;
                        }
                        return null;
                      }
                      function getEl() {
                        if (sel) {
                          const e = document.querySelector(sel);
                          if (e) return e;
                        }
                        if (act.text) return findByText(act.text);
                        return null;
                      }
                      try {
                        if (t === 'wait') {
                          const ms = Math.min(Math.max(Number(act.ms || 800), 50), 8000);
                          await new Promise(r => setTimeout(r, ms));
                          return 'waited ' + ms + 'ms';
                        }
                        if (t === 'wait_for') {
                          const timeout = Math.min(Math.max(Number(act.timeout_ms || 5000), 300), 10000);
                          const start = Date.now();
                          while (Date.now() - start < timeout) {
                            if (getEl()) return 'found ' + (sel || act.text);
                            await new Promise(r => setTimeout(r, 150));
                          }
                          return 'ERR: timeout waiting for ' + (sel || act.text);
                        }
                        if (t === 'click') {
                          const el = getEl();
                          if (!el) return 'ERR: element not found for click (' + (sel || act.text) + ')';
                          el.scrollIntoView({ block: 'center', behavior: 'instant' });
                          el.click();
                          return 'clicked ' + (sel || act.text);
                        }
                        if (t === 'type') {
                          const el = getEl();
                          if (!el) return 'ERR: element not found for type (' + sel + ')';
                          el.focus();
                          const val = String(act.text !== undefined ? act.text : (act.value || ''));
                          const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                          const desc = Object.getOwnPropertyDescriptor(proto, 'value');
                          if (desc && desc.set) desc.set.call(el, val); else el.value = val;
                          el.dispatchEvent(new Event('input', { bubbles: true }));
                          el.dispatchEvent(new Event('change', { bubbles: true }));
                          if (act.submit) {
                            el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                            if (el.form) el.form.submit();
                          }
                          return 'typed into ' + sel;
                        }
                        if (t === 'select') {
                          const el = getEl();
                          if (!el) return 'ERR: select not found (' + sel + ')';
                          el.value = String(act.value || '');
                          el.dispatchEvent(new Event('change', { bubbles: true }));
                          return 'selected ' + act.value + ' in ' + sel;
                        }
                        if (t === 'scroll') {
                          if (sel) {
                            const el = document.querySelector(sel);
                            if (el) el.scrollIntoView({ behavior: 'instant', block: 'center' });
                          } else {
                            window.scrollBy(Number(act.x || 0), Number(act.y || 500));
                          }
                          return 'scrolled';
                        }
                        if (t === 'eval') {
                          const fn = new Function(String(act.script || 'return document.title;'));
                          const out = await fn();
                          return 'eval: ' + (typeof out === 'object' ? JSON.stringify(out) : String(out));
                        }
                        return 'noop (' + t + ')';
                      } catch (e) {
                        return 'ERR: ' + String(e);
                      }
                    };
                """.trimIndent()

                val actionList = actionsJsonArray?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }.orEmpty()

                fun takeShot(view: WebView): String? {
                    return runCatching {
                        val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                        val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                        view.measure(wSpec, hSpec)
                        view.layout(0, 0, w, h)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        view.draw(Canvas(bmp))
                        val scaleMax = 680
                        val ratio = scaleMax.toFloat() / maxOf(w, h).toFloat()
                        val scaled = if (ratio < 1f) {
                            Bitmap.createScaledBitmap(bmp, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
                        } else bmp
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 68, out)
                        if (scaled !== bmp) bmp.recycle()
                        bmp.recycle()
                        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                    }.getOrNull()
                }

                try {
                    val stepLog = mutableListOf<String>()

                    webView = WebView(context.applicationContext).apply {
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        setWillNotDraw(false)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.allowFileAccess = false
                        settings.userAgentString =
                            "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

                        val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                        val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                        measure(wSpec, hSpec)
                        layout(0, 0, w, h)

                        addJavascriptInterface(object {
                            @JavascriptInterface
                            fun onActionDone(stepIdx: Int, resultStr: String) {
                                mainHandler.post {
                                    if (resumed.get()) return@post
                                    stepLog.add("${stepIdx + 1}. $resultStr")
                                    runNextStep(stepIdx + 1)
                                }
                            }

                            private fun finishReport() {
                                val view = webView ?: return
                                val summaryJs = """
                                    (function() {
                                        return JSON.stringify({
                                            title: document.title || "",
                                            url: location.href || "",
                                            uncaught: window.__mlUncaught || [],
                                            netLogs: window.__mlNetLogs || [],
                                            textPreview: document.body ? (document.body.innerText || "").replace(/\s+/g, " ").trim().substring(0, 1400) : ""
                                        });
                                    })();
                                """.trimIndent()
                                view.evaluateJavascript(summaryJs) { raw ->
                                    if (resumed.get()) return@evaluateJavascript
                                    if (captureScreenshot && screenshots.isEmpty()) {
                                        takeShot(view)?.let { screenshots.add("image/webp" to it) }
                                    }
                                    val obj = runCatching { json.parseToJsonElement(unwrapJsString(raw)).jsonObject }.getOrNull()
                                    val uncaught = obj?.get("uncaught")?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                                    val netLogs = obj?.get("netLogs")?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                                    errorCount += uncaught.size

                                    val report = buildString {
                                        append("=== تقرير أتمتة المتصفح WebView (${w}x${h}) ===\n")
                                        append("العنوان: ${obj?.get("title")?.jsonPrimitive?.content.orEmpty()}\n")
                                        append("الرابط الحالي: ${obj?.get("url")?.jsonPrimitive?.content.orEmpty()}\n")
                                        append("أخطاء Console/JS: $errorCount\n")
                                        if (stepLog.isNotEmpty()) {
                                            append("\n[خطوات التفاعل (${stepLog.size})]:\n${stepLog.joinToString("\n")}\n")
                                        }
                                        if (uncaught.isNotEmpty()) {
                                            append("\n[استثناءات غير معالجة]:\n${uncaught.joinToString("\n")}\n")
                                        }
                                        if (consoleLogs.isNotEmpty()) {
                                            append("\n[سجل Console (${consoleLogs.size})]:\n${consoleLogs.take(35).joinToString("\n")}\n")
                                        }
                                        if (netLogs.isNotEmpty()) {
                                            append("\n[طلبات Fetch/XHR]:\n${netLogs.take(30).joinToString("\n")}\n")
                                        }
                                        if (resourceLog.isNotEmpty()) {
                                            append("\n[أحدث الموارد المحمّلة (${resourceLog.size})]:\n${resourceLog.takeLast(18).joinToString("\n")}\n")
                                        }
                                        val prev = obj?.get("textPreview")?.jsonPrimitive?.content.orEmpty()
                                        if (prev.isNotBlank()) {
                                            append("\n[معاينة الصفحة]:\n$prev\n")
                                        }
                                        if (screenshots.isNotEmpty()) {
                                            append("\n(مرفق ${screenshots.size} لقطة شاشة بصرية للمراجعة.)")
                                        }
                                    }.trim()
                                    complete(Triple(errorCount == 0, report, screenshots))
                                }
                            }

                            private fun runNextStep(idx: Int) {
                                val view = webView ?: return
                                if (idx >= actionList.size) {
                                    mainHandler.postDelayed({ finishReport() }, 400L)
                                    return
                                }
                                val act = actionList[idx]
                                val type = act["type"]?.jsonPrimitive?.content?.lowercase().orEmpty()
                                if (type == "screenshot") {
                                    if (screenshots.size < 3) {
                                        takeShot(view)?.let { screenshots.add("image/webp" to it) }
                                    }
                                    stepLog.add("${idx + 1}. screenshot captured (${screenshots.size})")
                                    runNextStep(idx + 1)
                                    return
                                }
                                if (type == "goto") {
                                    val dest = act["url"]?.jsonPrimitive?.content.orEmpty()
                                    val fullDest = if (dest.startsWith("http")) dest else "https://workspace.monolith.local/${dest.trimStart('/')}"
                                    stepLog.add("${idx + 1}. goto $fullDest")
                                    view.loadUrl(fullDest)
                                    mainHandler.postDelayed({ runNextStep(idx + 1) }, 1600L)
                                    return
                                }
                                val actJsonStr = JSONObject.quote(act.toString())
                                val callJs = """
                                    $hooksJs
                                    $actionsRunnerJs
                                    (async function() {
                                      const res = await window.__mlRunAction(JSON.parse($actJsonStr));
                                      __MlAutoBridge.onActionDone($idx, String(res));
                                    })();
                                """.trimIndent()
                                view.evaluateJavascript(callJs, null)
                            }

                            fun startSequence() {
                                mainHandler.postDelayed({ runNextStep(0) }, 650L)
                            }
                        }.also { bridge ->
                            addJavascriptInterface(bridge, "__MlAutoBridge")
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val u = request?.url ?: return null
                                    if (u.scheme != "data" && resourceLog.size < 80) {
                                        resourceLog.add("${request.method} ${u.toString().take(120)}")
                                    }
                                    if (u.host != "workspace.monolith.local") return null
                                    val rel = u.path?.trimStart('/').orEmpty()
                                    val target = File(workspaceRoot, rel).canonicalFile
                                    if (!target.path.startsWith(baseCanonical.path) || !target.isFile) {
                                        return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                                    }
                                    return WebResourceResponse(guessWebMime(target.extension), "UTF-8", FileInputStream(target))
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    view?.evaluateJavascript(hooksJs, null)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (view == null || resumed.get()) return
                                    view.evaluateJavascript(hooksJs, null)
                                    if (!automationStarted) {
                                        automationStarted = true
                                        bridge.startSequence()
                                    }
                                }
                            }
                        }, "__MlAutoBridge")

                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                                if (msg != null) {
                                    val lvl = msg.messageLevel().name
                                    if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) errorCount++
                                    if (consoleLogs.size < 80) {
                                        consoleLogs.add("[$lvl L${msg.lineNumber()}] ${msg.message()}")
                                    }
                                }
                                return true
                            }
                        }

                        loadUrl(startUrl)
                    }

                    cont.invokeOnCancellation {
                        try {
                            webView?.stopLoading()
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                    }
                } catch (e: Exception) {
                    complete(Triple(false, "فشل تشغيل أتمتة المتصفح: ${e.message}", emptyList()))
                }
            }
        }

        outcome ?: Triple(false, "انتهت مهلة أتمتة المتصفح (${timeoutSeconds}ث).", emptyList())
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun renderAndTestHtmlInWebView(
        htmlContent: String?,
        relativeFilePath: String?,
        workspaceRoot: File,
        waitMs: Long = 1800L,
        testScript: String? = null,
        viewportWidth: Int = 720,
        viewportHeight: Int = 1280
    ): Triple<Boolean, String, String?> = withContext(Dispatchers.Main) {
        val w = viewportWidth.coerceIn(360, 1080)
        val h = viewportHeight.coerceIn(480, 1920)
        val safeWait = waitMs.coerceIn(500L, 6000L)
        val baseCanonical = workspaceRoot.canonicalFile

        if (htmlContent.isNullOrBlank() && relativeFilePath.isNullOrBlank()) {
            return@withContext Triple(false, "يرجى تمرير relative_path أو html_content.", null)
        }
        if (!relativeFilePath.isNullOrBlank()) {
            val f = File(workspaceRoot, relativeFilePath.trimStart('/')).canonicalFile
            if (!f.path.startsWith(baseCanonical.path) || !f.isFile) {
                return@withContext Triple(false, "ملف HTML غير موجود في workspace: $relativeFilePath", null)
            }
        }

        val outcome = withTimeoutOrNull(22_000L) {
            suspendCancellableCoroutine<Triple<Boolean, String, String?>> { cont ->
                val resumed = AtomicBoolean(false)
                val consoleLogs = mutableListOf<String>()
                var errorCount = 0
                var webView: WebView? = null

                fun complete(res: Triple<Boolean, String, String?>) {
                    if (resumed.compareAndSet(false, true)) {
                        try {
                            webView?.stopLoading()
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resume(res)
                    }
                }

                try {
                    webView = WebView(context.applicationContext).apply {
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        setWillNotDraw(false)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.allowFileAccess = false

                        val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                        val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                        measure(wSpec, hSpec)
                        layout(0, 0, w, h)

                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(msg: ConsoleMessage?): Boolean {
                                if (msg != null) {
                                    val lvl = msg.messageLevel().name
                                    if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR) errorCount++
                                    consoleLogs.add("[$lvl L${msg.lineNumber()}] ${msg.message()}")
                                }
                                return true
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val uri = request?.url ?: return null
                                if (uri.host != "workspace.monolith.local") return null
                                val rel = uri.path?.trimStart('/').orEmpty()
                                val target = File(workspaceRoot, rel).canonicalFile
                                if (!target.path.startsWith(baseCanonical.path) || !target.isFile) {
                                    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                                }
                                return WebResourceResponse(guessWebMime(target.extension), "UTF-8", FileInputStream(target))
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                if (view == null || resumed.get()) return
                                val errorHookJs = """
                                    window.__monolithUncaught = window.__monolithUncaught || [];
                                    window.addEventListener('error', function(e) {
                                        window.__monolithUncaught.push('Uncaught: ' + e.message + ' @' + e.lineno);
                                    });
                                    window.addEventListener('unhandledrejection', function(e) {
                                        window.__monolithUncaught.push('UnhandledPromise: ' + String(e.reason));
                                    });
                                """.trimIndent()
                                view.evaluateJavascript(errorHookJs, null)

                                mainHandler.postDelayed({
                                    if (resumed.get()) return@postDelayed

                                    val inspectAndFinish = { testEvalOutput: String ->
                                        val domSummaryJs = """
                                            (function() {
                                                var unc = window.__monolithUncaught || [];
                                                var rect = document.body ? document.body.getBoundingClientRect() : {width:0,height:0};
                                                var overflowX = document.documentElement ? (document.documentElement.scrollWidth > window.innerWidth) : false;
                                                return JSON.stringify({
                                                    title: document.title || "",
                                                    uncaught: unc,
                                                    bodyTextPreview: document.body ? (document.body.innerText || "").trim().substring(0, 600) : "",
                                                    childCount: document.body ? document.body.children.length : 0,
                                                    scrollWidth: document.documentElement ? document.documentElement.scrollWidth : 0,
                                                    innerWidth: window.innerWidth,
                                                    overflowX: overflowX,
                                                    bodyHeight: Math.round(rect.height || 0)
                                                });
                                            })();
                                        """.trimIndent()

                                        view.evaluateJavascript(domSummaryJs) { domRaw ->
                                            if (resumed.get()) return@evaluateJavascript
                                            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                            val canvas = Canvas(bmp)
                                            view.measure(wSpec, hSpec)
                                            view.layout(0, 0, w, h)
                                            view.draw(canvas)

                                            val scaleMax = 640
                                            val ratio = scaleMax.toFloat() / maxOf(w, h).toFloat()
                                            val scaled = if (ratio < 1f) {
                                                Bitmap.createScaledBitmap(bmp, (w * ratio).toInt().coerceAtLeast(1), (h * ratio).toInt().coerceAtLeast(1), true)
                                            } else bmp
                                            val out = ByteArrayOutputStream()
                                            scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 68, out)
                                            if (scaled !== bmp) bmp.recycle()
                                            bmp.recycle()
                                            val screenshotB64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)

                                            val domObj = runCatching {
                                                json.parseToJsonElement(unwrapJsString(domRaw)).jsonObject
                                            }.getOrNull()
                                            val uncaughtArr = domObj?.get("uncaught")?.jsonArray
                                                ?.map { it.jsonPrimitive.content }.orEmpty()
                                            errorCount += uncaughtArr.size

                                            val report = buildString {
                                                append("=== تقرير اختبار WebView (${w}x${h}) ===\n")
                                                append("العنوان: ${domObj?.get("title")?.jsonPrimitive?.content.orEmpty()}\n")
                                                append("العناصر داخل body: ${domObj?.get("childCount")?.jsonPrimitive?.content ?: "?"} | ارتفاع المحتوى: ${domObj?.get("bodyHeight")?.jsonPrimitive?.content ?: "?"}px | تجاوز أفقي (overflowX): ${domObj?.get("overflowX")?.jsonPrimitive?.content ?: "false"}\n")
                                                append("أخطاء Console/JS: $errorCount\n")
                                                if (uncaughtArr.isNotEmpty()) {
                                                    append("\n[استثناءات غير معالجة]:\n${uncaughtArr.joinToString("\n")}\n")
                                                }
                                                if (consoleLogs.isNotEmpty()) {
                                                    append("\n[سجل Console (${consoleLogs.size})]:\n${consoleLogs.take(40).joinToString("\n")}\n")
                                                }
                                                if (testEvalOutput.isNotBlank()) {
                                                    append("\n[نتيجة test_script]:\n$testEvalOutput\n")
                                                }
                                                val preview = domObj?.get("bodyTextPreview")?.jsonPrimitive?.content.orEmpty()
                                                if (preview.isNotBlank()) {
                                                    append("\n[معاينة النص الظاهر]:\n$preview\n")
                                                }
                                                append("\n(لقطة الشاشة الحقيقية للصفحة مرفقة للمراجعة البصرية.)")
                                            }.trim()

                                            complete(Triple(errorCount == 0, report, screenshotB64))
                                        }
                                    }

                                    if (!testScript.isNullOrBlank()) {
                                        view.evaluateJavascript("(function(){ try { return String((function(){ $testScript })()); } catch(e) { return 'TEST_ERR: ' + e; } })();") { evalOut ->
                                            mainHandler.postDelayed({
                                                inspectAndFinish(unwrapJsString(evalOut))
                                            }, 450L)
                                        }
                                    } else {
                                        inspectAndFinish("")
                                    }
                                }, safeWait)
                            }
                        }

                        if (!relativeFilePath.isNullOrBlank()) {
                            loadUrl("https://workspace.monolith.local/${relativeFilePath.trimStart('/')}")
                        } else {
                            loadDataWithBaseURL(
                                "https://workspace.monolith.local/",
                                htmlContent!!,
                                "text/html",
                                "UTF-8",
                                null
                            )
                        }
                    }

                    cont.invokeOnCancellation {
                        try {
                            webView?.stopLoading()
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                    }
                } catch (e: Exception) {
                    complete(Triple(false, "فشل تشغيل اختبار WebView: ${e.message}", null))
                }
            }
        }

        outcome ?: Triple(false, "انتهت مهلة اختبار صفحة الويب.", null)
    }

    private fun guessWebMime(ext: String): String {
        return when (ext.lowercase()) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "wasm" -> "application/wasm"
            else -> "text/plain"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun executeJavaScript(code: String, workspaceRoot: File? = null): Result<String> =
        withContext(Dispatchers.Main) {
            val outcome = withTimeoutOrNull(18_000L) {
                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    val logs = mutableListOf<String>()
                    var webView: WebView? = null

                    fun finish(res: Result<String>) {
                        if (resumed.compareAndSet(false, true)) {
                            try { webView?.destroy() } catch (_: Exception) {}
                            if (cont.isActive) cont.resume(res)
                        }
                    }

                    try {
                        webView = WebView(context.applicationContext).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true

                            if (workspaceRoot != null) {
                                addJavascriptInterface(WorkspaceJsFsBridge(workspaceRoot), "MonolithFS")
                            }

                            addJavascriptInterface(object {
                                @JavascriptInterface
                                fun resolve(payloadJson: String) {
                                    finish(Result.success(payloadJson))
                                }
                            }, "__MonolithAsyncBridge")

                            webChromeClient = object : WebChromeClient() {
                                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                    consoleMessage?.message()?.let { logs.add(it) }
                                    return true
                                }
                            }

                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    val quotedCode = JSONObject.quote(code)
                                    val wrapped = """
                                        (async function() {
                                            var __out = [];
                                            var __origLog = console.log;
                                            var __origErr = console.error;
                                            console.log = function() {
                                                __out.push(Array.prototype.slice.call(arguments).map(function(x) {
                                                    return typeof x === 'object' ? JSON.stringify(x) : String(x);
                                                }).join(' '));
                                            };
                                            console.error = function() {
                                                __out.push('[ERR] ' + Array.prototype.slice.call(arguments).map(String).join(' '));
                                            };
                                            try {
                                                var __fn = new Function("return (async function() {\n" + $quotedCode + "\n})();");
                                                var __ret = await __fn();
                                                __MonolithAsyncBridge.resolve(JSON.stringify({
                                                    ok: true,
                                                    logs: __out,
                                                    result: __ret === undefined ? null : (typeof __ret === 'object' ? JSON.stringify(__ret, null, 2) : String(__ret))
                                                }));
                                            } catch (e) {
                                                __MonolithAsyncBridge.resolve(JSON.stringify({
                                                    ok: false,
                                                    logs: __out,
                                                    error: String(e && e.stack ? e.stack : e)
                                                }));
                                            } finally {
                                                console.log = __origLog;
                                                console.error = __origErr;
                                            }
                                        })();
                                    """.trimIndent()
                                    view?.evaluateJavascript(wrapped, null)
                                }
                            }
                            loadDataWithBaseURL("https://localhost/", "<html><body></body></html>", "text/html", "utf-8", null)
                        }

                        cont.invokeOnCancellation {
                            try { webView?.destroy() } catch (_: Exception) {}
                        }
                    } catch (e: Exception) {
                        finish(Result.failure(e))
                    }
                }
            }

            if (outcome == null) {
                return@withContext Result.failure(Exception("انتهت مهلة تنفيذ JavaScript (18 ثانية)"))
            }

            outcome.mapCatching { raw ->
                val obj = json.parseToJsonElement(raw).jsonObject
                val ok = obj["ok"]?.jsonPrimitive?.content == "true"
                val outLogs = obj["logs"]?.jsonArray?.joinToString("\n") { it.jsonPrimitive.content }.orEmpty()
                val retVal = obj["result"]?.jsonPrimitive?.content
                val errVal = obj["error"]?.jsonPrimitive?.content

                val msg = buildString {
                    if (!ok && !errVal.isNullOrBlank()) append("خطأ برمجي: $errVal\n")
                    if (outLogs.isNotBlank()) append("المخرجات (Console):\n$outLogs\n")
                    if (!retVal.isNullOrBlank() && retVal != "null") append("القيمة المُرجعة:\n$retVal")
                    if (isEmpty()) append("تم التنفيذ بنجاح (لا توجد مخرجات مطبوعة).")
                }.trim()
                if (!ok) throw IllegalStateException(msg)
                msg
            }
        }

    /**
     * فاحص ومترجم TypeScript الحقيقي (tsc 5.6.3) مع تمرير lib.dom.d.ts وlib.es2022*.d.ts كاملة
     * بالإضافة لتعريفات Node.js الأساسية (fixes TS2584 Cannot find name 'console')!
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun runTypeScriptCheck(
        entryFileOrCode: String,
        workspaceRoot: File,
        cachedTsFile: File,
        emitJs: Boolean = false
    ): Pair<Boolean, String> = withContext(Dispatchers.Main) {
        val baseCanonical = workspaceRoot.canonicalFile
        val tsFilesMap = linkedMapOf<String, String>()
        baseCanonical.walkTopDown().onEnter { d ->
            d.name != ".monolith_vcs" && d.name != "node_modules" && d.name != ".monolith_logs"
        }.forEach { f ->
            if (f.isFile && (f.extension in setOf("ts", "tsx", "d.ts", "json")) && f.length() < 512_000) {
                tsFilesMap[f.relativeTo(baseCanonical).path] = f.readText()
            }
        }

        val isInlineSnippet = !tsFilesMap.containsKey(entryFileOrCode.trimStart('/'))
        val targetVirtualPath = if (isInlineSnippet) "__snippet.ts" else entryFileOrCode.trimStart('/')
        if (isInlineSnippet) {
            tsFilesMap[targetVirtualPath] = entryFileOrCode
        }

        val tsLibsDir = File(cachedTsFile.parentFile, "ts_libs")
        val loadedLibNames = mutableListOf<String>()
        if (tsLibsDir.isDirectory) {
            tsLibsDir.listFiles()?.forEach { libFile ->
                if (libFile.isFile && libFile.name.endsWith(".d.ts") && !tsFilesMap.containsKey(libFile.name)) {
                    tsFilesMap[libFile.name] = libFile.readText()
                    loadedLibNames.add(libFile.name)
                }
            }
        }

        val hasDomLib = loadedLibNames.any { it.equals("lib.dom.d.ts", ignoreCase = true) }
        val hasEs2022Lib = loadedLibNames.any { it.contains("es2022", ignoreCase = true) }

        if (!hasDomLib || !hasEs2022Lib) {
            // تعريفات شاملة مدمجة للـ DOM وES2022 عند عدم اكتمال مكتبات lib على القرص
            tsFilesMap["__monolith_fallback_globals.d.ts"] = """
                interface Boolean {}
                interface Function { (...args: any[]): any; call(...args: any[]): any; apply(thisArg: any, args?: any): any; bind(thisArg: any, ...args: any[]): any; }
                interface IArguments { [index: number]: any; length: number; }
                interface Number { toFixed(d?: number): string; toString(r?: number): string; }
                interface Object { toString(): string; valueOf(): Object; hasOwnProperty(v: string | number | symbol): boolean; }
                interface RegExp { test(s: string): boolean; exec(s: string): any; }
                interface String { length: number; charAt(i: number): string; slice(s?: number, e?: number): string; split(sep: any): string[]; trim(): string; toLowerCase(): string; toUpperCase(): string; includes(s: string): boolean; replace(a: any, b: any): string; replaceAll?(a: any, b: any): string; startsWith(s: string): boolean; endsWith(s: string): boolean; match(r: any): any; padStart(len: number, fill?: string): string; padEnd(len: number, fill?: string): string; }
                interface Array<T> { length: number; [n: number]: T; push(...items: T[]): number; pop(): T | undefined; shift(): T | undefined; unshift(...items: T[]): number; map<U>(cb: (v: T, i: number, a: T[]) => U): U[]; filter(cb: (v: T, i: number, a: T[]) => any): T[]; forEach(cb: (v: T, i: number, a: T[]) => void): void; find(cb: (v: T, i: number, a: T[]) => any): T | undefined; some(cb: (v: T, i: number, a: T[]) => any): boolean; every(cb: (v: T, i: number, a: T[]) => any): boolean; reduce<U>(cb: (acc: U, v: T, i: number) => U, init: U): U; join(sep?: string): string; slice(s?: number, e?: number): T[]; includes(v: T): boolean; indexOf(v: T): number; at(i: number): T | undefined; sort(cmp?: (a: T, b: T) => number): this; concat(...items: any[]): T[]; flat(d?: number): any[]; }
                interface ReadonlyArray<T> { readonly length: number; readonly [n: number]: T; }
                interface Promise<T> { then<R = T>(onf?: ((v: T) => R | PromiseLike<R>) | null, onr?: ((e: any) => any) | null): Promise<R>; catch<R = never>(onr?: ((e: any) => R | PromiseLike<R>) | null): Promise<T | R>; finally(onf?: (() => void) | null): Promise<T>; }
                interface PromiseLike<T> { then<R = T>(onf?: ((v: T) => R | PromiseLike<R>) | null): PromiseLike<R>; }
                interface PromiseConstructor { new <T>(exec: (resolve: (v: T | PromiseLike<T>) => void, reject: (r?: any) => void) => void): Promise<T>; resolve<T>(v: T | PromiseLike<T>): Promise<T>; resolve(): Promise<void>; reject<T = never>(r?: any): Promise<T>; all<T>(values: ReadonlyArray<T | PromiseLike<T>>): Promise<any[]>; allSettled<T>(values: ReadonlyArray<T | PromiseLike<T>>): Promise<any[]>; race<T>(values: ReadonlyArray<T | PromiseLike<T>>): Promise<any>; }
                declare var Promise: PromiseConstructor;
                interface Error { name: string; message: string; stack?: string; cause?: unknown; }
                declare var Error: { new (msg?: string, opts?: any): Error; (msg?: string): Error; };
                interface Map<K, V> { size: number; get(k: K): V | undefined; set(k: K, v: V): this; has(k: K): boolean; delete(k: K): boolean; clear(): void; forEach(cb: (v: V, k: K) => void): void; entries(): any; keys(): any; values(): any; }
                declare var Map: { new <K = any, V = any>(): Map<K, V>; };
                interface Set<T> { size: number; add(v: T): this; has(v: T): boolean; delete(v: T): boolean; clear(): void; forEach(cb: (v: T) => void): void; values(): any; }
                declare var Set: { new <T = any>(vals?: ReadonlyArray<T>): Set<T>; };
                interface Date { getTime(): number; toISOString(): string; }
                declare var Date: { new (v?: any): Date; now(): number; };
                declare var Math: { abs(x: number): number; floor(x: number): number; ceil(x: number): number; round(x: number): number; max(...x: number[]): number; min(...x: number[]): number; pow(x: number, y: number): number; sqrt(x: number): number; random(): number; sin(x: number): number; cos(x: number): number; tan(x: number): number; PI: number; };
                declare var JSON: { parse(t: string): any; stringify(v: any, r?: any, s?: any): string; };
                declare var console: { log(...a: any[]): void; error(...a: any[]): void; warn(...a: any[]): void; info(...a: any[]): void; debug(...a: any[]): void; table(...a: any[]): void; };
                declare function setTimeout(cb: (...a: any[]) => void, ms?: number): any;
                declare function clearTimeout(id: any): void;
                declare function setInterval(cb: (...a: any[]) => void, ms?: number): any;
                declare function clearInterval(id: any): void;
                declare function parseInt(s: string, r?: number): number;
                declare function parseFloat(s: string): number;
                declare function isNaN(n: number): boolean;
                declare var Object: { keys(o: any): string[]; values(o: any): any[]; entries(o: any): [string, any][]; fromEntries(e: any): any; assign(...a: any[]): any; freeze<T>(o: T): T; hasOwn(o: any, k: string | number | symbol): boolean; };
                declare var Array: { isArray(a: any): a is any[]; from<T = any>(a: any): T[]; };
                declare var globalThis: any;
                declare var window: any;
                declare var document: any;
                declare var navigator: any;
                declare var crypto: any;
                declare var TextEncoder: any;
                declare var TextDecoder: any;
                declare var URL: any;
                declare var URLSearchParams: any;
                declare var WebSocket: any;
                declare function fetch(url: any, init?: any): Promise<any>;
                type Partial<T> = { [P in keyof T]?: T[P]; };
                type Required<T> = { [P in keyof T]-?: T[P]; };
                type Readonly<T> = { readonly [P in keyof T]: T[P]; };
                type Record<K extends keyof any, T> = { [P in K]: T; };
                type Pick<T, K extends keyof T> = { [P in K]: T[P]; };
                type Omit<T, K extends keyof any> = Pick<T, Exclude<keyof T, K>>;
                type Exclude<T, U> = T extends U ? never : T;
                type Extract<T, U> = T extends U ? T : never;
                type NonNullable<T> = T & {};
                type ReturnType<T extends (...args: any) => any> = T extends (...args: any) => infer R ? R : any;
            """.trimIndent()
            loadedLibNames.add("__monolith_fallback_globals.d.ts")
        }

        // دعم خفيف لتعريفات Node.js الشائعة (process, Buffer, __dirname, module, exports, require)
        tsFilesMap["__monolith_node_shim.d.ts"] = """
            declare var process: { env: Record<string, string | undefined>; argv: string[]; cwd(): string; exit(code?: number): never; platform: string; version: string; stdout: any; stderr: any; };
            declare var Buffer: { from(data: any, enc?: string): any; alloc(size: number): any; isBuffer(x: any): boolean; };
            declare var __dirname: string;
            declare var __filename: string;
            declare var require: (id: string) => any;
            declare var module: { exports: any };
            declare var exports: any;
        """.trimIndent()
        loadedLibNames.add("__monolith_node_shim.d.ts")

        val useLocalTs = cachedTsFile.exists() && cachedTsFile.length() > 100_000
        val tsScriptSrc = if (useLocalTs) {
            "https://ts.monolith.local/typescript.js"
        } else {
            "https://cdn.jsdelivr.net/npm/typescript@5.6.3/lib/typescript.js"
        }

        val filesPayloadJson = buildJsonObject {
            tsFilesMap.forEach { (k, v) -> put(k, v) }
        }.toString()
        val libsArrayJson = JSONArray(loadedLibNames).toString()

        val htmlHost = """
            <!DOCTYPE html>
            <html>
            <head><meta charset="utf-8"><script src="$tsScriptSrc"></script></head>
            <body>
            <script>
              window.__runTsCheck = function(filesJson, libsJson, entryName, doEmit, inlineOnly) {
                try {
                  if (typeof ts === 'undefined') {
                    return JSON.stringify({ ok: false, report: "تعذر تحميل مترجم TypeScript (تأكد من الإنترنت أو ثبّت typescript.js من الترسانة)." });
                  }
                  const files = JSON.parse(filesJson);
                  const libs = JSON.parse(libsJson || "[]");
                  const opts = {
                    target: ts.ScriptTarget.ES2022,
                    module: ts.ModuleKind.ESNext,
                    jsx: ts.JsxEmit.React,
                    strict: true,
                    noEmit: !doEmit,
                    noLib: true, // نمرر جميع ملفات lib.*.d.ts صراحة داخل rootNames لضمان تحميل DOM + ES2022!
                    skipLibCheck: true,
                    skipDefaultLibCheck: true,
                    esModuleInterop: true
                  };
                  const emitted = {};
                  const host = {
                    getSourceFile: function(fileName, langVersion) {
                      const clean = fileName.replace(/^\/+/, '');
                      const src = files[clean];
                      return src !== undefined ? ts.createSourceFile(clean, src, langVersion, true) : undefined;
                    },
                    getDefaultLibFileName: function() { return "lib.es5.d.ts"; },
                    writeFile: function(name, text) { emitted[name] = text; },
                    getCurrentDirectory: function() { return ""; },
                    getDirectories: function() { return []; },
                    fileExists: function(fileName) { return files[fileName.replace(/^\/+/, '')] !== undefined; },
                    readFile: function(fileName) { return files[fileName.replace(/^\/+/, '')]; },
                    getCanonicalFileName: function(f) { return f; },
                    useCaseSensitiveFileNames: function() { return true; },
                    getNewLine: function() { return "\n"; }
                  };
                  const userRoots = inlineOnly
                    ? [entryName]
                    : Object.keys(files).filter(k => (k.endsWith('.ts') || k.endsWith('.tsx')) && !k.endsWith('.d.ts'));
                  const rootNames = Array.from(new Set([...(userRoots.length ? userRoots : [entryName]), ...libs]));

                  const program = ts.createProgram(rootNames, opts, host);
                  const diags = ts.getPreEmitDiagnostics(program);
                  const formatted = diags.map(d => {
                    const msg = ts.flattenDiagnosticMessageText(d.messageText, "\n");
                    if (d.file && d.start !== undefined) {
                      const pos = d.file.getLineAndCharacterOfPosition(d.start);
                      return d.file.fileName + ":" + (pos.line + 1) + ":" + (pos.character + 1) + " - TS" + d.code + ": " + msg;
                    }
                    return "TS" + d.code + ": " + msg;
                  });
                  if (doEmit) {
                    program.emit();
                  }
                  return JSON.stringify({
                    ok: formatted.length === 0,
                    errorCount: formatted.length,
                    libsLoaded: libs.length,
                    diagnostics: formatted,
                    emitted: emitted
                  });
                } catch (err) {
                  return JSON.stringify({ ok: false, report: "خطأ داخلي أثناء فحص TypeScript: " + String(err && err.stack ? err.stack : err) });
                }
              };
            </script>
            </body>
            </html>
        """.trimIndent()

        val rawOut = withTimeoutOrNull(45_000L) {
            suspendCancellableCoroutine<String?> { cont ->
                val resumed = AtomicBoolean(false)
                var wv: WebView? = null
                fun finish(s: String?) {
                    if (resumed.compareAndSet(false, true)) {
                        try { wv?.destroy() } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(s)
                    }
                }
                wv = WebView(context.applicationContext).apply {
                    settings.javaScriptEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url ?: return null
                            if (u.host == "ts.monolith.local") {
                                if (u.path == "/index.html") {
                                    return WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(htmlHost.toByteArray(Charsets.UTF_8)))
                                }
                                if (u.path == "/typescript.js" && cachedTsFile.exists()) {
                                    val r = WebResourceResponse("application/javascript", "UTF-8", FileInputStream(cachedTsFile))
                                    r.responseHeaders = mapOf(
                                        "Access-Control-Allow-Origin" to "*",
                                        "Cross-Origin-Resource-Policy" to "cross-origin"
                                    )
                                    return r
                                }
                            }
                            return null
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            val checkJs = """
                                (function() {
                                  if (typeof ts !== 'undefined' && typeof window.__runTsCheck === 'function') {
                                    return window.__runTsCheck(${JSONObject.quote(filesPayloadJson)}, ${JSONObject.quote(libsArrayJson)}, ${JSONObject.quote(targetVirtualPath)}, $emitJs, $isInlineSnippet);
                                  }
                                  return "__WAIT__";
                                })();
                            """.trimIndent()
                            fun poll(remaining: Int) {
                                if (resumed.get()) return
                                view?.evaluateJavascript(checkJs) { out ->
                                    val un = unwrapJsString(out)
                                    if (un == "__WAIT__" && remaining > 0) {
                                        view.postDelayed({ poll(remaining - 1) }, 120L)
                                    } else if (un == "__WAIT__") {
                                        finish("""{"ok":false,"report":"تعذر تهيئة مترجم TypeScript في المهلة المحددة."}""")
                                    } else {
                                        finish(un)
                                    }
                                }
                            }
                            poll(80)
                        }
                    }
                    loadUrl("https://ts.monolith.local/index.html")
                }
                cont.invokeOnCancellation {
                    try { wv?.destroy() } catch (_: Exception) {}
                }
            }
        }

        if (rawOut.isNullOrBlank()) {
            return@withContext false to "انتهت مهلة فحص TypeScript."
        }

        try {
            val obj = json.parseToJsonElement(rawOut).jsonObject
            obj["report"]?.jsonPrimitive?.content?.let { return@withContext false to it }
            val ok = obj["ok"]?.jsonPrimitive?.content == "true"
            val libsCnt = obj["libsLoaded"]?.jsonPrimitive?.content ?: "0"
            val diags = obj["diagnostics"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            val emitted = obj["emitted"]?.jsonObject
            val report = buildString {
                if (ok) {
                    append("✓ اجتاز TypeScript الفحص بنجاح (0 أخطاء | مكتبات التعريف المفعّلة: $libsCnt).")
                } else {
                    append("تم اكتشاف ${diags.size} خطأ TypeScript (مكتبات مفعّلة: $libsCnt):\n")
                    append(diags.take(60).joinToString("\n"))
                }
                if (emitJs && emitted != null && emitted.isNotEmpty()) {
                    append("\n\n[JavaScript المُترجم]:\n")
                    emitted.entries.take(3).forEach { (k, v) ->
                        append("--- $k ---\n${v.jsonPrimitive.content.take(8000)}\n")
                    }
                }
            }
            ok to report
        } catch (e: Exception) {
            false to "تعذر تحليل مخرجات TypeScript: ${e.message}"
        }
    }

    /**
     * محزّم ومترجم JS/TS/JSX فائق السرعة عبر esbuild-wasm (يعمل محلياً داخل التطبيق حتى بدون Node.js)
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun runEsbuildBundle(
        entryFile: String,
        outputFile: String,
        workspaceRoot: File,
        cachedEsbuildDir: File,
        minify: Boolean = true,
        format: String = "iife"
    ): Pair<Boolean, String> = withContext(Dispatchers.Main) {
        val baseCanonical = workspaceRoot.canonicalFile
        val cleanEntry = entryFile.trimStart('/')
        if (!File(workspaceRoot, cleanEntry).isFile) {
            return@withContext false to "ملف الإدخال غير موجود في workspace: $entryFile"
        }

        val filesMap = linkedMapOf<String, String>()
        baseCanonical.walkTopDown().onEnter { d ->
            d.name != ".monolith_vcs" && d.name != ".monolith_logs" && d.name != "node_modules"
        }.forEach { f ->
            if (f.isFile && f.extension in setOf("js", "mjs", "cjs", "ts", "tsx", "jsx", "json", "css") && f.length() < 512_000) {
                filesMap[f.relativeTo(baseCanonical).path] = f.readText()
            }
        }

        val localJs = File(cachedEsbuildDir, "browser.min.js")
        val localWasm = File(cachedEsbuildDir, "esbuild.wasm")
        val useLocal = localJs.isFile && localJs.length() > 10_000L && localWasm.isFile && localWasm.length() > 100_000L
        val jsUrl = if (useLocal) "https://esbuild.monolith.local/browser.min.js" else "https://cdn.jsdelivr.net/npm/esbuild-wasm@0.28.2/lib/browser.min.js"
        val wasmUrl = if (useLocal) "https://esbuild.monolith.local/esbuild.wasm" else "https://cdn.jsdelivr.net/npm/esbuild-wasm@0.28.2/esbuild.wasm"

        val filesJson = buildJsonObject { filesMap.forEach { (k, v) -> put(k, v) } }.toString()
        val html = """
            <!DOCTYPE html>
            <html>
            <head><meta charset="utf-8"><script src="$jsUrl"></script></head>
            <body>
            <script>
              window.__runEsbuild = async function(filesJson, entry, doMin, fmt) {
                try {
                  if (typeof esbuild === 'undefined') throw new Error('esbuild-wasm failed to load');
                  if (!window.__esbInit) {
                    await esbuild.initialize({ wasmURL: '$wasmUrl', worker: false });
                    window.__esbInit = true;
                  }
                  const vfs = JSON.parse(filesJson);
                  function resolveVfs(path, importer) {
                    let base = path.replace(/^\/+/, '');
                    if (path.startsWith('.') && importer) {
                      const dir = importer.includes('/') ? importer.substring(0, importer.lastIndexOf('/')) : '';
                      const parts = (dir ? dir + '/' + path : path).split('/');
                      const stack = [];
                      for (const p of parts) {
                        if (!p || p === '.') continue;
                        if (p === '..') stack.pop(); else stack.push(p);
                      }
                      base = stack.join('/');
                    }
                    const exts = ['', '.ts', '.tsx', '.js', '.jsx', '.mjs', '.json', '/index.ts', '/index.js'];
                    for (const e of exts) {
                      if (vfs[base + e] !== undefined) return base + e;
                    }
                    return null;
                  }
                  const plugin = {
                    name: 'monolith-vfs',
                    setup(build) {
                      build.onResolve({ filter: /.*/ }, args => {
                        if (/^https?:\/\//.test(args.path)) return { path: args.path, external: true };
                        const found = resolveVfs(args.path, args.importer);
                        if (found) return { path: found, namespace: 'vfs' };
                        return { errors: [{ text: 'Cannot resolve: ' + args.path }] };
                      });
                      build.onLoad({ filter: /.*/, namespace: 'vfs' }, args => {
                        const content = vfs[args.path] || '';
                        const ext = args.path.split('.').pop();
                        const loader = ({ ts: 'ts', tsx: 'tsx', jsx: 'jsx', json: 'json', css: 'css' })[ext] || 'js';
                        return { contents: content, loader: loader };
                      });
                    }
                  };
                  const result = await esbuild.build({
                    entryPoints: [entry],
                    bundle: true,
                    minify: doMin,
                    format: fmt,
                    write: false,
                    plugins: [plugin]
                  });
                  const outText = result.outputFiles && result.outputFiles[0] ? result.outputFiles[0].text : '';
                  __EsbBridge.done(JSON.stringify({ ok: true, code: outText, warnings: result.warnings || [] }));
                } catch (e) {
                  __EsbBridge.done(JSON.stringify({ ok: false, error: String(e && e.message ? e.message : e) }));
                }
              };
            </script>
            </body>
            </html>
        """.trimIndent()

        val rawOut = withTimeoutOrNull(45_000L) {
            suspendCancellableCoroutine<String?> { cont ->
                val resumed = AtomicBoolean(false)
                var wv: WebView? = null
                fun finish(s: String?) {
                    if (resumed.compareAndSet(false, true)) {
                        try { wv?.destroy() } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(s)
                    }
                }
                wv = WebView(context.applicationContext).apply {
                    settings.javaScriptEnabled = true
                    addJavascriptInterface(object {
                        @JavascriptInterface
                        fun done(payload: String) = finish(payload)
                    }, "__EsbBridge")
                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url ?: return null
                            if (u.host != "esbuild.monolith.local") return null
                            return when (u.path) {
                                "/index.html" -> WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)))
                                "/browser.min.js" -> if (localJs.isFile) {
                                    WebResourceResponse("text/javascript", "UTF-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), FileInputStream(localJs))
                                } else null
                                "/esbuild.wasm" -> if (localWasm.isFile) {
                                    WebResourceResponse("application/wasm", null, 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), FileInputStream(localWasm))
                                } else null
                                else -> null
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            val safeFmt = if (format in setOf("esm", "iife", "cjs")) format else "iife"
                            val trigger = "window.__runEsbuild(${JSONObject.quote(filesJson)}, ${JSONObject.quote(cleanEntry)}, $minify, ${JSONObject.quote(safeFmt)});"
                            view?.evaluateJavascript(trigger, null)
                        }
                    }
                    loadUrl("https://esbuild.monolith.local/index.html")
                }
                cont.invokeOnCancellation {
                    try { wv?.destroy() } catch (_: Exception) {}
                }
            }
        }

        if (rawOut.isNullOrBlank()) return@withContext false to "انتهت مهلة التحزيم بـ esbuild-wasm."
        return@withContext try {
            val obj = json.parseToJsonElement(rawOut).jsonObject
            if (obj["ok"]?.jsonPrimitive?.content == "true") {
                val bundled = obj["code"]?.jsonPrimitive?.content.orEmpty()
                val dest = File(workspaceRoot, outputFile.trimStart('/')).canonicalFile
                if (!dest.path.startsWith(baseCanonical.path)) return@withContext false to "مسار الإخراج غير مسموح: $outputFile"
                dest.parentFile?.mkdirs()
                dest.writeText(bundled)
                true to "تم تحزيم المشروع بنجاح عبر esbuild-wasm → $outputFile (${bundled.toByteArray().size} بايت)"
            } else {
                false to "خطأ esbuild: ${obj["error"]?.jsonPrimitive?.content.orEmpty()}"
            }
        } catch (e: Exception) {
            false to "تعذر تحليل ناتج esbuild: ${e.message}"
        }
    }

    private fun unwrapJsString(raw: String?): String {
        if (raw == null || raw == "null") return ""
        return try {
            val el = json.parseToJsonElement(raw)
            if (el is kotlinx.serialization.json.JsonPrimitive && el.isString) el.content else raw
        } catch (_: Exception) {
            raw
        }
    }

    private class WorkspaceJsFsBridge(private val workspaceRoot: File) {
        private val baseCanonical = workspaceRoot.canonicalFile

        private fun resolveSafe(relPath: String): File? {
            val clean = relPath.trim().trimStart('/')
            val f = File(workspaceRoot, clean).canonicalFile
            return if (f.path.startsWith(baseCanonical.path)) f else null
        }

        @JavascriptInterface
        fun readFile(relPath: String): String {
            val f = resolveSafe(relPath) ?: return ""
            return if (f.isFile) f.readText() else ""
        }

        @JavascriptInterface
        fun writeFile(relPath: String, content: String): Boolean {
            val f = resolveSafe(relPath) ?: return false
            f.parentFile?.mkdirs()
            f.writeText(content)
            return true
        }

        @JavascriptInterface
        fun appendFile(relPath: String, content: String): Boolean {
            val f = resolveSafe(relPath) ?: return false
            f.parentFile?.mkdirs()
            f.appendText(content)
            return true
        }

        @JavascriptInterface
        fun exists(relPath: String): Boolean {
            val f = resolveSafe(relPath) ?: return false
            return f.exists()
        }

        @JavascriptInterface
        fun mkdir(relPath: String): Boolean {
            val f = resolveSafe(relPath) ?: return false
            return f.mkdirs()
        }

        @JavascriptInterface
        fun deleteFile(relPath: String): Boolean {
            val f = resolveSafe(relPath) ?: return false
            return if (f != baseCanonical) f.deleteRecursively() else false
        }

        @JavascriptInterface
        fun listFiles(subDir: String): String {
            val f = resolveSafe(subDir) ?: return "[]"
            if (!f.exists()) return "[]"
            val list = f.walkTopDown().filter { it.isFile && !it.absolutePath.contains("/.monolith_vcs/") }
                .take(150).map { it.relativeTo(baseCanonical).path }.toList()
            return JSONArray(list).toString()
        }
    }
}
