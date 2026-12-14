package com.yahea.bot.network

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yahea.bot.data.GroundingSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class GoogleWebViewSearcher(
    private val context: Context,
    private val json: Json
) {
    fun hasGoogleSessionCookies(): Boolean {
        return try {
            val cm = CookieManager.getInstance()
            val c1 = cm.getCookie("https://www.google.com").orEmpty()
            val c2 = cm.getCookie("https://accounts.google.com").orEmpty()
            c1.contains("SID=") || c1.contains("HSID=") || c2.contains("SID=") || c1.contains("NID=")
        } catch (_: Exception) {
            false
        }
    }

    /**
     * ينفذ بحثاً حقيقياً على محرك بحث Google العالمي باستخدام جلسة WebView وحسابك الشخصي إن تم تسجيل الدخول
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun searchGoogle(query: String): Result<Pair<String, List<GroundingSource>>> =
        withContext(Dispatchers.Main) {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "https://www.google.com/search?q=$encoded&hl=ar&num=10"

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

                    try {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)

                        webView = WebView(context.applicationContext).apply {
                            cm.setAcceptThirdPartyCookies(this, true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadsImagesAutomatically = false // تسريع فائق على الـ 3G بدون تنزيل صور نتائج البحث
                            settings.blockNetworkImage = true
                            settings.userAgentString =
                                "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (url == null || url == "about:blank" || resumed.get()) return
                                    val extractJs = """
                                        (function() {
                                            try {
                                                var titleLower = (document.title || "").toLowerCase();
                                                var bodyText = (document.body ? document.body.innerText : "") || "";
                                                if (titleLower.indexOf("sorry") !== -1 || bodyText.indexOf("unusual traffic") !== -1) {
                                                    return { blocked: true, items: [] };
                                                }
                                                var results = [];
                                                var seen = {};
                                                var h3s = document.querySelectorAll("h3");
                                                for (var i = 0; i < h3s.length; i++) {
                                                    var h3 = h3s[i];
                                                    var a = h3.closest("a");
                                                    if (!a) {
                                                        var p = h3.parentElement;
                                                        while (p && p.tagName !== "A") p = p.parentElement;
                                                        a = p;
                                                    }
                                                    if (!a || !a.href) continue;
                                                    var href = a.href;
                                                    if (href.indexOf("http") !== 0 || href.indexOf("google.com/search") !== -1) continue;
                                                    if (seen[href]) continue;
                                                    seen[href] = true;
                                                    var card = h3.closest("div.MjjYud, div.g, div.xpd, div[data-hveid]") || h3.parentElement.parentElement;
                                                    var snippet = card ? (card.innerText || "").replace(/\s+/g, " ").trim() : "";
                                                    var title = (h3.innerText || "").trim();
                                                    if (title.length > 0) {
                                                        results.push({
                                                            title: title,
                                                            url: href,
                                                            snippet: snippet.substring(0, 380)
                                                        });
                                                    }
                                                    if (results.length >= 8) break;
                                                }
                                                return { blocked: false, items: results };
                                            } catch (e) {
                                                return { blocked: false, items: [], err: String(e) };
                                            }
                                        })();
                                    """.trimIndent()

                                    view?.postDelayed({
                                        if (resumed.get()) return@postDelayed
                                        view.evaluateJavascript(extractJs) { jsRes ->
                                            finish(jsRes)
                                        }
                                    }, 450L)
                                }

                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?
                                ) {
                                    if (request?.isForMainFrame == true) {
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
                return@withContext Result.failure(Exception("تعذر الوصول السريع لصفحة Google"))
            }

            try {
                val parsedEl = json.parseToJsonElement(rawJson)
                val obj = if (parsedEl is kotlinx.serialization.json.JsonPrimitive && parsedEl.isString) {
                    json.parseToJsonElement(parsedEl.content).jsonObject
                } else {
                    parsedEl.jsonObject
                }

                val blocked = obj["blocked"]?.jsonPrimitive?.content == "true"
                if (blocked) {
                    return@withContext Result.failure(
                        Exception("طلب Google تحققاً أمنياً؛ سجل الدخول بحسابك من الإعدادات ثم أعد البحث.")
                    )
                }

                val items = obj["items"]?.jsonArray ?: return@withContext Result.failure(Exception("نتائج فارغة"))
                val sources = mutableListOf<GroundingSource>()
                val sb = StringBuilder()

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

                if (sources.isEmpty()) {
                    Result.failure(Exception("لم يعثر Google WebView على نتائج نصية"))
                } else {
                    Result.success(sb.toString().trim() to sources)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * بيئة تنفيذ JavaScript حقيقية (V8 Engine) لأدوات البرمجة والحساب والتحليل
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun executeJavaScript(code: String): Result<String> = withContext(Dispatchers.Main) {
        val outcome = withTimeoutOrNull(12_000L) {
            suspendCancellableCoroutine { cont ->
                val resumed = AtomicBoolean(false)
                val logs = mutableListOf<String>()
                var webView: WebView? = null

                fun finish(res: Result<String>) {
                    if (resumed.compareAndSet(false, true)) {
                        try {
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resume(res)
                    }
                }

                try {
                    webView = WebView(context.applicationContext).apply {
                        settings.javaScriptEnabled = true
                        webChromeClient = object : WebChromeClient() {
                            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                consoleMessage?.message()?.let { logs.add(it) }
                                return true
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                val wrapped = """
                                    (function() {
                                        var __out = [];
                                        var __origLog = console.log;
                                        console.log = function() {
                                            var args = Array.prototype.slice.call(arguments).map(function(x) {
                                                return typeof x === 'object' ? JSON.stringify(x) : String(x);
                                            });
                                            __out.push(args.join(' '));
                                            __origLog.apply(console, arguments);
                                        };
                                        try {
                                            var __ret = (function() {
                                                $code
                                            })();
                                            return JSON.stringify({
                                                ok: true,
                                                logs: __out,
                                                result: __ret === undefined ? null : (typeof __ret === 'object' ? JSON.stringify(__ret) : String(__ret))
                                            });
                                        } catch (e) {
                                            return JSON.stringify({ ok: false, logs: __out, error: String(e) });
                                        }
                                    })();
                                """.trimIndent()

                                view?.evaluateJavascript(wrapped) { raw ->
                                    finish(Result.success(raw ?: "{}"))
                                }
                            }
                        }
                        loadDataWithBaseURL("https://localhost/", "<html><body></body></html>", "text/html", "utf-8", null)
                    }
                    cont.invokeOnCancellation {
                        try {
                            webView?.destroy()
                        } catch (_: Exception) {
                        }
                    }
                } catch (e: Exception) {
                    finish(Result.failure(e))
                }
            }
        }

        if (outcome == null) {
            return@withContext Result.failure(Exception("انتهت مهلة تنفيذ JavaScript (12 ثانية)"))
        }

        outcome.mapCatching { raw ->
            val unquoted = try {
                val el = json.parseToJsonElement(raw)
                if (el is kotlinx.serialization.json.JsonPrimitive && el.isString) {
                    json.parseToJsonElement(el.content).jsonObject
                } else {
                    el.jsonObject
                }
            } catch (_: Exception) {
                return@mapCatching raw
            }

            val ok = unquoted["ok"]?.jsonPrimitive?.content == "true"
            val outLogs = unquoted["logs"]?.jsonArray?.joinToString("\n") { it.jsonPrimitive.content }.orEmpty()
            val retVal = unquoted["result"]?.jsonPrimitive?.content
            val errVal = unquoted["error"]?.jsonPrimitive?.content

            buildString {
                if (!ok && !errVal.isNullOrBlank()) append("خطأ برمجي: $errVal\n")
                if (outLogs.isNotBlank()) append("المخرجات (Console):\n$outLogs\n")
                if (!retVal.isNullOrBlank() && retVal != "null") append("القيمة المُرجعة: $retVal")
                if (isEmpty()) append("تم التنفيذ بنجاح (لا توجد مخرجات مطبوعة).")
            }.trim()
        }
    }
}
