package com.yahea.bot.automation

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebChromeClient
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class WorkspaceToolExecutor(
    private val context: Context,
    private val json: Json
) {

    fun workspaceDir(): File {
        return File(context.filesDir, "workspace").apply { mkdirs() }
    }

    suspend fun runShellCommand(command: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val dir = workspaceDir()
            val process = ProcessBuilder("sh", "-c", command)
                .directory(dir)
                .redirectErrorStream(true)
                .start()

            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@withContext false to "انتهى الوقت المحدد للأمر (15 ثانية)."
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }.take(32_000)
            val exitCode = process.exitValue()
            (exitCode == 0) to "exit=$exitCode\n${output.ifBlank { "(لا يوجد مخرجات نصية)" }}"
        } catch (e: Exception) {
            false to "تعذر تنفيذ أمر الطرفية: ${e.message}"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun executeJavaScriptSandbox(code: String): Pair<Boolean, String> {
        val result = withTimeoutOrNull(10_000L) {
            withContext(Dispatchers.Main) {
                var webView: WebView? = null
                try {
                    suspendCancellableCoroutine<String?> { cont ->
                        val wv = WebView(context.applicationContext).apply {
                            settings.javaScriptEnabled = true
                            webChromeClient = WebChromeClient()
                        }
                        webView = wv
                        val quoted = JSONObject.quote(code)
                        val wrapper = """
                            (function() {
                              var logs = [];
                              var origLog = console.log;
                              var origErr = console.error;
                              console.log = function() {
                                logs.push(Array.prototype.slice.call(arguments).map(String).join(' '));
                              };
                              console.error = function() {
                                logs.push('[ERR] ' + Array.prototype.slice.call(arguments).map(String).join(' '));
                              };
                              try {
                                var res = eval($quoted);
                                return JSON.stringify({
                                  ok: true,
                                  logs: logs.join('\n'),
                                  result: res === undefined ? '' : (typeof res === 'object' ? JSON.stringify(res, null, 2) : String(res))
                                });
                              } catch (err) {
                                return JSON.stringify({
                                  ok: false,
                                  logs: logs.join('\n'),
                                  error: String(err && err.stack ? err.stack : err)
                                });
                              } finally {
                                console.log = origLog;
                                console.error = origErr;
                              }
                            })();
                        """.trimIndent()

                        wv.loadData("<html><body></body></html>", "text/html", "utf-8")
                        wv.postDelayed({
                            wv.evaluateJavascript(wrapper) { out ->
                                if (cont.isActive) cont.resume(out)
                            }
                        }, 120L)
                    }
                } finally {
                    try {
                        webView?.destroy()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        if (result.isNullOrBlank() || result == "null") {
            return false to "انتهى وقت تشغيل JavaScript أو تعذر التنفيذ."
        }
        return try {
            val unwrapped = json.parseToJsonElement(result).jsonPrimitive.content
            val obj = JSONObject(unwrapped)
            val ok = obj.optBoolean("ok", false)
            val logs = obj.optString("logs", "")
            val res = obj.optString("result", "")
            val err = obj.optString("error", "")
            val msg = buildString {
                if (logs.isNotBlank()) append("Console:\n$logs\n")
                if (res.isNotBlank()) append("Result:\n$res\n")
                if (err.isNotBlank()) append("Error:\n$err\n")
            }.trim().ifEmpty { "تم التنفيذ بنجاح." }
            ok to msg
        } catch (_: Exception) {
            true to result
        }
    }

    fun writeWorkspaceFile(relativePath: String, content: String): Pair<Boolean, String> {
        return try {
            val target = safeResolve(relativePath) ?: return false to "مسار ملف غير مسموح."
            target.parentFile?.mkdirs()
            target.writeText(content)
            true to "تم حفظ الملف ${target.name} (${target.length()} بايت) داخل مساحة العمل."
        } catch (e: Exception) {
            false to "خطأ في الحفظ: ${e.message}"
        }
    }

    fun readWorkspaceFile(relativePath: String): Pair<Boolean, String> {
        return try {
            val target = safeResolve(relativePath) ?: return false to "مسار غير مسموح."
            if (!target.exists()) return false to "الملف غير موجود: $relativePath"
            true to target.readText().take(60_000)
        } catch (e: Exception) {
            false to "خطأ في القراءة: ${e.message}"
        }
    }

    fun listWorkspaceFiles(): String {
        val dir = workspaceDir()
        val files = dir.walkTopDown().filter { it.isFile }.take(100).toList()
        if (files.isEmpty()) return "مساحة العمل فارغة حالياً."
        return files.joinToString("\n") {
            val rel = it.relativeTo(dir).path
            "$rel (${it.length()} B)"
        }
    }

    private fun safeResolve(relativePath: String): File? {
        val base = workspaceDir().canonicalFile
        val candidate = File(base, relativePath.trimStart('/')).canonicalFile
        return if (candidate.path.startsWith(base.path)) candidate else null
    }
}
