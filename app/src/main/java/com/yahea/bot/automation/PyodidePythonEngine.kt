package com.yahea.bot.automation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class PythonExecutionResult(
    val success: Boolean,
    val output: String,
    val generatedImages: List<Pair<String, String>> = emptyList(),
    val savedFiles: List<String> = emptyList()
)

class PyodidePythonEngine(
    private val context: Context,
    private val json: Json
) {
    private val execMutex = Mutex()
    private var warmWebView: WebView? = null

    @Volatile
    private var isPyodideReady = false

    @Volatile
    private var lastBootError: String = ""

    private val bootDiagnostics = StringBuilder()

    @Volatile
    private var pendingCallback: ((String) -> Unit)? = null

    private fun localPyodideDir(): File = File(context.filesDir, "tools/runtime/pyodide")

    private fun hasValidWasmMagic(file: File): Boolean {
        if (!file.isFile || file.length() < 1024L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val h = ByteArray(4)
                fis.read(h) == 4 &&
                    h[0] == 0x00.toByte() &&
                    h[1] == 0x61.toByte() &&
                    h[2] == 0x73.toByte() &&
                    h[3] == 0x6d.toByte()
            }
        }.getOrDefault(false)
    }

    fun isOfflineRuntimeInstalled(): Boolean {
        val d = localPyodideDir()
        return File(d, "pyodide.js").let { it.isFile && it.length() > 1000L } &&
            File(d, "pyodide.asm.js").let { it.isFile && it.length() > 1000L } &&
            hasValidWasmMagic(File(d, "pyodide.asm.wasm")) &&
            File(d, "python_stdlib.zip").let { it.isFile && it.length() > 10_000L } &&
            File(d, "pyodide-lock.json").let { it.isFile && it.length() > 500L }
    }

    private fun appendDiag(msg: String) {
        synchronized(bootDiagnostics) {
            if (bootDiagnostics.length < 3000) {
                bootDiagnostics.append(msg).append('\n')
            }
        }
    }

    suspend fun executePython(
        code: String,
        packages: List<String> = emptyList(),
        workspaceRoot: File,
        resetSession: Boolean = false,
        timeoutSeconds: Int = 60
    ): PythonExecutionResult = execMutex.withLock {
        if (resetSession) {
            destroySession()
        }

        val wasAlreadyReady = isPyodideReady
        val totalTimeoutMs = if (wasAlreadyReady) {
            timeoutSeconds.coerceIn(10, 120) * 1000L
        } else {
            95_000L
        }

        val booted = withTimeoutOrNull(totalTimeoutMs) {
            withContext(Dispatchers.Main) {
                // المحاولة الأولى بالوضع المحلي إن كان سليماً، وإلا fallback تلقائي للـ CDN
                val tryLocalFirst = isOfflineRuntimeInstalled()
                var wv = ensureBootedWebView(useLocal = tryLocalFirst)
                if (!isPyodideReady && tryLocalFirst) {
                    appendDiag("Local boot failed -> retrying via CDN...")
                    destroySession()
                    wv = ensureBootedWebView(useLocal = false)
                }
                wv
            }
        }

        if (booted == null || !isPyodideReady) {
            val diagText = synchronized(bootDiagnostics) { bootDiagnostics.toString().trim() }
            val errDetail = buildString {
                append("Pyodide غير جاهز:\n")
                if (lastBootError.isNotBlank()) append("الخطأ: $lastBootError\n")
                if (diagText.isNotBlank()) append("تشخيص التحميل:\n$diagText")
                if (isEmpty()) append("انتهت مهلة التمهيد.")
            }.trim()
            destroySession()
            return PythonExecutionResult(success = false, output = errDetail)
        }

        val rawJson = withTimeoutOrNull(timeoutSeconds.coerceIn(10, 120) * 1000L) {
            withContext(Dispatchers.Main) {
                val syncedInputFiles = collectWorkspaceFilesForSync(workspaceRoot)
                val requestPayload = buildJsonObject {
                    put("code", code)
                    put("packages", buildJsonArray { packages.forEach { add(JsonPrimitive(it)) } })
                    put("workspaceFiles", syncedInputFiles)
                }.toString()

                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    pendingCallback = { res ->
                        if (resumed.compareAndSet(false, true)) {
                            pendingCallback = null
                            if (cont.isActive) cont.resume(res)
                        }
                    }
                    cont.invokeOnCancellation {
                        pendingCallback = null
                    }
                    val quotedPayload = JSONObject.quote(requestPayload)
                    booted.evaluateJavascript("window.__monolithRunPython($quotedPayload);", null)
                }
            }
        }

        if (rawJson.isNullOrBlank()) {
            destroySession()
            return PythonExecutionResult(
                success = false,
                output = "انتهت مهلة تنفيذ Python (${timeoutSeconds} ثانية). تمت إعادة ضبط الجلسة بأمان."
            )
        }

        return parseAndSyncOutput(rawJson, workspaceRoot)
    }

    private fun collectWorkspaceFilesForSync(workspaceRoot: File): JsonArray {
        val list = mutableListOf<JsonObject>()
        val base = workspaceRoot.canonicalFile
        var totalBytes = 0L
        base.walkTopDown().onEnter { dir ->
            val n = dir.name
            n != ".monolith_vcs" && n != ".monolith_logs" && n != ".git"
        }.forEach { file ->
            if (list.size >= 80) return@forEach
            if (!file.isFile || file.length() > 1_500_000L) return@forEach
            if (totalBytes + file.length() > 6_000_000L) return@forEach
            val rel = file.relativeTo(base).path
            val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
            totalBytes += file.length()
            list.add(buildJsonObject {
                put("path", rel)
                put("b64", b64)
            })
        }
        return JsonArray(list)
    }

    private fun parseAndSyncOutput(rawJson: String, workspaceRoot: File): PythonExecutionResult {
        return try {
            val obj = json.parseToJsonElement(rawJson).jsonObject
            val ok = obj["ok"]?.jsonPrimitive?.content == "true"
            val stdout = obj["stdout"]?.jsonPrimitive?.content.orEmpty()
            val stderr = obj["stderr"]?.jsonPrimitive?.content.orEmpty()
            val resultVal = obj["result"]?.jsonPrimitive?.content.orEmpty()
            val errorMsg = obj["error"]?.jsonPrimitive?.content.orEmpty()

            val savedFiles = mutableListOf<String>()
            val generatedImages = mutableListOf<Pair<String, String>>()

            val outFiles = obj["outputFiles"]?.jsonArray
            val baseCanonical = workspaceRoot.canonicalFile
            outFiles?.forEach { el ->
                val fObj = el.jsonObject
                val rel = fObj["path"]?.jsonPrimitive?.content?.trimStart('/') ?: return@forEach
                val b64 = fObj["b64"]?.jsonPrimitive?.content ?: return@forEach
                val dest = File(workspaceRoot, rel).canonicalFile
                if (!dest.path.startsWith(baseCanonical.path)) return@forEach
                dest.parentFile?.mkdirs()
                val rawBytes = Base64.decode(b64, Base64.DEFAULT)
                dest.writeBytes(rawBytes)
                savedFiles.add(rel)

                val ext = dest.extension.lowercase()
                if (ext in setOf("png", "jpg", "jpeg", "webp") && generatedImages.size < 3) {
                    toCompactWebPBase64(rawBytes)?.let { webpB64 ->
                        generatedImages.add("image/webp" to webpB64)
                    }
                }
            }

            val formatted = buildString {
                if (stdout.isNotBlank()) append("STDOUT:\n${stdout.trimEnd()}\n\n")
                if (stderr.isNotBlank()) append("STDERR:\n${stderr.trimEnd()}\n\n")
                if (resultVal.isNotBlank() && resultVal != "None") append("Result: $resultVal\n\n")
                if (!ok && errorMsg.isNotBlank()) append("Python Error:\n$errorMsg\n\n")
                if (savedFiles.isNotEmpty()) {
                    append("الملفات المُنشأة/المحدّثة في workspace:\n")
                    savedFiles.forEach { append("• $it\n") }
                }
            }.trim().ifEmpty { if (ok) "تم تنفيذ Python بنجاح (دون مخرجات مطبوعة)." else "فشل التنفيذ." }

            PythonExecutionResult(
                success = ok,
                output = formatted.take(28_000),
                generatedImages = generatedImages,
                savedFiles = savedFiles
            )
        } catch (e: Exception) {
            PythonExecutionResult(false, "تعذر قراءة مخرجات Python: ${e.message}\n$rawJson")
        }
    }

    private fun toCompactWebPBase64(rawBytes: ByteArray): String? {
        return runCatching {
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null
            val maxDim = 960
            val scaled = if (bmp.width > maxDim || bmp.height > maxDim) {
                val ratio = maxDim.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
            } else bmp
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 75, out)
            if (scaled !== bmp) bmp.recycle()
            scaled.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrNull()
    }

    private fun corsHeaders(contentType: String, contentLength: Long? = null): Map<String, String> {
        return buildMap {
            put("Content-Type", contentType)
            put("Access-Control-Allow-Origin", "*")
            put("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            put("Access-Control-Allow-Headers", "*")
            put("Cross-Origin-Resource-Policy", "cross-origin")
            put("Cache-Control", "public, max-age=31536000")
            if (contentLength != null) put("Content-Length", contentLength.toString())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureBootedWebView(useLocal: Boolean): WebView {
        warmWebView?.let { if (isPyodideReady) return it }

        destroySession()
        synchronized(bootDiagnostics) { bootDiagnostics.clear() }
        lastBootError = ""

        return suspendCancellableCoroutine { cont ->
            val resumed = AtomicBoolean(false)
            val pyodideBaseUrl = if (useLocal) {
                "https://pyodide.monolith.local/assets/"
            } else {
                "https://cdn.jsdelivr.net/pyodide/v0.27.5/full/"
            }
            appendDiag("Booting Pyodide mode=${if (useLocal) "LOCAL" else "CDN"} ($pyodideBaseUrl)")

            val hostHtml = buildPyodideHostHtml(pyodideBaseUrl)

            val wv = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.allowFileAccess = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onBootStatus(status: String) {
                        if (status == "READY") {
                            isPyodideReady = true
                            lastBootError = ""
                            if (resumed.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(this@apply)
                            }
                        } else if (status.startsWith("BOOT_ERR:")) {
                            isPyodideReady = false
                            lastBootError = status.removePrefix("BOOT_ERR:").trim()
                            appendDiag("BOOT_ERR: $lastBootError")
                            if (resumed.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(this@apply)
                            }
                        }
                    }

                    @JavascriptInterface
                    fun onPythonDone(resultJson: String) {
                        pendingCallback?.invoke(resultJson)
                    }
                }, "MonolithPyBridge")

                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        if (consoleMessage != null && consoleMessage.messageLevel() != ConsoleMessage.MessageLevel.DEBUG) {
                            appendDiag("[JS ${consoleMessage.messageLevel().name}] ${consoleMessage.message()}")
                        }
                        return true
                    }
                }

                webViewClient = object : WebViewClient() {
                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        appendDiag("[NET_ERR] ${request?.url} -> ${error?.errorCode}: ${error?.description}")
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        appendDiag("[HTTP_${errorResponse?.statusCode}] ${request?.url}")
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val uri = request?.url ?: return null
                        if (uri.host != "pyodide.monolith.local") return null

                        if (request.method.equals("OPTIONS", ignoreCase = true)) {
                            return WebResourceResponse(
                                "text/plain",
                                "UTF-8",
                                204,
                                "No Content",
                                corsHeaders("text/plain", 0L),
                                ByteArrayInputStream(ByteArray(0))
                            )
                        }

                        val path = uri.path.orEmpty()
                        if (path == "/index.html" || path == "/") {
                            val bytes = hostHtml.toByteArray(Charsets.UTF_8)
                            return WebResourceResponse(
                                "text/html",
                                "UTF-8",
                                200,
                                "OK",
                                corsHeaders("text/html; charset=utf-8", bytes.size.toLong()),
                                ByteArrayInputStream(bytes)
                            )
                        }

                        if (path.startsWith("/assets/")) {
                            val assetRel = path.removePrefix("/assets/").trimStart('/')
                            val rootCanonical = localPyodideDir().canonicalFile
                            val file = File(rootCanonical, assetRel).canonicalFile
                            if (!file.path.startsWith(rootCanonical.path)) {
                                return WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", corsHeaders("text/plain"), ByteArrayInputStream(ByteArray(0)))
                            }
                            if (!file.isFile || file.length() < 32L) {
                                fetchAndCachePyodideAsset(assetRel, file)
                            }
                            if (file.isFile && file.length() >= 32L) {
                                val (mime, encoding) = when (file.extension.lowercase()) {
                                    "wasm" -> "application/wasm" to null
                                    "js", "mjs" -> "text/javascript" to "UTF-8"
                                    "json" -> "application/json" to "UTF-8"
                                    "zip", "whl" -> "application/zip" to null
                                    else -> "application/octet-stream" to null
                                }
                                val ct = if (encoding != null) "$mime; charset=$encoding" else mime
                                return WebResourceResponse(
                                    mime,
                                    encoding,
                                    200,
                                    "OK",
                                    corsHeaders(ct, file.length()),
                                    FileInputStream(file)
                                )
                            } else {
                                appendDiag("[ASSET_404] $assetRel")
                                return WebResourceResponse(
                                    "text/plain",
                                    "UTF-8",
                                    404,
                                    "Not Found",
                                    corsHeaders("text/plain", 0L),
                                    ByteArrayInputStream(ByteArray(0))
                                )
                            }
                        }
                        return null
                    }
                }
            }
            warmWebView = wv
            wv.loadUrl("https://pyodide.monolith.local/index.html")
        }
    }

    private fun fetchAndCachePyodideAsset(assetRel: String, dest: File): Boolean {
        val cdnUrl = "https://cdn.jsdelivr.net/pyodide/v0.27.5/full/$assetRel"
        return try {
            val conn = (URL(cdnUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 45_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MonolithBot/2.0")
            }
            conn.connect()
            if (conn.responseCode !in 200..299) {
                conn.disconnect()
                return false
            }
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            conn.disconnect()
            if (tmp.length() >= 32L) {
                if (dest.exists()) dest.delete()
                tmp.renameTo(dest)
                true
            } else {
                tmp.delete()
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun buildPyodideHostHtml(pyodideBaseUrl: String): String {
        val jsSrc = "${pyodideBaseUrl}pyodide.js"
        return """
            <!DOCTYPE html>
            <html>
            <head><meta charset="utf-8"></head>
            <body>
            <script>
              let pyodideInstance = null;
              let bootError = null;
              let bootReported = false;

              function serializeErr(e) {
                if (e === null || e === undefined) return "Unknown error (null/undefined)";
                if (typeof e === "string") return e;
                if (e.stack) return String(e.stack);
                if (e.message) return (e.name ? e.name + ": " : "") + String(e.message);
                if (e.type) {
                  const targetSrc = e.target && (e.target.src || e.target.href) ? (" -> " + (e.target.src || e.target.href)) : "";
                  return "DOM Event Error: " + e.type + targetSrc;
                }
                try {
                  const names = Object.getOwnPropertyNames(e);
                  if (names.length > 0) return JSON.stringify(e, names);
                } catch (_ig) {}
                return Object.prototype.toString.call(e) + " " + String(e);
              }

              // Fallback آمن إذا فشل WebAssembly.instantiateStreaming داخل Android WebView
              if (typeof WebAssembly !== "undefined" && WebAssembly.instantiateStreaming) {
                const _origInstStreaming = WebAssembly.instantiateStreaming.bind(WebAssembly);
                WebAssembly.instantiateStreaming = async function(source, importObject) {
                  try {
                    const resp = await source;
                    const cloned = resp.clone();
                    try {
                      return await _origInstStreaming(Promise.resolve(resp), importObject);
                    } catch (streamErr) {
                      const buf = await cloned.arrayBuffer();
                      return await WebAssembly.instantiate(buf, importObject);
                    }
                  } catch (e) {
                    throw e;
                  }
                };
              }

              function reportBoot(status) {
                if (bootReported) return;
                bootReported = true;
                try { MonolithPyBridge.onBootStatus(status); } catch (_e) {}
              }

              window.onerror = function(msg, src, line, col, err) {
                const detail = err ? serializeErr(err) : (String(msg) + " @ " + String(src) + ":" + line + ":" + col);
                bootError = detail;
                if (!pyodideInstance) reportBoot("BOOT_ERR:" + detail);
              };
              window.addEventListener("unhandledrejection", function(ev) {
                const detail = serializeErr(ev && ev.reason !== undefined ? ev.reason : ev);
                bootError = detail;
                if (!pyodideInstance) reportBoot("BOOT_ERR:" + detail);
              });

              function u8ToB64(u8) {
                let bin = "";
                const chunk = 8192;
                for (let i = 0; i < u8.length; i += chunk) {
                  bin += String.fromCharCode.apply(null, u8.subarray(i, i + chunk));
                }
                return btoa(bin);
              }

              function b64ToU8(b64) {
                const bin = atob(b64);
                const u8 = new Uint8Array(bin.length);
                for (let i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
                return u8;
              }

              function loadScriptAsync(src) {
                return new Promise((resolve, reject) => {
                  const s = document.createElement("script");
                  s.src = src;
                  s.async = true;
                  s.crossOrigin = "anonymous";
                  s.onload = () => resolve();
                  s.onerror = (ev) => reject(new Error("Failed to load script: " + src + " (" + serializeErr(ev) + ")"));
                  document.head.appendChild(s);
                });
              }

              (async function init() {
                try {
                  await loadScriptAsync("$jsSrc");
                  if (typeof loadPyodide !== "function") {
                    throw new Error("loadPyodide is not defined after loading $jsSrc");
                  }
                  pyodideInstance = await loadPyodide({ indexURL: "$pyodideBaseUrl" });
                  pyodideInstance.FS.mkdirTree("/workspace");
                  pyodideInstance.FS.chdir("/workspace");
                  reportBoot("READY");
                } catch (e) {
                  bootError = serializeErr(e);
                  reportBoot("BOOT_ERR:" + bootError);
                }
              })();

              function listAllFilesRec(fs, dir, baseDir, outMap) {
                const items = fs.readdir(dir);
                for (const name of items) {
                  if (name === "." || name === "..") continue;
                  const full = dir + "/" + name;
                  const st = fs.stat(full);
                  if (fs.isDir(st.mode)) {
                    listAllFilesRec(fs, full, baseDir, outMap);
                  } else {
                    const rel = full.substring(baseDir.length + 1);
                    outMap[rel] = { mtime: st.mtime ? st.mtime.getTime() : 0, size: st.size };
                  }
                }
              }

              window.__monolithRunPython = async function(payloadJson) {
                if (!pyodideInstance) {
                  MonolithPyBridge.onPythonDone(JSON.stringify({
                    ok: false,
                    error: "Pyodide غير جاهز: " + (bootError || "Unknown boot state")
                  }));
                  return;
                }
                try {
                  const req = JSON.parse(payloadJson);
                  const fs = pyodideInstance.FS;
                  fs.mkdirTree("/workspace");
                  fs.chdir("/workspace");

                  const preMeta = {};
                  for (const wf of (req.workspaceFiles || [])) {
                    const fullPath = "/workspace/" + wf.path;
                    const dirPart = fullPath.substring(0, fullPath.lastIndexOf("/"));
                    if (dirPart) fs.mkdirTree(dirPart);
                    const bytes = b64ToU8(wf.b64);
                    fs.writeFile(fullPath, bytes);
                    const st = fs.stat(fullPath);
                    preMeta[wf.path] = { size: bytes.length, mtime: st.mtime ? st.mtime.getTime() : 0 };
                  }

                  try {
                    await pyodideInstance.loadPackagesFromImports(req.code);
                  } catch (_impErr) {}

                  const extraPkgs = req.packages || [];
                  if (extraPkgs.length > 0) {
                    try {
                      await pyodideInstance.loadPackage(extraPkgs);
                    } catch (_e) {
                      try {
                        await pyodideInstance.loadPackage("micropip");
                        const micropip = pyodideInstance.pyimport("micropip");
                        for (const p of extraPkgs) {
                          try { await micropip.install(p); } catch (_ig) {}
                        }
                      } catch (_mpErr) {}
                    }
                  }

                  pyodideInstance.globals.set("__USER_CODE__", req.code);
                  const runnerPy = `
import sys, io, os, time, traceback
os.chdir('/workspace')
__buf_out = io.StringIO()
__buf_err = io.StringIO()
__orig_out, __orig_err = sys.stdout, sys.stderr
sys.stdout, sys.stderr = __buf_out, __buf_err
__ok = True
__err_txt = ""
try:
    if 'matplotlib' in sys.modules:
        import matplotlib
        matplotlib.use('AGG')
    __compiled = compile(__USER_CODE__, '<monolith_python>', 'exec')
    __ns = globals()
    exec(__compiled, __ns)
    if 'matplotlib.pyplot' in sys.modules:
        import matplotlib.pyplot as __plt
        __figs = __plt.get_fignums()
        if __figs:
            os.makedirs('/workspace/_plots', exist_ok=True)
            for __idx, __fnum in enumerate(__figs):
                __fig = __plt.figure(__fnum)
                __fig.savefig(f'/workspace/_plots/plot_{int(time.time()*1000)}_{__idx+1}.png', dpi=140, bbox_inches='tight')
            __plt.close('all')
except Exception:
    __ok = False
    __err_txt = traceback.format_exc()
finally:
    sys.stdout, sys.stderr = __orig_out, __orig_err
(__ok, __buf_out.getvalue(), __buf_err.getvalue(), __err_txt)
`;
                  const pyRes = await pyodideInstance.runPythonAsync(runnerPy);
                  const tuple = pyRes.toJs();
                  pyRes.destroy();

                  const postFiles = {};
                  listAllFilesRec(fs, "/workspace", "/workspace", postFiles);
                  const outputFiles = [];
                  for (const rel of Object.keys(postFiles)) {
                    const prev = preMeta[rel];
                    const cur = postFiles[rel];
                    if (!prev || prev.size !== cur.size || prev.mtime !== cur.mtime || rel.startsWith("_plots/")) {
                      if (cur.size <= 3500000) {
                        const data = fs.readFile("/workspace/" + rel);
                        outputFiles.push({ path: rel, b64: u8ToB64(data) });
                      }
                    }
                  }

                  MonolithPyBridge.onPythonDone(JSON.stringify({
                    ok: Boolean(tuple[0]),
                    stdout: String(tuple[1] || ""),
                    stderr: String(tuple[2] || ""),
                    error: String(tuple[3] || ""),
                    outputFiles: outputFiles
                  }));
                } catch (e) {
                  MonolithPyBridge.onPythonDone(JSON.stringify({
                    ok: false,
                    error: serializeErr(e)
                  }));
                }
              };
            </script>
            </body>
            </html>
        """.trimIndent()
    }

    fun destroySession() {
        isPyodideReady = false
        pendingCallback = null
        val wv = warmWebView
        warmWebView = null
        if (wv != null) {
            try {
                wv.post { runCatching { wv.destroy() } }
            } catch (_: Exception) {
            }
        }
    }
}
