package com.yahea.bot.network

import android.annotation.SuppressLint
import android.content.Context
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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class GoogleWebEngine(
    private val context: Context,
    private val okHttp: OkHttpClient,
    private val json: Json
) {

    fun isGoogleAccountSignedIn(): Boolean {
        return try {
            val cookies = CookieManager.getInstance().getCookie("https://www.google.com").orEmpty()
            cookies.contains("SID=") || cookies.contains("SSID=") || cookies.contains("SAPISID=")
        } catch (_: Exception) {
            false
        }
    }

    /**
     * بحث حقيقي عبر محرك بحث جوجل العالمي باستخدام WebView Chrome الحقيقي وجلسة حسابك الشخصي في جوجل
     */
    suspend fun searchGoogleGlobal(query: String): Result<Pair<String, List<GroundingSource>>> {
        // 1) البحث عبر محرك جوجل الرسمي في WebView متكامل (يعمل بملفات تعريف حسابك المسجّل)
        val webViewResult = searchGoogleViaAuthenticatedWebView(query)
        if (webViewResult != null && webViewResult.second.isNotEmpty()) {
            return Result.success(webViewResult)
        }

        // 2) احتياط Google News RSS + Wikipedia للنتائج الفورية على الاتصالات البطيئة جداً
        val fallbackResult = searchRssAndWikiFallback(query)
        if (fallbackResult != null) {
            return Result.success(fallbackResult)
        }

        return Result.failure(Exception("تعذر الوصول لنتائج البحث بسبب ضعف الشبكة، حاول مجدداً."))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun searchGoogleViaAuthenticatedWebView(
        query: String
    ): Pair<String, List<GroundingSource>>? = withTimeoutOrNull(16_000L) {
        withContext(Dispatchers.Main) {
            var webView: WebView? = null
            try {
                val encoded = URLEncoder.encode(query, "UTF-8")
                val searchUrl = "https://www.google.com/search?q=$encoded&hl=ar&num=10"

                val rawJson = suspendCancellableCoroutine<String?> { cont ->
                    val finished = AtomicBoolean(false)
                    val wv = WebView(context.applicationContext).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.loadsImagesAutomatically = false
                        settings.blockNetworkImage = true
                        settings.userAgentString =
                            "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(this, true)

                        webChromeClient = WebChromeClient()
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (url != null && url.contains("google.com/search") && finished.compareAndSet(false, true)) {
                                    view?.postDelayed({
                                        val jsExtract = """
                                            (function() {
                                              var out = [];
                                              var seen = {};
                                              var anchors = document.querySelectorAll('a[href]');
                                              for (var i = 0; i < anchors.length; i++) {
                                                var a = anchors[i];
                                                var href = a.href || '';
                                                if (!href.startsWith('http')) continue;
                                                if (href.indexOf('google.com/') !== -1 || href.indexOf('gstatic.com') !== -1 || href.indexOf('accounts.google') !== -1) continue;
                                                if (seen[href]) continue;
                                                var h3 = a.querySelector('h3') || (a.parentElement ? a.parentElement.querySelector('h3') : null);
                                                var title = (h3 ? h3.innerText : (a.innerText || '')).replace(/\s+/g, ' ').trim();
                                                if (title.length < 4) continue;
                                                seen[href] = true;
                                                var box = a.closest('div[data-hveid], div.g, div.MjjYud, div.ezO2md') || a.parentElement;
                                                var snippet = box ? (box.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 340) : '';
                                                out.push({ title: title.slice(0, 140), url: href, snippet: snippet });
                                                if (out.length >= 9) break;
                                              }
                                              var topEl = document.querySelector('[data-attrid], .VwiC3b, .hgKElc, .LGOjhe, .wDYxhc');
                                              var topBox = topEl ? (topEl.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 600) : '';
                                              return JSON.stringify({ topBox: topBox, results: out });
                                            })();
                                        """.trimIndent()
                                        view.evaluateJavascript(jsExtract) { resultStr ->
                                            if (cont.isActive) cont.resume(resultStr)
                                        }
                                    }, 550L)
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                if (request?.isForMainFrame == true && finished.compareAndSet(false, true)) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        }
                    }
                    webView = wv
                    cont.invokeOnCancellation {
                        wv.stopLoading()
                        wv.destroy()
                    }
                    wv.loadUrl(searchUrl)
                }

                if (rawJson.isNullOrBlank() || rawJson == "null") return@withContext null
                val unwrapped = try {
                    json.parseToJsonElement(rawJson).jsonPrimitive.content
                } catch (_: Exception) {
                    rawJson
                }

                val obj = json.parseToJsonElement(unwrapped).jsonObject
                val topBox = obj["topBox"]?.jsonPrimitive?.content.orEmpty()
                val arr = obj["results"]?.jsonArray ?: return@withContext null

                val sources = mutableListOf<GroundingSource>()
                val sb = StringBuilder()
                if (topBox.isNotBlank()) {
                    sb.append("ملخص جوجل المباشر:\n").append(topBox).append("\n\n")
                }
                sb.append("نتائج بحث جوجل:\n")
                for (el in arr) {
                    val item = el.jsonObject
                    val title = item["title"]?.jsonPrimitive?.content.orEmpty()
                    val link = item["url"]?.jsonPrimitive?.content.orEmpty()
                    val snippet = item["snippet"]?.jsonPrimitive?.content.orEmpty()
                    if (title.isNotEmpty() && link.startsWith("http")) {
                        sources.add(GroundingSource(title = title, uri = link))
                        sb.append("• ").append(title).append("\n")
                        if (snippet.isNotBlank()) sb.append("  ").append(snippet).append("\n")
                        sb.append("  ").append(link).append("\n\n")
                    }
                }
                if (sources.isEmpty()) null else sb.toString().trim() to sources
            } catch (_: Exception) {
                null
            } finally {
                try {
                    webView?.stopLoading()
                    webView?.destroy()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun searchRssAndWikiFallback(query: String): Pair<String, List<GroundingSource>>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val sources = mutableListOf<GroundingSource>()
        val sb = StringBuilder()

        // 1) Wikipedia API (سريع جداً وخفيف على اتصال 3G)
        try {
            val wikiReq = Request.Builder()
                .url("https://ar.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&format=json&utf8=1&srlimit=4")
                .get()
                .addHeader("User-Agent", "MonolithBot/2.0")
                .build()
            val body = okHttp.newCall(wikiReq).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
            if (body.isNotBlank()) {
                val searchArr = json.parseToJsonElement(body).jsonObject["query"]?.jsonObject?.get("search")?.jsonArray
                searchArr?.forEach { el ->
                    val title = el.jsonObject["title"]?.jsonPrimitive?.content.orEmpty()
                    val snippet = el.jsonObject["snippet"]?.jsonPrimitive?.content.orEmpty()
                        .replace(Regex("<[^>]+>"), "")
                    if (title.isNotEmpty()) {
                        val url = "https://ar.wikipedia.org/wiki/${URLEncoder.encode(title.replace(' ', '_'), "UTF-8")}"
                        sources.add(GroundingSource(title, url))
                        sb.append("• $title (ويكيبيديا)\n  $snippet\n  $url\n\n")
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2) Google News RSS
        try {
            val rssReq = Request.Builder()
                .url("https://news.google.com/rss/search?q=$encoded&hl=ar&gl=EG&ceid=EG:ar")
                .get()
                .addHeader("User-Agent", "Mozilla/5.0")
                .build()
            val xml = okHttp.newCall(rssReq).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
            val itemRegex = Regex("<item>[\\s\\S]*?<title>([\\s\\S]*?)</title>[\\s\\S]*?<link>([\\s\\S]*?)</link>[\\s\\S]*?</item>")
            for (m in itemRegex.findAll(xml).take(6)) {
                val title = m.groupValues[1].replace("<![CDATA[", "").replace("]]>", "").trim()
                val link = m.groupValues[2].trim()
                if (title.isNotEmpty() && link.startsWith("http")) {
                    sources.add(GroundingSource(title, link))
                    sb.append("• $title\n  $link\n\n")
                }
            }
        } catch (_: Exception) {
        }

        return if (sources.isNotEmpty()) sb.toString().trim() to sources else null
    }

    /**
     * قراءة أي صفحة ويب: يحاول OkHttp أولاً للسرعة، وإذا كانت الصفحة تعتمد على JavaScript يقرؤها عبر WebView الحقيقي
     */
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun readWebpageSmart(url: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(url)
                .get()
                .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                .build()
            val (code, raw) = okHttp.newCall(req).execute().use { resp ->
                resp.code to (if (resp.isSuccessful) resp.body?.string().orEmpty() else "")
            }
            if (code in 200..299 && raw.isNotBlank()) {
                val stripped = raw
                    .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                    .replace(Regex("<[^>]+>"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (stripped.length > 260) {
                    return@withContext Result.success(stripped.take(22_000))
                }
            }
        } catch (_: Exception) {
        }

        // قراءة عبر WebView للصفحات الديناميكية أو المحمية
        val rendered = withTimeoutOrNull(14_000L) {
            withContext(Dispatchers.Main) {
                var wv: WebView? = null
                try {
                    suspendCancellableCoroutine<String?> { cont ->
                        val done = AtomicBoolean(false)
                        val webView = WebView(context.applicationContext).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadsImagesAutomatically = false
                            settings.userAgentString =
                                "Mozilla/5.0 (Linux; Android 13; RMX3363) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webViewClient = object : WebViewClient() {
                                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                                    if (done.compareAndSet(false, true)) {
                                        view?.postDelayed({
                                            view.evaluateJavascript("(function(){ return document.body ? document.body.innerText : ''; })();") { txt ->
                                                if (cont.isActive) cont.resume(txt)
                                            }
                                        }, 500L)
                                    }
                                }
                            }
                        }
                        wv = webView
                        cont.invokeOnCancellation {
                            webView.stopLoading()
                            webView.destroy()
                        }
                        webView.loadUrl(url)
                    }
                } finally {
                    try {
                        wv?.stopLoading()
                        wv?.destroy()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        if (!rendered.isNullOrBlank() && rendered != "null") {
            val cleaned = try {
                json.parseToJsonElement(rendered).jsonPrimitive.content
            } catch (_: Exception) {
                rendered
            }
            if (cleaned.isNotBlank()) {
                return@withContext Result.success(cleaned.take(22_000))
            }
        }

        Result.failure(Exception("تعذر فتح أو قراءة محتوى الرابط: $url"))
    }
}
