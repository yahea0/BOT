package com.yahea.bot.automation

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class TermuxRawResult(
    val stdout: String = "",
    val stderr: String = "",
    val exitCode: Int = -1,
    val termuxErrCode: Int = -1,
    val termuxErrMsg: String = "",
    val stdoutOriginalLength: Int? = null,
    val stderrOriginalLength: Int? = null,
    val timedOut: Boolean = false
) {
    val isTermuxInternalOk: Boolean
        get() = !timedOut && (termuxErrCode == Activity.RESULT_OK || termuxErrCode == 0 || (termuxErrCode == -1 && termuxErrMsg.isBlank()))
}

class TermuxBridgeManager(
    private val context: Context
) {
    @Volatile
    var currentTermuxCwd: String = TERMUX_HOME
        private set

    private val persistentEnv = ConcurrentHashMap<String, String>()

    fun isTermuxInstalled(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(TERMUX_PKG, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(TERMUX_PKG, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isRunCommandPermissionGranted(): Boolean {
        return context.checkSelfPermission(PERMISSION_RUN_COMMAND) == PackageManager.PERMISSION_GRANTED
    }

    fun openTermuxApp(): Boolean {
        return try {
            val launch = context.packageManager.getLaunchIntentForPackage(TERMUX_PKG) ?: return false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launch)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun resetSession() {
        currentTermuxCwd = TERMUX_HOME
        persistentEnv.clear()
    }

    fun expandTermuxPath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return currentTermuxCwd
        return when {
            trimmed == "~" -> TERMUX_HOME
            trimmed.startsWith("~/") -> "$TERMUX_HOME/${trimmed.removePrefix("~/")}"
            trimmed == "\$HOME" || trimmed == "\${HOME}" -> TERMUX_HOME
            trimmed.startsWith("\$HOME/") -> "$TERMUX_HOME/${trimmed.removePrefix("\$HOME/")}"
            trimmed == "\$PREFIX" || trimmed == "\${PREFIX}" -> TERMUX_PREFIX
            trimmed.startsWith("\$PREFIX/") -> "$TERMUX_PREFIX/${trimmed.removePrefix("\$PREFIX/")}"
            trimmed.startsWith("/") -> trimmed
            else -> "${currentTermuxCwd.trimEnd('/')}/$trimmed"
        }
    }

    private fun shQuote(value: String): String {
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }

    private fun setupHelpMessage(): String {
        return """
            تعذر تنفيذ الأمر عبر جسر Termux. تحقق من الشرطين التاليين لمرة واحدة:
            1) صلاحية التطبيق: الإعدادات ← التطبيقات ← Monolith BOT ← الأذونات ← أذونات إضافية ← «تشغيل الأوامر في بيئة Termux».
            2) تفعيل allow-external-apps داخل Termux بتنفيذ هذا الأمر مرة واحدة داخل تطبيق Termux:
            $ALLOW_EXTERNAL_APPS_CMD
        """.trimIndent()
    }

    suspend fun runRaw(
        script: String,
        workdir: String = TERMUX_HOME,
        stdin: String? = null,
        background: Boolean = true,
        openUiSession: Boolean = false,
        timeoutSeconds: Int = 60,
        commandPathOverride: String? = null
    ): TermuxRawResult = withContext(Dispatchers.IO) {
        if (!isTermuxInstalled()) {
            return@withContext TermuxRawResult(
                stderr = "تطبيق Termux (com.termux) غير مثبت على الجهاز.",
                exitCode = -1,
                termuxErrCode = -99,
                termuxErrMsg = "TERMUX_NOT_INSTALLED"
            )
        }
        if (!isRunCommandPermissionGranted()) {
            return@withContext TermuxRawResult(
                stderr = "صلاحية com.termux.permission.RUN_COMMAND غير ممنوحة بعد.\n${setupHelpMessage()}",
                exitCode = -1,
                termuxErrCode = -98,
                termuxErrMsg = "PERMISSION_DENIED"
            )
        }

        val candidates = if (!commandPathOverride.isNullOrBlank()) {
            listOf(commandPathOverride)
        } else {
            listOf("$TERMUX_BIN/bash", "$TERMUX_BIN/sh")
        }

        var lastRes = TermuxRawResult(timedOut = true)
        for (shellPath in candidates) {
            lastRes = dispatchSingleIntent(
                shellPath = shellPath,
                script = script,
                workdir = expandTermuxPath(workdir),
                stdin = stdin,
                background = if (openUiSession) false else background,
                openUiSession = openUiSession,
                timeoutSeconds = timeoutSeconds
            )
            val missingBash = shellPath.endsWith("/bash") &&
                !lastRes.timedOut &&
                lastRes.termuxErrCode != Activity.RESULT_OK &&
                (lastRes.termuxErrMsg.contains("bash", true) || lastRes.termuxErrMsg.contains("not found", true) || lastRes.termuxErrMsg.contains("No such file", true))
            if (!missingBash) break
        }
        lastRes
    }

    private suspend fun dispatchSingleIntent(
        shellPath: String,
        script: String,
        workdir: String,
        stdin: String?,
        background: Boolean,
        openUiSession: Boolean,
        timeoutSeconds: Int
    ): TermuxRawResult {
        val execId = executionCounter.getAndIncrement()
        val deferred = CompletableDeferred<TermuxRawResult>()
        pendingCallbacks[execId] = deferred

        val resultIntent = Intent(context, TermuxResultReceiver::class.java).apply {
            action = TermuxResultReceiver.ACTION_TERMUX_RESULT
            putExtra(TermuxResultReceiver.EXTRA_EXEC_ID, execId)
        }

        val piFlags = PendingIntent.FLAG_ONE_SHOT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pendingIntent = PendingIntent.getBroadcast(context, execId, resultIntent, piFlags)

        val useStdinForScript = stdin.isNullOrEmpty() && script.toByteArray(Charsets.UTF_8).size > 28_000
        val isBash = shellPath.endsWith("/bash")

        val intent = Intent(TERMUX_ACTION).apply {
            setClassName(TERMUX_PKG, TERMUX_RUN_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, shellPath)
            if (useStdinForScript) {
                putExtra(EXTRA_ARGUMENTS, if (isBash) arrayOf("-l", "-s") else arrayOf("-s"))
                putExtra(EXTRA_STDIN, script)
            } else {
                putExtra(EXTRA_ARGUMENTS, if (isBash) arrayOf("-lc", script) else arrayOf("-c", script))
                if (!stdin.isNullOrEmpty()) {
                    putExtra(EXTRA_STDIN, stdin)
                }
            }
            putExtra(EXTRA_WORKDIR, workdir)
            putExtra(EXTRA_BACKGROUND, background)
            if (!background) {
                putExtra(EXTRA_SESSION_ACTION, if (openUiSession) "0" else "1")
            }
            putExtra(EXTRA_COMMAND_LABEL, "Monolith BOT")
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }

        return try {
            try {
                context.startForegroundService(intent)
            } catch (_: Exception) {
                context.startService(intent)
            }

            if (openUiSession) {
                return TermuxRawResult(
                    stdout = "تم إرسال الأمر وفتحه في جلسة مرئية داخل تطبيق Termux.",
                    exitCode = 0,
                    termuxErrCode = Activity.RESULT_OK
                )
            }

            val safeMs = timeoutSeconds.coerceIn(5, 360) * 1000L
            withTimeoutOrNull(safeMs) {
                deferred.await()
            } ?: TermuxRawResult(
                stderr = "انتهت مهلة انتظار رد Termux (${timeoutSeconds}ث).\n${setupHelpMessage()}",
                exitCode = -1,
                termuxErrCode = -97,
                termuxErrMsg = "TIMEOUT",
                timedOut = true
            )
        } catch (e: SecurityException) {
            TermuxRawResult(
                stderr = "رُفض الوصول إلى Termux بسبب الصلاحيات: ${e.message}\n${setupHelpMessage()}",
                exitCode = -1,
                termuxErrCode = -96,
                termuxErrMsg = e.message ?: "SECURITY_EXCEPTION"
            )
        } catch (e: Exception) {
            TermuxRawResult(
                stderr = "فشل إرسال الأمر إلى Termux: ${e.message}\n${setupHelpMessage()}",
                exitCode = -1,
                termuxErrCode = -95,
                termuxErrMsg = e.message ?: "DISPATCH_ERROR"
            )
        } finally {
            pendingCallbacks.remove(execId)
        }
    }

    /**
     * تنفيذ أمر مستمر في بيئة Termux (يحفظ cd ومتغيرات export ويحمي من حد Binder 100KB تلقائياً)
     */
    suspend fun execPersistent(
        command: String,
        timeoutSeconds: Int = 90,
        workdir: String? = null,
        stdin: String? = null,
        openUiSession: Boolean = false
    ): Pair<Boolean, String> {
        if (command.isBlank()) return false to "الأمر فارغ."

        if (!workdir.isNullOrBlank()) {
            currentTermuxCwd = expandTermuxPath(workdir)
        }

        Regex("^\\s*export\\s+([A-Za-z_][A-Za-z0-9_]*)=(.+)$", RegexOption.MULTILINE)
            .findAll(command)
            .forEach { m ->
                val k = m.groupValues[1]
                val v = m.groupValues[2].trim().trim('"', '\'')
                if (!v.contains('$') && !v.contains(';') && !v.contains('`')) {
                    persistentEnv[k] = v
                }
            }

        val logId = "${System.currentTimeMillis()}_${executionCounter.get()}"
        val envPrefix = persistentEnv.entries.joinToString("\n") { (k, v) ->
            "export $k=${shQuote(v)}"
        }

        val wrappedScript = if (openUiSession) {
            """
                export PREFIX="$TERMUX_PREFIX"
                export HOME="$TERMUX_HOME"
                export PATH="${'$'}PREFIX/bin:${'$'}PATH"
                $envPrefix
                $command
            """.trimIndent()
        } else {
            """
                export PREFIX="$TERMUX_PREFIX"
                export HOME="$TERMUX_HOME"
                export PATH="${'$'}PREFIX/bin:${'$'}PATH"
                $envPrefix
                mkdir -p "${'$'}HOME/.monolith_logs" 2>/dev/null
                __ML_LOG="${'$'}HOME/.monolith_logs/cmd_$logId.log"
                __ML_PWD_FILE="${'$'}HOME/.monolith_logs/pwd_$logId.txt"
                : > "${'$'}__ML_LOG" 2>/dev/null
                __ml_finish() {
                  __ML_EC=${'$'}?
                  __ML_SZ=${'$'}(wc -c < "${'$'}__ML_LOG" 2>/dev/null | tr -d ' ')
                  [ -z "${'$'}__ML_SZ" ] && __ML_SZ=0
                  if [ "${'$'}__ML_SZ" -le 56000 ]; then
                    cat "${'$'}__ML_LOG" 2>/dev/null
                    rm -f "${'$'}__ML_LOG" 2>/dev/null
                  else
                    head -c 24000 "${'$'}__ML_LOG" 2>/dev/null
                    printf '\n\n... [تم اختصار المخرج الضخم: %s بايت — السجل الكامل محفوظ داخل Termux في: %s (اقرأه عبر termux_fs)] ...\n\n' "${'$'}__ML_SZ" "${'$'}__ML_LOG"
                    tail -c 24000 "${'$'}__ML_LOG" 2>/dev/null
                  fi
                  __ML_CUR="${'$'}(cat "${'$'}__ML_PWD_FILE" 2>/dev/null || pwd)"
                  rm -f "${'$'}__ML_PWD_FILE" 2>/dev/null
                  printf '\n__MONOLITH_PWD__:%s\n__MONOLITH_EC__:%s\n' "${'$'}__ML_CUR" "${'$'}__ML_EC"
                }
                trap '__ml_finish' EXIT
                {
                  $command
                  __ML_SUB=${'$'}?
                  pwd > "${'$'}__ML_PWD_FILE" 2>/dev/null
                  exit "${'$'}__ML_SUB"
                } > "${'$'}__ML_LOG" 2>&1
            """.trimIndent()
        }

        val raw = runRaw(
            script = wrappedScript,
            workdir = currentTermuxCwd,
            stdin = stdin,
            background = !openUiSession,
            openUiSession = openUiSession,
            timeoutSeconds = timeoutSeconds
        )

        if (!raw.isTermuxInternalOk) {
            val msg = buildString {
                if (raw.termuxErrMsg.isNotBlank()) append("خطأ جسر Termux (${raw.termuxErrCode}): ${raw.termuxErrMsg}\n")
                if (raw.stderr.isNotBlank()) append(raw.stderr)
            }.trim().ifEmpty { setupHelpMessage() }
            return false to msg
        }

        if (openUiSession) {
            return true to raw.stdout
        }

        var output = raw.stdout
        var realExitCode = raw.exitCode

        val pwdMatch = Regex("__MONOLITH_PWD__:([^\\r\\n]+)").findAll(output).lastOrNull()
        if (pwdMatch != null) {
            val newDir = pwdMatch.groupValues[1].trim()
            if (newDir.startsWith("/")) currentTermuxCwd = newDir
        }
        val ecMatch = Regex("__MONOLITH_EC__:(-?\\d+)").findAll(output).lastOrNull()
        if (ecMatch != null) {
            ecMatch.groupValues[1].toIntOrNull()?.let { realExitCode = it }
        }

        output = output
            .replace(Regex("\\n?__MONOLITH_PWD__:[^\\r\\n]+"), "")
            .replace(Regex("\\n?__MONOLITH_EC__:-?\\d+"), "")
            .trim()

        val report = buildString {
            append("TERMUX CWD: $currentTermuxCwd | ExitCode: $realExitCode\n")
            if (output.isNotBlank()) append(output)
            if (raw.stderr.isNotBlank()) append("\nSTDERR:\n${raw.stderr.trim()}")
        }.trim()

        return (realExitCode == 0) to report
    }

    suspend fun getStatusAndToolsReport(): Pair<Boolean, String> {
        val installed = isTermuxInstalled()
        val permOk = isRunCommandPermissionGranted()
        if (!installed) {
            return false to "حالة Termux: غير مثبت على الهاتف (com.termux)."
        }
        if (!permOk) {
            return false to "حالة Termux: مثبت ✓ لكن صلاحية RUN_COMMAND غير ممنوحة بعد.\n${setupHelpMessage()}"
        }

        val probeScript = """
            export PREFIX="$TERMUX_PREFIX"
            export HOME="$TERMUX_HOME"
            export PATH="${'$'}PREFIX/bin:${'$'}PATH"
            echo "TERMUX_OK=1"
            echo "HOME=${'$'}HOME"
            echo "PREFIX=${'$'}PREFIX"
            echo "STORAGE=$( [ -d "${'$'}HOME/storage/shared" ] && echo "OK" || echo "MISSING" )"
            echo "SHARED_BRIDGE=$( [ -w "$SHARED_BRIDGE_DIR" ] || mkdir -p "$SHARED_BRIDGE_DIR" 2>/dev/null && echo "OK" || echo "NO" )"
            echo "TOOLS_PRESENT="
            for t in bash git python3 pip3 node npm npx esbuild tsc clang gcc make cmake go rustc cargo php ruby ffmpeg ffprobe magick convert tesseract zip unzip 7z ssh scp rsync adb rg fd ruff eslint prettier aapt2 aapt d8 dx ecj apksigner zipalign java javac sqlite3 jq curl wget; do
              if command -v "${'$'}t" >/dev/null 2>&1; then
                printf " %s" "${'$'}t"
              fi
            done
            echo ""
            echo "TOOLS_MISSING="
            for t in git python3 node npm esbuild clang go rustc ffmpeg magick tesseract zip 7z ssh rsync adb rg fd ruff eslint prettier aapt2 d8 apksigner zipalign java javac; do
              if ! command -v "${'$'}t" >/dev/null 2>&1; then
                printf " %s" "${'$'}t"
              fi
            done
            echo ""
            echo "ANDROID_JAR=$( [ -f "${'$'}HOME/android-sdk/android.jar" ] && echo "OK" || echo "MISSING" )"
            echo "TESS_ARA=$( ( [ -f "${'$'}PREFIX/share/tessdata/ara.traineddata" ] || [ -f "${'$'}HOME/tessdata/ara.traineddata" ] ) && echo "OK" || echo "MISSING" )"
            echo "DISK=$(df -h "${'$'}HOME" 2>/dev/null | tail -n 1)"
            echo "HOME_ITEMS=$(ls -1A "${'$'}HOME" 2>/dev/null | head -n 30 | tr '\n' ' ')"
        """.trimIndent()

        val res = runRaw(probeScript, timeoutSeconds = 12)
        if (!res.isTermuxInternalOk || !res.stdout.contains("TERMUX_OK=1")) {
            return false to "فشل الاتصال بجسر Termux:\n${res.termuxErrMsg}\n${res.stderr}\n\n${setupHelpMessage()}".trim()
        }

        val lines = res.stdout.lines().associate { line ->
            val idx = line.indexOf('=')
            if (idx > 0) line.substring(0, idx) to line.substring(idx + 1).trim() else line to ""
        }

        val report = buildString {
            append("=== جسر Termux الكامل: متصل ونشط ✓ ===\n")
            append("• المسار الرئيسي (HOME): ${lines["HOME"]}\n")
            append("• الأدوات (PREFIX): ${lines["PREFIX"]}\n")
            append("• وصول التخزين المشترك (~/storage/shared): ${if (lines["STORAGE"] == "OK") "مفعّل ✓" else "غير مفعّل (نفّذ termux-setup-storage داخل Termux لتسريع نقل الملفات الضخمة)"}\n")
            append("• جسر النقل السريع المشترك: ${if (lines["SHARED_BRIDGE"] == "OK") "جاهز ✓" else "سيتم استخدام النقل الآمن Base64 تلقائياً"}\n")
            append("• android.jar (API 33): ${if (lines["ANDROID_JAR"] == "OK") "مثبت ✓" else "غير مثبت (ثبّته عبر android_build)"}\n")
            append("• Tesseract عربي (ara.traineddata): ${if (lines["TESS_ARA"] == "OK") "مثبت ✓" else "غير مثبت (ثبّته عبر ocr)"}\n")
            append("• الأدوات المثبتة: ${lines["TOOLS_PRESENT"]?.ifBlank { "الأساسية فقط" }}\n")
            append("• الأدوات غير المثبتة: ${lines["TOOLS_MISSING"]?.ifBlank { "لا يوجد — الترسانة مكتملة ✓" }}\n")
            append("• المساحة: ${lines["DISK"]}\n")
            append("• محتويات ~/: ${lines["HOME_ITEMS"]}")
        }
        return true to report
    }

    /**
     * وصول كامل وشامل لجميع الملفات داخل Termux:
     * list, tree, stat, read, write, append, patch, grep, find, mkdir, delete, move, copy, chmod
     */
    suspend fun fileSystemAction(
        action: String,
        path: String,
        destPath: String = "",
        content: String = "",
        oldText: String = "",
        newText: String = "",
        pattern: String = "",
        startLine: Int = 1,
        endLine: Int = 350,
        maxDepth: Int = 4,
        mode: String = ""
    ): Pair<Boolean, String> {
        val target = expandTermuxPath(path.ifBlank { "~" })
        val qt = shQuote(target)

        return when (action.lowercase().trim()) {
            "list", "ls" -> {
                execPersistent("ls -la --color=never $qt", timeoutSeconds = 20)
            }

            "tree" -> {
                val depth = maxDepth.coerceIn(1, 8)
                val cmd = """
                    if command -v tree >/dev/null 2>&1; then
                      tree -a -L $depth --noreport $qt | head -n 300
                    else
                      find $qt -maxdepth $depth 2>/dev/null | head -n 300
                    fi
                """.trimIndent()
                execPersistent(cmd, timeoutSeconds = 25)
            }

            "stat" -> {
                val cmd = """
                    ls -ld $qt 2>&1
                    if [ -f $qt ]; then
                      wc -l -c $qt 2>/dev/null
                      file $qt 2>/dev/null || true
                      sha256sum $qt 2>/dev/null || true
                    fi
                """.trimIndent()
                execPersistent(cmd, timeoutSeconds = 20)
            }

            "read" -> {
                val s = startLine.coerceAtLeast(1)
                val e = endLine.coerceAtLeast(s).coerceAtMost(s + 800)
                val cmd = """
                    if [ ! -f $qt ]; then echo "FILE_NOT_FOUND: $target" >&2; exit 1; fi
                    TOTAL=${'$'}(wc -l < $qt | tr -d ' ')
                    echo "FILE: $target | TOTAL_LINES: ${'$'}TOTAL | RANGE: $s..$e"
                    awk -v s=$s -v e=$e 'NR>=s && NR<=e { printf "%d: %s\n", NR, ${'$'}0 }' $qt
                """.trimIndent()
                execPersistent(cmd, timeoutSeconds = 25)
            }

            "write" -> writeTermuxFileChunked(target, content.toByteArray(Charsets.UTF_8), append = false)

            "append" -> writeTermuxFileChunked(target, content.toByteArray(Charsets.UTF_8), append = true)

            "patch" -> patchTermuxFile(target, oldText, newText)

            "grep" -> {
                if (pattern.isBlank()) return false to "نمط البحث pattern فارغ."
                val qp = shQuote(pattern)
                val cmd = """
                    if command -v rg >/dev/null 2>&1; then
                      rg -n --no-heading --max-count 100 -C 1 -- $qp $qt | head -n 220
                    else
                      grep -rnE -C 1 -- $qp $qt 2>/dev/null | head -n 220
                    fi
                """.trimIndent()
                execPersistent(cmd, timeoutSeconds = 35)
            }

            "find" -> {
                if (pattern.isBlank()) return false to "نمط الاسم pattern فارغ."
                val qp = shQuote(pattern)
                val cmd = """
                    if command -v fd >/dev/null 2>&1; then
                      fd --max-results 150 -- $qp $qt
                    else
                      find $qt -iname "*${pattern.replace("\"", "")}*" 2>/dev/null | head -n 150
                    fi
                """.trimIndent()
                execPersistent(cmd, timeoutSeconds = 30)
            }

            "mkdir" -> execPersistent("mkdir -p $qt && echo 'OK: mkdir $target'", timeoutSeconds = 15)

            "delete", "rm" -> {
                if (target == "/" || target == TERMUX_HOME || target == TERMUX_PREFIX) {
                    return false to "محظور حذف جذر النظام أو HOME أو PREFIX."
                }
                execPersistent("rm -rf $qt && echo 'OK: deleted $target'", timeoutSeconds = 25)
            }

            "move", "mv", "rename" -> {
                if (destPath.isBlank()) return false to "حدد dest_path."
                val qd = shQuote(expandTermuxPath(destPath))
                execPersistent("mkdir -p \"${'$'}(dirname $qd)\" && mv $qt $qd && echo 'OK: moved'", timeoutSeconds = 25)
            }

            "copy", "cp" -> {
                if (destPath.isBlank()) return false to "حدد dest_path."
                val qd = shQuote(expandTermuxPath(destPath))
                execPersistent("mkdir -p \"${'$'}(dirname $qd)\" && cp -r $qt $qd && echo 'OK: copied'", timeoutSeconds = 35)
            }

            "chmod" -> {
                val m = mode.ifBlank { "+x" }
                execPersistent("chmod ${shQuote(m)} $qt && echo 'OK: chmod $m'", timeoutSeconds = 15)
            }

            else -> false to "إجراء غير مدعوم ($action). المتاح: list, tree, stat, read, write, append, patch, grep, find, mkdir, delete, move, copy, chmod."
        }
    }

    private suspend fun writeTermuxFileChunked(targetPath: String, bytes: ByteArray, append: Boolean): Pair<Boolean, String> {
        val qt = shQuote(targetPath)
        val prepRes = runRaw(
            script = if (append) {
                "mkdir -p \"${'$'}(dirname $qt)\" && touch $qt"
            } else {
                "mkdir -p \"${'$'}(dirname $qt)\" && : > $qt"
            },
            timeoutSeconds = 15
        )
        if (!prepRes.isTermuxInternalOk || prepRes.exitCode != 0) {
            return false to "تعذر تجهيز الملف في Termux: ${prepRes.stderr.ifBlank { prepRes.termuxErrMsg }}"
        }

        val chunkSize = 27_000 // قابل للقسمة على 3 لسلامة Base64
        var offset = 0
        while (offset < bytes.size) {
            val end = (offset + chunkSize).coerceAtMost(bytes.size)
            val slice = bytes.copyOfRange(offset, end)
            val b64 = Base64.encodeToString(slice, Base64.NO_WRAP)
            val writeRes = runRaw(
                script = "base64 -d >> $qt",
                stdin = b64,
                timeoutSeconds = 25
            )
            if (!writeRes.isTermuxInternalOk || writeRes.exitCode != 0) {
                // محاولة عبر الوسيطة النصية إن لم يدعم stdin في إصدار أقدم
                val fallbackRes = runRaw(
                    script = "printf '%s' ${shQuote(b64)} | base64 -d >> $qt",
                    timeoutSeconds = 25
                )
                if (!fallbackRes.isTermuxInternalOk || fallbackRes.exitCode != 0) {
                    return false to "فشل كتابة جزء من الملف (${offset}/${bytes.size}): ${fallbackRes.stderr.ifBlank { writeRes.stderr }}"
                }
            }
            offset = end
        }
        return true to "تم ${if (append) "إلحاق" else "حفظ"} الملف في Termux: $targetPath (${bytes.size} بايت)"
    }

    private suspend fun readTermuxFileBytesChunked(targetPath: String, maxBytes: Long = 20_000_000L): Pair<Boolean, Pair<ByteArray?, String>> {
        val qt = shQuote(targetPath)
        val statRes = runRaw(
            script = "if [ ! -f $qt ]; then echo 'MISSING'; exit 2; fi; wc -c < $qt | tr -d ' '; sha256sum $qt 2>/dev/null | awk '{print ${'$'}1}'",
            timeoutSeconds = 15
        )
        if (!statRes.isTermuxInternalOk || statRes.exitCode != 0 || statRes.stdout.contains("MISSING")) {
            return false to (null to "الملف غير موجود في Termux: $targetPath")
        }
        val lines = statRes.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val totalSize = lines.firstOrNull()?.toLongOrNull() ?: return false to (null to "تعذر معرفة حجم الملف في Termux.")
        val remoteHash = lines.getOrNull(1).orEmpty()

        if (totalSize > maxBytes) {
            return false to (null to "حجم الملف ($totalSize بايت) يتجاوز حد النقل عبر Base64؛ فعّل termux-setup-storage للنقل المباشر.")
        }

        val outBytes = ByteArray(totalSize.toInt())
        val chunkSize = 36_000
        var offset = 0L
        while (offset < totalSize) {
            val len = minOf(chunkSize.toLong(), totalSize - offset).toInt()
            val chunkRes = runRaw(
                script = "dd if=$qt bs=1 skip=$offset count=$len 2>/dev/null | base64 | tr -d '\\n\\r'",
                timeoutSeconds = 30
            )
            if (!chunkRes.isTermuxInternalOk || chunkRes.exitCode != 0) {
                return false to (null to "فشل قراءة جزء عند $offset: ${chunkRes.stderr}")
            }
            val decoded = runCatching { Base64.decode(chunkRes.stdout.trim(), Base64.DEFAULT) }.getOrNull()
                ?: return false to (null to "فشل فك Base64 للجزء عند $offset.")
            System.arraycopy(decoded, 0, outBytes, offset.toInt(), minOf(decoded.size, (totalSize - offset).toInt()))
            offset += len
        }

        if (remoteHash.length == 64) {
            val localHash = sha256Hex(outBytes)
            if (!localHash.equals(remoteHash, ignoreCase = true)) {
                return false to (null to "تحقق SHA-256 لم يتطابق بعد النقل (محلي: $localHash vs Termux: $remoteHash).")
            }
        }
        return true to (outBytes to remoteHash)
    }

    private suspend fun patchTermuxFile(targetPath: String, oldText: String, newText: String): Pair<Boolean, String> {
        if (oldText.isEmpty()) return false to "old_text فارغ."
        val (readOk, pair) = readTermuxFileBytesChunked(targetPath, maxBytes = 4_000_000L)
        if (!readOk || pair.first == null) return false to pair.second

        val original = String(pair.first!!, Charsets.UTF_8).replace("\r\n", "\n")
        val oldNorm = oldText.replace("\r\n", "\n")
        val newNorm = newText.replace("\r\n", "\n")

        var count = 0
        var idx = 0
        while (true) {
            val pos = original.indexOf(oldNorm, idx)
            if (pos < 0) break
            count++
            idx = pos + oldNorm.length
        }
        if (count == 0) return false to "لم يتم العثور على old_text داخل $targetPath."
        if (count > 1) return false to "تكرر old_text عدد $count مرات في $targetPath؛ أضف أسطراً محيطة ليكون فريداً."

        val qt = shQuote(targetPath)
        runRaw("cp -f $qt ${shQuote("$targetPath.monolith.bak")} 2>/dev/null || true", timeoutSeconds = 10)

        val updated = original.replaceFirst(oldNorm, newNorm)
        val (wOk, wMsg) = writeTermuxFileChunked(targetPath, updated.toByteArray(Charsets.UTF_8), append = false)
        return if (wOk) {
            true to "تم تعديل $targetPath بنجاح مع نسخة احتياطية ($targetPath.monolith.bak) | الأسطر الآن: ${updated.lines().size}"
        } else {
            false to wMsg
        }
    }

    /**
     * نقل ثنائي الاتجاه بين workspace التطبيق وأي مسار داخل Termux (مجلد مشترك سريع أو Base64 مع تحقق SHA-256)
     */
    suspend fun transferFile(
        direction: String,
        workspacePath: String,
        termuxPath: String,
        workspaceRoot: File
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val baseCanonical = workspaceRoot.canonicalFile
        val localFile = File(workspaceRoot, workspacePath.trimStart('/')).canonicalFile
        if (!localFile.path.startsWith(baseCanonical.path)) {
            return@withContext false to "مسار workspace غير مسموح: $workspacePath"
        }
        val remotePath = expandTermuxPath(termuxPath)
        val bridgeDir = File(SHARED_BRIDGE_DIR)
        val transferId = UUID.randomUUID().toString().take(8)
        val bridgeFile = File(bridgeDir, "xfer_$transferId.bin")

        when (direction.lowercase().trim()) {
            "workspace_to_termux", "to_termux", "push" -> {
                if (!localFile.isFile) return@withContext false to "ملف workspace غير موجود: $workspacePath"

                // المسار السريع عبر المجلد المشترك (إن كان مسموحاً)
                val fastOk = runCatching {
                    bridgeDir.mkdirs()
                    localFile.copyTo(bridgeFile, overwrite = true)
                    val res = runRaw(
                        "mkdir -p \"${'$'}(dirname ${shQuote(remotePath)})\" && cp -f ${shQuote(bridgeFile.absolutePath)} ${shQuote(remotePath)} && rm -f ${shQuote(bridgeFile.absolutePath)}",
                        timeoutSeconds = 60
                    )
                    res.isTermuxInternalOk && res.exitCode == 0
                }.getOrDefault(false)
                runCatching { bridgeFile.delete() }

                if (fastOk) {
                    return@withContext true to "تم نقل ${localFile.name} (${localFile.length()} B) سريعاً إلى Termux: $remotePath"
                }

                // البديل المضمون Base64 (يعمل حتى بدون صلاحية التخزين المشترك!)
                if (localFile.length() > 20_000_000L) {
                    return@withContext false to "حجم الملف يتجاوز 20MB؛ نفّذ termux-setup-storage داخل Termux لتفعيل النقل المباشر السريع."
                }
                val bytes = localFile.readBytes()
                val (wOk, wMsg) = writeTermuxFileChunked(remotePath, bytes, append = false)
                if (wOk) true to "تم النقل الآمن Base64 إلى Termux: $remotePath (${bytes.size} B)" else false to wMsg
            }

            "termux_to_workspace", "from_termux", "pull" -> {
                localFile.parentFile?.mkdirs()

                val fastOk = runCatching {
                    bridgeDir.mkdirs()
                    val res = runRaw(
                        "if [ ! -f ${shQuote(remotePath)} ]; then exit 2; fi; cp -f ${shQuote(remotePath)} ${shQuote(bridgeFile.absolutePath)}",
                        timeoutSeconds = 60
                    )
                    if (res.isTermuxInternalOk && res.exitCode == 0 && bridgeFile.exists()) {
                        bridgeFile.copyTo(localFile, overwrite = true)
                        true
                    } else false
                }.getOrDefault(false)
                runCatching { bridgeFile.delete() }

                if (fastOk) {
                    return@withContext true to "تم جلب الملف سريعاً من Termux ($remotePath) إلى workspace/$workspacePath (${localFile.length()} B)"
                }

                val (rOk, pair) = readTermuxFileBytesChunked(remotePath)
                if (!rOk || pair.first == null) return@withContext false to pair.second
                localFile.writeBytes(pair.first!!)
                true to "تم جلب الملف بأمان (SHA-256 ✓) من Termux ($remotePath) إلى workspace/$workspacePath (${localFile.length()} B)"
            }

            else -> false to "direction يجب أن يكون workspace_to_termux أو termux_to_workspace."
        }
    }

    /**
     * إدارة العمليات الطويلة والخوادم في خلفية Termux (vite / flask / python / builds)
     */
    suspend fun manageBackground(
        action: String,
        command: String = "",
        processId: String = "",
        tailLines: Int = 80
    ): Pair<Boolean, String> {
        return when (action.lowercase().trim()) {
            "start" -> {
                if (command.isBlank()) return false to "الأمر فارغ."
                val id = "tbg_${UUID.randomUUID().toString().take(8)}"
                val script = """
                    mkdir -p "${'$'}HOME/.monolith_bg"
                    nohup bash -lc ${shQuote(command)} > "${'$'}HOME/.monolith_bg/$id.log" 2>&1 < /dev/null &
                    PID=${'$'}!
                    echo "${'$'}PID" > "${'$'}HOME/.monolith_bg/$id.pid"
                    printf '%s' ${shQuote(command)} > "${'$'}HOME/.monolith_bg/$id.cmd"
                    sleep 0.3
                    echo "STARTED id=$id pid=${'$'}PID log=~/.monolith_bg/$id.log"
                    ps -p "${'$'}PID" -o pid,comm 2>/dev/null || true
                """.trimIndent()
                execPersistent(script, timeoutSeconds = 25)
            }

            "list" -> {
                val script = """
                    mkdir -p "${'$'}HOME/.monolith_bg"
                    FOUND=0
                    for pf in "${'$'}HOME/.monolith_bg/"*.pid; do
                      [ -f "${'$'}pf" ] || continue
                      FOUND=1
                      ID="${'$'}(basename "${'$'}pf" .pid)"
                      PID="${'$'}(cat "${'$'}pf" 2>/dev/null)"
                      CMD="${'$'}(cat "${'$'}HOME/.monolith_bg/${'$'}ID.cmd" 2>/dev/null | head -c 70)"
                      if kill -0 "${'$'}PID" 2>/dev/null; then ST="ALIVE"; else ST="STOPPED"; fi
                      echo "• ${'$'}ID | pid=${'$'}PID | ${'$'}ST | ${'$'}CMD"
                    done
                    [ "${'$'}FOUND" -eq 0 ] && echo "لا توجد عمليات خلفية مسجلة في Termux."
                """.trimIndent()
                execPersistent(script, timeoutSeconds = 20)
            }

            "read_log" -> {
                if (processId.isBlank()) return false to "حدد process_id."
                val n = tailLines.coerceIn(10, 300)
                val script = """
                    LF="${'$'}HOME/.monolith_bg/${processId.replace(Regex("[^a-zA-Z0-9_-]"), "")}.log"
                    PF="${'$'}HOME/.monolith_bg/${processId.replace(Regex("[^a-zA-Z0-9_-]"), "")}.pid"
                    if [ ! -f "${'$'}LF" ]; then echo "LOG_NOT_FOUND"; exit 1; fi
                    PID="${'$'}(cat "${'$'}PF" 2>/dev/null)"
                    if [ -n "${'$'}PID" ] && kill -0 "${'$'}PID" 2>/dev/null; then echo "STATUS=ALIVE (pid=${'$'}PID)"; else echo "STATUS=STOPPED"; fi
                    tail -n $n "${'$'}LF"
                """.trimIndent()
                execPersistent(script, timeoutSeconds = 20)
            }

            "stop" -> {
                if (processId.isBlank()) return false to "حدد process_id."
                val cleanId = processId.replace(Regex("[^a-zA-Z0-9_-]"), "")
                val script = """
                    PF="${'$'}HOME/.monolith_bg/$cleanId.pid"
                    if [ ! -f "${'$'}PF" ]; then echo "PROCESS_NOT_FOUND"; exit 1; fi
                    PID="${'$'}(cat "${'$'}PF" 2>/dev/null)"
                    kill "${'$'}PID" 2>/dev/null || true
                    sleep 0.5
                    kill -9 "${'$'}PID" 2>/dev/null || true
                    echo "STOPPED $cleanId (pid=${'$'}PID)"
                """.trimIndent()
                execPersistent(script, timeoutSeconds = 20)
            }

            else -> false to "إجراء غير مدعوم ($action). استخدم: start, list, read_log, stop."
        }
    }

    /**
     * تثبيت حزم الترسانة الكاملة داخل Termux تلقائياً بدون تفاعل يدوي
     */
    suspend fun installSuite(suite: String): Pair<Boolean, String> {
        val corePkgs = "bash coreutils findutils sed gawk grep diffutils patch curl wget unzip zip p7zip tar gzip xz-utils jq sqlite tree less"
        val devPkgs = "git python python-pip nodejs-lts clang make cmake pkg-config rust golang php ruby"
        val mediaPkgs = "ffmpeg imagemagick"
        val ocrPkgs = "tesseract"
        val androidPkgs = "openjdk-17 aapt2 aapt apksigner ecj dx zip"
        val netPkgs = "openssh rsync android-tools nmap netcat-openbsd"
        val searchPkgs = "ripgrep fd"

        val baseEnv = """
            export DEBIAN_FRONTEND=noninteractive
            APT_OPTS="-o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
            pkg update -y ${'$'}APT_OPTS || true
        """.trimIndent()

        val cmd = when (suite.lowercase().trim()) {
            "core" -> "$baseEnv\npkg install -y $corePkgs"
            "dev" -> "$baseEnv\npkg install -y $corePkgs $devPkgs"
            "web" -> """
                $baseEnv
                pkg install -y nodejs-lts python python-pip
                npm install -g typescript esbuild eslint prettier
                pip install --upgrade --break-system-packages ruff 2>/dev/null || pip install --upgrade ruff || true
            """.trimIndent()
            "media" -> "$baseEnv\npkg install -y $mediaPkgs"
            "ocr" -> """
                $baseEnv
                pkg install -y $ocrPkgs
                mkdir -p "${'$'}PREFIX/share/tessdata"
                if [ ! -f "${'$'}PREFIX/share/tessdata/ara.traineddata" ]; then
                  curl -fsSL "https://github.com/tesseract-ocr/tessdata_fast/raw/main/ara.traineddata" -o "${'$'}PREFIX/share/tessdata/ara.traineddata"
                fi
                echo "TESSERACT_READY:"
                tesseract --list-langs 2>&1 || true
            """.trimIndent()
            "android_build" -> """
                $baseEnv
                pkg install -y $androidPkgs
                mkdir -p "${'$'}HOME/android-sdk"
                if [ ! -f "${'$'}HOME/android-sdk/android.jar" ]; then
                  curl -fsSL "https://raw.githubusercontent.com/Sable/android-platforms/master/android-33/android.jar" -o "${'$'}HOME/android-sdk/android.jar"
                fi
                ls -lh "${'$'}HOME/android-sdk/android.jar"
            """.trimIndent()
            "network" -> "$baseEnv\npkg install -y $netPkgs"
            "search" -> """
                $baseEnv
                pkg install -y $searchPkgs python python-pip nodejs-lts
                npm install -g eslint prettier typescript esbuild || true
                pip install --upgrade --break-system-packages ruff 2>/dev/null || pip install --upgrade ruff || true
            """.trimIndent()
            "all" -> """
                $baseEnv
                pkg install -y $corePkgs $searchPkgs $devPkgs $mediaPkgs $ocrPkgs $androidPkgs $netPkgs
                mkdir -p "${'$'}PREFIX/share/tessdata" "${'$'}HOME/android-sdk"
                [ -f "${'$'}PREFIX/share/tessdata/ara.traineddata" ] || curl -fsSL "https://github.com/tesseract-ocr/tessdata_fast/raw/main/ara.traineddata" -o "${'$'}PREFIX/share/tessdata/ara.traineddata"
                [ -f "${'$'}HOME/android-sdk/android.jar" ] || curl -fsSL "https://raw.githubusercontent.com/Sable/android-platforms/master/android-33/android.jar" -o "${'$'}HOME/android-sdk/android.jar"
                npm install -g typescript esbuild eslint prettier || true
                pip install --upgrade --break-system-packages ruff 2>/dev/null || pip install --upgrade ruff || true
                echo "ALL_SUITES_DONE"
            """.trimIndent()
            else -> return false to "حزمة غير معروفة ($suite). المتاح: core, dev, web, media, ocr, android_build, network, search, all."
        }

        // لتثبيت all بدون انتظار مهلة قصيرة نمنح حتى 350 ثانية
        val timeout = if (suite.equals("all", true) || suite.equals("dev", true)) 350 else 220
        return execPersistent(cmd, timeoutSeconds = timeout)
    }

    /**
     * أداة Git حقيقية عبر Termux
     */
    suspend fun runGit(
        gitArgs: String,
        targetDir: String = "",
        timeoutSeconds: Int = 120
    ): Pair<Boolean, String> {
        if (gitArgs.isBlank()) return false to "أمر git فارغ (مثال: status أو clone https://...)."
        val dir = if (targetDir.isBlank()) currentTermuxCwd else expandTermuxPath(targetDir)
        val cmd = """
            if ! command -v git >/dev/null 2>&1; then
              echo "GIT_MISSING: نفّذ termux_setup_tools(suite='dev') لتثبيت git داخل Termux." >&2
              exit 127
            fi
            mkdir -p ${shQuote(dir)} 2>/dev/null
            cd ${shQuote(dir)} && git $gitArgs
        """.trimIndent()
        return execPersistent(cmd, timeoutSeconds = timeoutSeconds)
    }

    /**
     * أداة الوسائط والـ OCR (FFmpeg / FFprobe / ImageMagick / Tesseract ara+eng)
     */
    suspend fun runMediaOrOcr(
        tool: String,
        inputPath: String,
        outputPath: String = "",
        args: String = "",
        ocrLangs: String = "ara+eng",
        isTermuxPath: Boolean = false,
        workspaceRoot: File
    ): Pair<Boolean, String> {
        val remoteIn: String
        val tempTag = UUID.randomUUID().toString().take(8)
        if (isTermuxPath || inputPath.startsWith("~/") || inputPath.startsWith("/data/data/com.termux/")) {
            remoteIn = expandTermuxPath(inputPath)
        } else {
            val fileName = File(inputPath).name
            remoteIn = "$TERMUX_HOME/.monolith_tmp/${tempTag}_$fileName"
            val (ok, msg) = transferFile("workspace_to_termux", inputPath, remoteIn, workspaceRoot)
            if (!ok) return false to msg
        }

        val remoteOut = when {
            outputPath.isBlank() -> ""
            isTermuxPath || outputPath.startsWith("~/") || outputPath.startsWith("/data/data/com.termux/") -> expandTermuxPath(outputPath)
            else -> "$TERMUX_HOME/.monolith_tmp/${tempTag}_out_${File(outputPath).name}"
        }

        val cmd = when (tool.lowercase().trim()) {
            "ffprobe" -> "ffprobe -v quiet -print_format json -show_format -show_streams $args ${shQuote(remoteIn)}"
            "ffmpeg" -> {
                if (remoteOut.isBlank()) return false to "حدد output_path لتنفيذ ffmpeg."
                "mkdir -p \"${'$'}(dirname ${shQuote(remoteOut)})\" && ffmpeg -y -i ${shQuote(remoteIn)} $args ${shQuote(remoteOut)}"
            }
            "magick", "imagemagick", "convert" -> {
                if (remoteOut.isBlank()) return false to "حدد output_path لتنفيذ ImageMagick."
                "BIN=\$(command -v magick || command -v convert); \"${'$'}BIN\" ${shQuote(remoteIn)} $args ${shQuote(remoteOut)}"
            }
            "ocr", "tesseract" -> {
                """
                    export TESSDATA_PREFIX="${'$'}{TESSDATA_PREFIX:-$TERMUX_PREFIX/share/tessdata}"
                    tesseract ${shQuote(remoteIn)} stdout -l ${shQuote(ocrLangs.ifBlank { "eng" })} $args 2>&1
                """.trimIndent()
            }
            else -> return false to "أداة غير معروفة: $tool (المتاح: ffmpeg, ffprobe, magick, ocr)"
        }

        val (ok, execOut) = execPersistent(cmd, timeoutSeconds = 180)
        if (!ok) return false to execOut

        if (remoteOut.isNotBlank() && !isTermuxPath && !outputPath.startsWith("~/") && !outputPath.startsWith("/data/data/com.termux/")) {
            val (pullOk, pullMsg) = transferFile("termux_to_workspace", outputPath, remoteOut, workspaceRoot)
            runRaw("rm -f ${shQuote(remoteIn)} ${shQuote(remoteOut)} 2>/dev/null || true", timeoutSeconds = 10)
            return if (pullOk) true to "$execOut\n$pullMsg" else false to pullMsg
        }
        return true to execOut
    }

    /**
     * بناء وتوقيع APK كامل مباشرة عبر Termux (aapt2 + javac/ecj + d8/dx + zip + zipalign + apksigner)
     */
    suspend fun buildAndroidApkInTermux(
        projectDir: String,
        outputApkName: String = "app-debug.apk"
    ): Pair<Boolean, String> {
        val dir = expandTermuxPath(projectDir)
        val outName = outputApkName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val script = """
            set -e
            PROJ=${shQuote(dir)}
            SDK_JAR="${'$'}HOME/android-sdk/android.jar"
            if [ ! -f "${'$'}SDK_JAR" ]; then
              echo "MISSING android.jar — شغّل termux_setup_tools(suite='android_build') أولاً." >&2
              exit 2
            fi
            for need in aapt2 zip apksigner; do
              if ! command -v "${'$'}need" >/dev/null 2>&1; then
                echo "MISSING ${'$'}need — شغّل termux_setup_tools(suite='android_build')." >&2
                exit 2
              fi
            done
            cd "${'$'}PROJ"
            rm -rf build && mkdir -p build/flat build/gen build/classes build/dex build/out
            if [ -d res ]; then
              aapt2 compile --dir res -o build/flat/resources.zip
              aapt2 link -o build/unsigned.apk -I "${'$'}SDK_JAR" --manifest AndroidManifest.xml --java build/gen build/flat/resources.zip --auto-add-overlay
            else
              aapt2 link -o build/unsigned.apk -I "${'$'}SDK_JAR" --manifest AndroidManifest.xml --java build/gen
            fi
            find src build/gen -name '*.java' > build/sources.txt 2>/dev/null || find . -name '*.java' -not -path './build/*' > build/sources.txt
            if command -v javac >/dev/null 2>&1; then
              javac -source 11 -target 11 -cp "${'$'}SDK_JAR" -d build/classes @build/sources.txt
            else
              ecj -1.8 -cp "${'$'}SDK_JAR" -d build/classes @build/sources.txt
            fi
            if command -v d8 >/dev/null 2>&1; then
              d8 --lib "${'$'}SDK_JAR" --output build/dex ${'$'}(find build/classes -name '*.class')
            else
              dx --dex --output=build/dex/classes.dex build/classes
            fi
            (cd build/dex && zip -j ../unsigned.apk classes*.dex)
            if command -v zipalign >/dev/null 2>&1; then
              zipalign -f -p 4 build/unsigned.apk build/aligned.apk
            else
              cp build/unsigned.apk build/aligned.apk
            fi
            KS="${'$'}HOME/android-sdk/debug.keystore"
            if [ ! -f "${'$'}KS" ]; then
              if command -v keytool >/dev/null 2>&1; then
                keytool -genkeypair -v -keystore "${'$'}KS" -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
              fi
            fi
            if [ -f "${'$'}KS" ]; then
              apksigner sign --ks "${'$'}KS" --ks-pass pass:android --key-pass pass:android --out "build/out/$outName" build/aligned.apk
            else
              apksigner sign --out "build/out/$outName" build/aligned.apk
            fi
            ls -lh "build/out/$outName"
            echo "APK_READY=${'$'}PROJ/build/out/$outName"
        """.trimIndent()
        return execPersistent(script, timeoutSeconds = 240)
    }

    /**
     * أداة Wireless ADB عبر android-tools في Termux
     */
    suspend fun runAdb(adbArgs: String): Pair<Boolean, String> {
        if (adbArgs.isBlank()) return false to "أمر adb فارغ (مثال: devices أو connect 127.0.0.1:PORT أو shell logcat -d -t 80)."
        val cmd = """
            if ! command -v adb >/dev/null 2>&1; then
              echo "ADB_MISSING: شغّل termux_setup_tools(suite='network') لتثبيت android-tools." >&2
              exit 127
            fi
            adb $adbArgs
        """.trimIndent()
        return execPersistent(cmd, timeoutSeconds = 45)
    }

    /**
     * أداة الفحص والتنسيق السريع (ruff, eslint, prettier) عبر Termux
     */
    suspend fun runLinterOrFormatter(
        tool: String,
        targetPath: String,
        fix: Boolean = false,
        isTermuxPath: Boolean = false,
        workspaceRoot: File
    ): Pair<Boolean, String> {
        val remotePath = if (isTermuxPath || targetPath.startsWith("~/") || targetPath.startsWith("/data/data/com.termux/")) {
            expandTermuxPath(targetPath)
        } else {
            val tmpRemote = "$TERMUX_HOME/.monolith_lint/${File(targetPath).name}"
            val (ok, msg) = transferFile("workspace_to_termux", targetPath, tmpRemote, workspaceRoot)
            if (!ok) return false to msg
            tmpRemote
        }

        val qt = shQuote(remotePath)
        val cmd = when (tool.lowercase().trim()) {
            "ruff" -> if (fix) "ruff check --fix $qt && ruff format $qt" else "ruff check $qt"
            "eslint" -> if (fix) "eslint --fix $qt" else "eslint $qt"
            "prettier" -> if (fix) "prettier --write $qt" else "prettier --check $qt"
            else -> return false to "الأداة غير مدعومة ($tool). المتاح: ruff, eslint, prettier."
        }
        val (ok, out) = execPersistent(cmd, timeoutSeconds = 60)
        if (fix && !isTermuxPath && !targetPath.startsWith("~/") && !targetPath.startsWith("/data/data/com.termux/")) {
            transferFile("termux_to_workspace", targetPath, remotePath, workspaceRoot)
        }
        return ok to out
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val TERMUX_PKG = "com.termux"
        const val TERMUX_RUN_SERVICE = "com.termux.app.RunCommandService"
        const val TERMUX_ACTION = "com.termux.RUN_COMMAND"
        const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

        const val TERMUX_HOME = "/data/data/com.termux/files/home"
        const val TERMUX_PREFIX = "/data/data/com.termux/files/usr"
        const val TERMUX_BIN = "/data/data/com.termux/files/usr/bin"
        const val SHARED_BRIDGE_DIR = "/storage/emulated/0/Download/.monolith_termux_bridge"

        private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        private const val EXTRA_STDIN = "com.termux.RUN_COMMAND_STDIN"
        private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
        private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"
        private const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

        const val ALLOW_EXTERNAL_APPS_CMD =
            "mkdir -p ~/.termux && (grep -q '^allow-external-apps' ~/.termux/termux.properties 2>/dev/null && sed -i 's/^allow-external-apps.*/allow-external-apps = true/' ~/.termux/termux.properties || echo 'allow-external-apps = true' >> ~/.termux/termux.properties) && termux-reload-settings"

        private val executionCounter = AtomicInteger(9000)
        private val pendingCallbacks = ConcurrentHashMap<Int, CompletableDeferred<TermuxRawResult>>()

        fun deliverCallback(execId: Int, result: TermuxRawResult) {
            pendingCallbacks.remove(execId)?.complete(result)
        }
    }
}
