package com.yahea.bot.automation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

data class ShellExecutionResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false
)

private data class BackgroundProcessRecord(
    val id: String,
    val command: String,
    val process: Process,
    val logFile: File,
    val startedAtMs: Long
)

class TerminalWorkspaceExecutor(private val context: Context) {

    val workspaceRoot: File
        get() = File(context.filesDir, "workspace").apply { mkdirs() }

    val toolsRoot: File
        get() = File(context.filesDir, "tools").apply { mkdirs() }

    private val logsDir: File
        get() = File(workspaceRoot, ".monolith_logs").apply { mkdirs() }

    private val tmpDir: File
        get() = File(context.cacheDir, "shell_tmp").apply { mkdirs() }

    @Volatile
    private var currentWorkingDir: File = workspaceRoot

    private val persistentEnv = ConcurrentHashMap<String, String>()
    private val backgroundProcesses = ConcurrentHashMap<String, BackgroundProcessRecord>()

    fun getCurrentWorkingDirPath(): String = currentWorkingDir.absolutePath

    fun resetShellSession() {
        currentWorkingDir = workspaceRoot
        persistentEnv.clear()
    }

    private fun jarContainsDex(file: File): Boolean {
        if (!file.isFile || file.length() < 100L) return false
        return runCatching {
            ZipFile(file).use { zf ->
                zf.entries().asSequence().any { it.name.endsWith(".dex", ignoreCase = true) }
            }
        }.getOrDefault(false)
    }

    private fun buildEnvironment(pb: ProcessBuilder) {
        val binDir = File(toolsRoot, "bin").apply { mkdirs() }
        val libDir = File(toolsRoot, "lib").apply { mkdirs() }
        val dexDir = File(toolsRoot, "dex").apply { mkdirs() }

        val basePath = pb.environment()["PATH"] ?: "/system/bin:/system/xbin:/vendor/bin"
        val composedPath = buildList {
            add(binDir.absolutePath)
            add(basePath)
        }.joinToString(":")

        val existingLd = pb.environment()["LD_LIBRARY_PATH"].orEmpty()
        val composedLd = buildList {
            add(libDir.absolutePath)
            if (existingLd.isNotBlank()) add(existingLd)
        }.joinToString(":")

        pb.environment()["HOME"] = workspaceRoot.absolutePath
        pb.environment()["WORKSPACE"] = workspaceRoot.absolutePath
        pb.environment()["TOOLS_DIR"] = toolsRoot.absolutePath
        pb.environment()["DEX_DIR"] = dexDir.absolutePath
        pb.environment()["ANDROID_JAR"] = File(libDir, "android.jar").absolutePath
        pb.environment()["TMPDIR"] = tmpDir.absolutePath
        pb.environment()["PATH"] = composedPath
        if (composedLd.isNotBlank()) pb.environment()["LD_LIBRARY_PATH"] = composedLd
        persistentEnv.forEach { (k, v) -> pb.environment()[k] = v }
    }

    /**
     * تعريف دوال shell داخلية لـ javac / dx / d8 حتى لا يمنع SELinux تشغيل سكربتات من filesDir (ExitCode 126)
     * مع منع استدعاء dalvikvm على ملفات JVM .class غير المحولة إلى DEX.
     */
    private fun buildShellPrelude(): String {
        val dexDir = File(toolsRoot, "dex")
        val ecjFile = File(dexDir, "ecj.jar")
        val dxFile = File(dexDir, "dx.jar")
        val ecjDexOk = jarContainsDex(ecjFile)
        val dxDexOk = jarContainsDex(dxFile)

        return buildString {
            append("javac() {\n")
            if (ecjDexOk) {
                append("  dalvikvm -cp \"${ecjFile.absolutePath}\" org.eclipse.jdt.internal.compiler.batch.Main \"\$@\"\n")
            } else {
                append("  echo \"خطأ: ecj.jar غير محوّل لصيغة classes.dex (dalvikvm لا يشغل .class). استخدم أداة termux_exec مع javac/ecj في Termux أو استبدل ecj.jar بنسخة DEX.\" >&2\n")
                append("  return 127\n")
            }
            append("}\n")

            append("dx() {\n")
            if (dxDexOk) {
                append("  dalvikvm -cp \"${dxFile.absolutePath}\" com.android.dx.command.Main \"\$@\"\n")
            } else {
                append("  echo \"خطأ: dx.jar غير محوّل لصيغة classes.dex (dalvikvm لا يشغل .class). استخدم أداة termux_exec (d8/dx) أو android_apk_build عبر Termux.\" >&2\n")
                append("  return 127\n")
            }
            append("}\n")
        }
    }

