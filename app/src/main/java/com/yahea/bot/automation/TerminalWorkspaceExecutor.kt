package com.yahea.bot.automation

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class ShellExecutionResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false
)

class TerminalWorkspaceExecutor(private val context: Context) {

    val workspaceRoot: File
        get() = File(context.filesDir, "workspace").apply { mkdirs() }

    suspend fun runShellCommand(command: String, timeoutSeconds: Int = 20): ShellExecutionResult =
        withContext(Dispatchers.IO) {
            val safeTimeout = timeoutSeconds.coerceIn(2, 60).toLong()
            var process: Process? = null
            try {
                val pb = ProcessBuilder("sh", "-c", command)
                pb.directory(workspaceRoot)
                pb.environment()["HOME"] = workspaceRoot.absolutePath
                pb.environment()["WORKSPACE"] = workspaceRoot.absolutePath
                process = pb.start()

                val outBuf = StringBuilder()
                val errBuf = StringBuilder()

                val tOut = Thread {
                    try {
                        process.inputStream.bufferedReader().use { r ->
                            var line: String?
                            while (r.readLine().also { line = it } != null && outBuf.length < 24_000) {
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
                            while (r.readLine().also { line = it } != null && errBuf.length < 12_000) {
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
                    return@withContext ShellExecutionResult(
                        exitCode = -1,
                        stdout = outBuf.toString().trim(),
                        stderr = "انتهت مهلة تنفيذ الأمر ($safeTimeout ثانية).",
                        timedOut = true
                    )
                }

                tOut.join(1000)
                tErr.join(1000)
                ShellExecutionResult(
                    exitCode = process.exitValue(),
                    stdout = outBuf.toString().trim(),
                    stderr = errBuf.toString().trim(),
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
            .filter { it.isFile }
            .take(150)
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
