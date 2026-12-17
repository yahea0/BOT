package com.yahea.bot.automation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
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
import kotlinx.serialization.json.buildJsonArray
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
    private var isPyodideReady = false

    @Volatile
    private var pendingCallback: ((String) -> Unit)? = null

    private fun localPyodideDir(): File = File(context.filesDir, "tools/runtime/pyodide")

    fun isOfflineRuntimeInstalled(): Boolean {
        val d = localPyodideDir()
        return File(d, "pyodide.js").exists() && File(d, "pyodide.asm.wasm").exists()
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

        val rawJson = withTimeoutOrNull(totalTimeoutMs) {
            withContext(Dispatchers.Main) {
                val wv = ensureBootedWebView()
                if (!isPyodideReady) {
                    // ننتظر تنفيذ الدالة لإرجاع سبب فشل التمهيد الفعلي مباشرة
                }
                val syncedInputFiles = collectWorkspaceFilesForSync(workspaceRoot)

                val requestPayload = buildJsonObject {
                    put("code", code)
                    put("packages", buildJsonArray { packages.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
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
                    wv.evaluateJavascript("window.__monolithRunPython($quotedPayload);", null)
                }
            }
        }

        if (rawJson.isNullOrBlank()) {
            destroySession()
            return PythonExecutionResult(
                success = false,
                output = "انتهت مهلة تنفيذ Python (${totalTimeoutMs / 1000} ثانية). تم إعادة ضبط الجلسة بأمان."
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

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureBootedWebView(): WebView {
        warmWebView?.let { if (isPyodideReady) return it }

        destroySession()

        return suspendCancellableCoroutine { cont ->
            val resumed = AtomicBoolean(false)
            val useLocal = isOfflineRuntimeInstalled()
            val pyodideBaseUrl = if (useLocal) {
                "https://pyodide.monolith.local/assets/"
            } else {
                "https://cdn.jsdelivr.net/pyodide/v0.27.5/full/"
            }

            val hostHtml = buildPyodideHostHtml(pyodideBaseUrl)

            val wv = WebView(context.applicationContext).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.allowFileAccess = false

                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun onBootStatus(status: String) {
                        if (status == "READY") {
                            isPyodideReady = true
                            if (resumed.compareAndSet(false, true) && cont.isActive) {
                                cont.resume(this@apply)
                            }
                        } else if (status.startsWith("BOOT_ERR:")) {
                            isPyodideReady = false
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
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val uri = request?.url ?: return null
                        if (uri.host != "pyodide.monolith.local") return null
                        val path = uri.path.orEmpty()
                        if (path == "/index.html" || path == "/") {
                            return WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(hostHtml.toByteArray(Charsets.UTF_8)))
                        }
                        if (path.startsWith("/assets/")) {
                            val assetRel = path.removePrefix("/assets/").trimStart('/')
                            val rootCanonical = localPyodideDir().canonicalFile
                            val file = File(rootCanonical, assetRel).canonicalFile
                            if (file.path.startsWith(rootCanonical.path)) {
                                // إن لم يكن الملف/الحزمة (مثل numpy/matplotlib/sympy/micropip) محفوظاً محلياً بعد، نزّله من CDN وخزّنه تلقائياً
                                if (!file.isFile || file.length() < 32L) {
                                    fetchAndCachePyodideAsset(assetRel, file)
                                }
                                if (file.isFile && file.length() >= 32L) {
                                    val mime = when (file.extension.lowercase()) {
                                        "wasm" -> "application/wasm"
                                        "js", "mjs" -> "application/javascript"
                                        "json" -> "application/json"
                                        "zip", "whl" -> "application/zip"
                                        else -> "application/octet-stream"
                                    }
                                    val resp = WebResourceResponse(mime, null, FileInputStream(file))
                                    resp.responseHeaders = mapOf(
                                        "Access-Control-Allow-Origin" to "*",
                                        "Cross-Origin-Resource-Policy" to "cross-origin",
                                        "Cache-Control" to "public, max-age=31536000"
                                    )
                                    return resp
                                }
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
            <head><meta charset="utf-8"><script src="$jsSrc"></script></head>
            <body>
            <script>
              let pyodideInstance = null;
              let bootError = null;
              let bootReported = false;
              function reportBoot(status) {
                if (bootReported) return;
                bootReported = true;
                try { MonolithPyBridge.onBootStatus(status); } catch (_e) {}
              }
              window.onerror = function(msg, src, line, col, err) {
                bootError = String((err && err.stack) ? err.stack : msg);
                reportBoot("BOOT_ERR:" + bootError);
              };
              window.addEventListener("unhandledrejection", function(ev) {
                const r = ev && ev.reason;
                bootError = String((r && r.stack) ? r.stack : r);
                if (!pyodideInstance) reportBoot("BOOT_ERR:" + bootError);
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

              (async function init() {
                try {
                  pyodideInstance = await loadPyodide({ indexURL: "$pyodideBaseUrl" });
                  pyodideInstance.FS.mkdirTree("/workspace");
                  pyodideInstance.FS.chdir("/workspace");
                  reportBoot("READY");
                } catch (e) {
                  bootError = String(e && e.stack ? e.stack : e);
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
                    error: "Pyodide غير جاهز (تأكد من الاتصال أو ثبّت حزمة Python من الترسانة): " + (bootError || "")
                  }));
                  return;
                }
                try {
                  const req = JSON.parse(payloadJson);
                  const fs = pyodideInstance.FS;
                  fs.mkdirTree("/workspace");
                  fs.chdir("/workspace");

                  // مزامنة ملفات workspace نحو بيئة Python قبل التنفيذ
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

                  // تحميل الحزم تلقائياً من عبارات import والحزم المحددة دون كسر الكود الخالص عند عدم الحاجة للإنترنت
                  try {
                    await pyodideInstance.loadPackagesFromImports(req.code);
                  } catch (_impErr) {
                    // قد تكون الحزمة غير موجودة محلياً أو غير متاحة بدون إنترنت، نتابع ليعود خطأ Python واضح إن لزم
                  }
                  const extraPkgs = req.packages || [];
                  if (extraPkgs.length > 0) {
                    try {
                      await pyodideInstance.loadPackage(extraPkgs);
                    } catch (_e) {
                      await pyodideInstance.loadPackage("micropip");
                      const micropip = pyodideInstance.pyimport("micropip");
                      for (const p of extraPkgs) {
                        try { await micropip.install(p); } catch (_ig) {}
                      }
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
__ret = ""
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
                    error: String(e && e.stack ? e.stack : e)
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
                wv.post {
                    runCatching { wv.destroy() }
                }
            } catch (_: Exception) {
            }
        }
    }
}