    suspend fun runShellCommand(command: String, timeoutSeconds: Int = 25): ShellExecutionResult =
        withContext(Dispatchers.IO) {
            val safeTimeout = timeoutSeconds.coerceIn(2, 120).toLong()
            if (!currentWorkingDir.exists() || !currentWorkingDir.isDirectory) {
                currentWorkingDir = workspaceRoot
            }

            Regex("^\\s*export\\s+([A-Za-z_][A-Za-z0-9_]*)=(.+)$", RegexOption.MULTILINE)
                .findAll(command)
                .forEach { m ->
                    val k = m.groupValues[1]
                    val v = m.groupValues[2].trim().trim('"', '\'')
                    if (!v.contains('$') && !v.contains(';')) {
                        persistentEnv[k] = v
                    }
                }

            val pwdMarker = "__MONOLITH_PWD__:"
            val wrappedCmd = buildString {
                append(buildShellPrelude())
                append(command.trimEnd())
                append('\n')
                append("__MONOLITH_EC=$?\n")
                append("printf '\\n$pwdMarker%s\\n' \"$(pwd)\"\n")
                append("exit \$__MONOLITH_EC\n")
            }

            var process: Process? = null
            try {
                val pb = ProcessBuilder("sh", "-c", wrappedCmd)
                pb.directory(currentWorkingDir)
                buildEnvironment(pb)
                process = pb.start()

                val outBuf = StringBuilder()
                val errBuf = StringBuilder()
                val maxCaptureChars = 250_000

                val tOut = Thread {
                    try {
                        process.inputStream.bufferedReader().use { r ->
                            var line: String?
                            while (r.readLine().also { line = it } != null && outBuf.length < maxCaptureChars) {
                                outBuf.append(line).append('\n')
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                val tErr = Thread {
                    try {
                        process.errorStream.bufferedReader().use { r ->
                            var line: String?
                            while (r.readLine().also { line = it } != null && errBuf.length < 100_000) {
                                errBuf.append(line).append('\n')
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                tOut.start()
                tErr.start()

                val finished = process.waitFor(safeTimeout, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    tOut.join(400)
                    tErr.join(400)
                    val partialOut = smartTruncateOutput(outBuf.toString().trim(), "timeout")
                    return@withContext ShellExecutionResult(
                        exitCode = -1,
                        stdout = partialOut,
                        stderr = "انتهت مهلة تنفيذ الأمر ($safeTimeout ثانية).",
                        timedOut = true
                    )
                }

                tOut.join(1000)
                tErr.join(1000)

                val rawOutLines = outBuf.toString().lines().toMutableList()
                val markerIdx = rawOutLines.indexOfLast { it.startsWith(pwdMarker) }
                if (markerIdx >= 0) {
                    val newPwdPath = rawOutLines[markerIdx].removePrefix(pwdMarker).trim()
                    rawOutLines.removeAt(markerIdx)
                    val newDir = File(newPwdPath)
                    if (newDir.exists() && newDir.isDirectory) {
                        currentWorkingDir = newDir
                    }
                }

                val cleanStdout = smartTruncateOutput(rawOutLines.joinToString("\n").trim(), "stdout")
                val cleanStderr = smartTruncateOutput(errBuf.toString().trim(), "stderr")

                ShellExecutionResult(
                    exitCode = process.exitValue(),
                    stdout = cleanStdout,
                    stderr = cleanStderr,
                    timedOut = false
                )
            } catch (e: Exception) {
                ShellExecutionResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = e.message ?: "تعذر تشغيل الطرفية"
                )
            } finally {
                try {
                    process?.destroy()
                } catch (_: Exception) {
                }
            }
        }

    private fun smartTruncateOutput(raw: String, tag: String): String {
        if (raw.isEmpty()) return ""
        val lines = raw.lines()
        if (raw.length <= 10_000 && lines.size <= 160) {
            return raw
        }

        val logName = "cmd_${tag}_${System.currentTimeMillis()}.log"
        val logFile = File(logsDir, logName)
        runCatching { logFile.writeText(raw) }

        val head = lines.take(55).joinToString("\n")
        val tail = lines.takeLast(55).joinToString("\n")
        val omitted = (lines.size - 110).coerceAtLeast(0)
        return buildString {
            append(head)
            append("\n\n... [تم اختصار $omitted سطر (إجمالي ${lines.size} سطر / ${raw.length} حرف) — الناتج الكامل محفوظ في: .monolith_logs/$logName] ...\n\n")
            append(tail)
        }
    }

    suspend fun manageBackgroundProcess(
        action: String,
        command: String = "",
        processId: String = "",
        tailLines: Int = 60
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        when (action.lowercase().trim()) {
            "start" -> {
                if (command.isBlank()) return@withContext false to "الأمر فارغ."
                val id = "bg_${UUID.randomUUID().toString().take(8)}"
                val logFile = File(logsDir, "$id.log")
                logFile.writeText("")
                try {
                    val fullCmd = "${buildShellPrelude()}\n$command"
                    val pb = ProcessBuilder("sh", "-c", fullCmd)
                    pb.directory(currentWorkingDir)
                    buildEnvironment(pb)
                    pb.redirectErrorStream(true)
                    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                    val proc = pb.start()
                    backgroundProcesses[id] = BackgroundProcessRecord(
                        id = id,
                        command = command,
                        process = proc,
                        logFile = logFile,
                        startedAtMs = System.currentTimeMillis()
                    )
                    true to "تم تشغيل العملية في الخلفية: id=$id\nملف السجل: .monolith_logs/$id.log\nالحالة: يعمل الآن (${proc.isAlive})"
                } catch (e: Exception) {
                    false to "تعذر تشغيل العملية في الخلفية: ${e.message}"
                }
            }

            "list" -> {
                if (backgroundProcesses.isEmpty()) {
                    return@withContext true to "لا توجد عمليات خلفية مسجلة حالياً."
                }
                val summary = backgroundProcesses.values.sortedByDescending { it.startedAtMs }.joinToString("\n") { rec ->
                    val status = if (rec.process.isAlive) "يعمل (ALIVE)" else "متوقف (exit=${rec.process.exitValue()})"
                    "• ${rec.id} | $status | السجل: ${rec.logFile.length()} B | الأمر: ${rec.command.take(70)}"
                }
                true to summary
            }

            "read_log" -> {
                val rec = backgroundProcesses[processId]
                    ?: return@withContext false to "لم أجد عملية بالمعرّف: $processId"
                if (!rec.logFile.exists()) return@withContext true to "(ملف السجل فارغ بعد)"
                val lines = rec.logFile.readLines()
                val slice = lines.takeLast(tailLines.coerceIn(10, 300)).joinToString("\n")
                true to "حالة العملية ${rec.id}: ${if (rec.process.isAlive) "يعمل" else "متوقف"}\nآخر ${minOf(lines.size, tailLines)} سطر:\n$slice"
            }

            "stop" -> {
                val rec = backgroundProcesses[processId]
                    ?: return@withContext false to "لم أجد عملية بالمعرّف: $processId"
                try {
                    rec.process.destroy()
                    if (rec.process.isAlive) rec.process.destroyForcibly()
                    true to "تم إيقاف العملية الخلفية $processId بنجاح."
                } catch (e: Exception) {
                    false to "خطأ أثناء الإيقاف: ${e.message}"
                }
            }

            else -> false to "إجراء غير مدعوم ($action). استخدم: start, list, read_log, stop."
        }
    }

    fun resolveWorkspaceFile(relativePath: String): File? {
        val clean = relativePath.trim().trimStart('/')
        if (clean.isEmpty()) return workspaceRoot
        val target = File(workspaceRoot, clean).canonicalFile
        val rootCanonical = workspaceRoot.canonicalFile
        return if (target.path.startsWith(rootCanonical.path)) target else null
    }

    fun writeWorkspaceFile(relativePath: String, content: String, append: Boolean = false): Result<File> {
        val target = resolveWorkspaceFile(relativePath)
            ?: return Result.failure(IllegalArgumentException("مسار غير مسموح خارج مساحة العمل"))
        return try {
            target.parentFile?.mkdirs()
            if (append && target.exists()) {
                target.appendText(content)
            } else {
                target.writeText(content)
            }
            Result.success(target)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun readWorkspaceFile(relativePath: String, startLine: Int = 1, endLine: Int = 350): Result<String> {
        val target = resolveWorkspaceFile(relativePath)
            ?: return Result.failure(IllegalArgumentException("مسار غير صالح"))
        if (!target.exists() || !target.isFile) {
            return Result.failure(IllegalArgumentException("الملف غير موجود: $relativePath"))
        }
        return try {
            val allLines = target.readLines()
            val from = (startLine - 1).coerceIn(0, allLines.size)
            val to = endLine.coerceIn(from, allLines.size)
            val slice = allLines.subList(from, to).mapIndexed { idx, line ->
                "${from + idx + 1}: $line"
            }.joinToString("\n")
            Result.success("إجمالي الأسطر: ${allLines.size}\n$slice".take(28_000))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun listWorkspaceFiles(subDir: String = ""): List<File> {
        val dir = resolveWorkspaceFile(subDir) ?: return emptyList()
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.walkTopDown()
            .filter { file ->
                file.isFile &&
                    !file.absolutePath.contains("/.monolith_vcs/") &&
                    !file.absolutePath.contains("/.monolith_logs/")
            }
            .take(200)
            .toList()
    }

    fun deleteWorkspaceFile(relativePath: String): Boolean {
        val target = resolveWorkspaceFile(relativePath) ?: return false
        return if (target.exists() && target != workspaceRoot.canonicalFile) {
            target.deleteRecursively()
        } else {
            false
        }
    }
}
