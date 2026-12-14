package com.yahea.bot.network

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yahea.bot.data.GroundingSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLEncoder
import kotlin.coroutines.resume

class GoogleWebSearchEngine(
    private val context: Context,
    private val okHttp: OkHttpClient
) {
    private val webViewMutex = Mutex()

    /**
     * بحث حقيقي عبر محرك Google العالمي باستخدام WebView يحمل جلسة حساب المستخدم الشخصي (إن سجل دخوله)
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun searchGoogleViaWebView(query: String): Result<Pair<String, List<GroundingSource>>> =
        webViewMutex.withLock {
            withContext(Dispatchers.Main) {
                val encoded = URLEncoder.encode(query, "UTF-8")
                val searchUrl = "https://www.google.com/search?q=$encoded&hl=ar&num=10"
                var webView: WebView? = null
                try {
                    val rawJson = withTimeoutOrNull(22_000L) {
                        suspendCancellableCoroutine<String?> { cont ->
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)

                            val wv = WebView(context.applicationContext).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.loadsImagesAutomatically = false
                                settings.blockNetworkImage = true
                                settings.userAgentString =
                                    "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                                cm.setAcceptThirdPartyCookies(this, true)
                                webChromeClient = WebChromeClient()
                                webViewClient = object : WebViewClient() {
                                    private var extracted = false

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (extracted || view == null) return
                                        if (url != null && url.contains("/sorry/")) {
                                            extracted = true
                                            if (cont.isActive) cont.resume("{\"captcha\":true}")
                                            return
                                        }
                                        extracted = true
                                        view.postDelayed({
                                            val js = """
                                                (function() {
                                                    try {
                                                        var items = [];
                                                        var seen = {};
                                                        var featured = '';
                                                        var featEl = document.querySelector('[data-attrid="wa:/description"], .hgKElc, .IZ6rdc, .Z0LcW, .kp-wholepage');
                                                        if (featEl) featured = (featEl.innerText || '').trim().slice(0, 1200);
                                                        var links = document.querySelectorAll('a[href]');
                                                        for (var i = 0; i < links.length; i++) {
                                                            var a = links[i];
                                                            var href = a.href || '';
                                                            if (!href.startsWith('http') || href.includes('google.com/search') || href.includes('accounts.google.com') || href.includes('support.google.com')) continue;
                                                            var h3 = a.querySelector('h3, [role="heading"]');
                                                            var title = h3 ? (h3.innerText || '').trim() : (a.innerText || '').trim();
                                                            if (title.length < 4 || seen[href]) continue;
                                                            seen[href] = true;
                                                            var card = a.closest('[data-sokoban-container], .MjjYud, .g, .xpd') || a.parentElement;
                                                            var snippet = card ? (card.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 340) : '';
                                                            items.push({title: title.slice(0, 160), url: href, snippet: snippet});
                                                            if (items.length >= 10) break;
                                                        }
                                                        return JSON.stringify({captcha:false, featured:featured, items:items});
                                                    } catch (e) {
                                                        return JSON.stringify({error: e.toString()});
                                                    }
                                                })();
                                            """.trimIndent()
                                            view.evaluateJavascript(js) { value ->
                                                if (cont.isActive) cont.resume(value)
                                            }
                                        }, 700L)
                                    }
                                }
                            }
                            webView = wv
                            wv.loadUrl(searchUrl)
                        }
                    }

                    if (rawJson.isNullOrBlank()) {
                        return@withContext Result.failure(Exception("انتهت مهلة تحميل نتائج Google"))
                    }

                    val unwrapped = unwrapEvaluateJsString(rawJson)
                    val obj = JSONObject(unwrapped)
                    if (obj.optBoolean("captcha", false)) {
                        return@withContext Result.failure(Exception("طلب Google تحقق CAPTCHA؛ يرجى تسجيل الدخول بحسابك أو استخدام الطبقة البديلة"))
                    }

                    val featured = obj.optString("featured", "").trim()
                    val arr = obj.optJSONArray("items")
                    val sources = mutableListOf<GroundingSource>()
                    val sb = StringBuilder()

                    if (featured.isNotEmpty()) {
                        sb.append("ملخص جوجل المباشر:\n").append(featured).append("\n\n")
                    }
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.getJSONObject(i)
                            val title = item.optString("title").trim()
                            val url = item.optString("url").trim()
                            val snippet = item.optString("snippet").trim()
                            if (title.isNotEmpty() && url.startsWith("http")) {
                                sources.add(GroundingSource(title = title, uri = url))
                                sb.append("${i + 1}. $title\n")
                                if (snippet.isNotEmpty()) sb.append("   $snippet\n")
                                sb.append("   $url\n\n")
                            }
                        }
                    }

                    if (sb.isBlank()) {
                        Result.failure(Exception("لم يعثر بحث Google على نتائج مطابقة"))
                    } else {
                        Result.success(sb.toString().trim() to sources)
                    }
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    try {
                        webView?.stopLoading()
                        webView?.destroy()
                    } catch (_: Exception) {
                    }
                }
            }
        }

    /**
     * بحث احتياطي سريع عبر Bing HTML عند الحاجة
     */
    suspend fun searchBingHttp(query: String): Result<Pair<String, List<GroundingSource>>> =
        withContext(Dispatchers.IO) {
            try {
                val encoded = URLEncoder.encode(query, "UTF-8")
                val req = Request.Builder()
                    .url("https://www.bing.com/search?q=$encoded&setlang=ar")
                    .get()
                    .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                    .addHeader("Accept-Language", "ar,en;q=0.9")
                    .build()
                val html = okHttp.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                }
                if (html.isBlank()) {
                    return@withContext Result.failure(Exception("استجابة فارغة من Bing"))
                }

                val itemRegex = Regex("<li[^>]*class=\"[^\"]*b_algo[^\"]*\"[^>]*>([\\s\\S]*?)</li>")
                val linkRegex = Regex("<h2[^>]*>[\\s\\S]*?<a[^>]*href=\"(https?://[^\"]+)\"[^>]*>([\\s\\S]*?)</a>")
                val pRegex = Regex("<p[^>]*>([\\s\\S]*?)</p>")

                val sources = mutableListOf<GroundingSource>()
                val sb = StringBuilder()

                for (match in itemRegex.findAll(html).take(8)) {
                    val block = match.groupValues[1]
                    val lm = linkRegex.find(block) ?: continue
                    val url = lm.groupValues[1].replace("&amp;", "&")
                    val title = lm.groupValues[2].replace(Regex("<[^>]+>"), "").trim()
                    val snippet = pRegex.find(block)?.groupValues?.get(1)
                        ?.replace(Regex("<[^>]+>"), "")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                    if (title.isNotEmpty()) {
                        sources.add(GroundingSource(title = title, uri = url))
                        sb.append("• $title\n")
                        if (snippet.isNotEmpty()) sb.append("  $snippet\n")
                        sb.append("  $url\n\n")
                    }
                }

                if (sb.isBlank()) {
                    Result.failure(Exception("لا توجد نتائج من Bing"))
                } else {
                    Result.success(sb.toString().trim() to sources)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /**
     * قراءة محتوى أي موقع عبر WebView حقيقي لتخطي المواقع التي تتطلب JavaScript
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun fetchRenderedPageText(url: String): Result<String> =
        webViewMutex.withLock {
            withContext(Dispatchers.Main) {
                var webView: WebView? = null
                try {
                    val raw = withTimeoutOrNull(20_000L) {
                        suspendCancellableCoroutine<String?> { cont ->
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)
                            val wv = WebView(context.applicationContext).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.loadsImagesAutomatically = false
                                settings.blockNetworkImage = true
                                settings.userAgentString =
                                    "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
                                cm.setAcceptThirdPartyCookies(this, true)
                                webViewClient = object : WebViewClient() {
                                    private var done = false
                                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                                        if (done || view == null) return
                                        done = true
                                        view.postDelayed({
                                            view.evaluateJavascript(
                                                "(document.body ? document.body.innerText : '').slice(0, 22000);"
                                            ) { valStr ->
                                                if (cont.isActive) cont.resume(valStr)
                                            }
                                        }, 800L)
                                    }
                                }
                            }
                            webView = wv
                            wv.loadUrl(url)
                        }
                    }
                    val text = raw?.let { unwrapEvaluateJsString(it).trim() }.orEmpty()
                    if (text.isBlank()) {
                        Result.failure(Exception("تعذر استخراج النص من الصفحة"))
                    } else {
                        Result.success(text)
                    }
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    try {
                        webView?.stopLoading()
                        webView?.destroy()
                    } catch (_: Exception) {
                    }
                }
            }
        }

    /**
     * تنفيذ كود JavaScript حقيقي محلياً على محرك V8 داخل الهاتف والتقاط المخرجات والأخطاء
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun executeJavaScriptLocal(code: String): Result<String> =
        webViewMutex.withLock {
            withContext(Dispatchers.Main) {
                var webView: WebView? = null
                try {
                    val escapedCode = JSONObject.quote(code)
                    val runnerHtml = """
                        <!DOCTYPE html><html><body><script>
                        window.__runUserCode = function() {
                            var logs = [];
                            var origLog = console.log;
                            var origErr = console.error;
                            console.log = function() {
                                logs.push(Array.from(arguments).map(function(a){
                                    return typeof a === 'object' ? JSON.stringify(a) : String(a);
                                }).join(' '));
                            };
                            console.error = console.log;
                            try {
                                var fn = new Function($escapedCode);
                                var ret = fn();
                                return JSON.stringify({
                                    ok: true,
                                    logs: logs.join('\n'),
                                    result: ret === undefined ? '' : (typeof ret === 'object' ? JSON.stringify(ret, null, 2) : String(ret))
                                });
                            } catch (e) {
                                return JSON.stringify({ ok: false, logs: logs.join('\n'), error: e.toString() });
                            } finally {
                                console.log = origLog;
                                console.error = origErr;
                            }
                        };
                        </script></body></html>
                    """.trimIndent()

                    val raw = withTimeoutOrNull(12_000L) {
                        suspendCancellableCoroutine<String?> { cont ->
                            val wv = WebView(context.applicationContext).apply {
                                settings.javaScriptEnabled = true
                                webViewClient = object : WebViewClient() {
                                    private var ran = false
                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (ran || view == null) return
                                        ran = true
                                        view.evaluateJavascript("window.__runUserCode();") { res ->
                                            if (cont.isActive) cont.resume(res)
                                        }
                                    }
                                }
                            }
                            webView = wv
                            wv.loadDataWithBaseURL("https://sandbox.local/", runnerHtml, "text/html", "UTF-8", null)
                        }
                    } ?: return@withContext Result.failure(Exception("انتهت مهلة تنفيذ كود JavaScript"))

                    val obj = JSONObject(unwrapEvaluateJsString(raw))
                    val logs = obj.optString("logs")
                    if (obj.optBoolean("ok", false)) {
                        val res = obj.optString("result")
                        val out = buildString {
                            if (logs.isNotBlank()) append("المخرجات (console.log):\n$logs\n")
                            if (res.isNotBlank()) append("القيمة المرجعة:\n$res")
                        }.trim().ifEmpty { "تم التنفيذ بنجاح (بدون مخرجات نصية)." }
                        Result.success(out)
                    } else {
                        val err = obj.optString("error")
                        Result.failure(Exception("خطأ برمجي: $err${if (logs.isNotBlank()) "\n$logs" else ""}"))
                    }
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    try {
                        webView?.stopLoading()
                        webView?.destroy()
                    } catch (_: Exception) {
                    }
                }
            }
        }

    private fun unwrapEvaluateJsString(raw: String): String {
        val trimmed = raw.trim()
        return try {
            val tok = JSONTokener(trimmed).nextValue()
            if (tok is String) tok else trimmed
        } catch (_: Exception) {
            trimmed
        }
    }
}
