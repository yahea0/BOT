package com.yahea.bot.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class TermuxResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null) return
        val execId = intent.getIntExtra(EXTRA_EXEC_ID, -1)
        if (execId < 0) return

        val bundle = intent.getBundleExtra(EXTRA_RESULT_BUNDLE)
        val stdout = bundle?.getString("stdout").orEmpty()
        val stderr = bundle?.getString("stderr").orEmpty()
        val exitCode = bundle?.getInt("exitCode", -1) ?: -1
        val errCode = bundle?.getInt("err", -1) ?: -1
        val errMsg = bundle?.getString("errmsg").orEmpty()
        val stdoutOrigLen = bundle?.get("stdout_original_length")?.toString()?.toIntOrNull()
        val stderrOrigLen = bundle?.get("stderr_original_length")?.toString()?.toIntOrNull()

        TermuxBridgeManager.deliverCallback(
            execId = execId,
            result = TermuxRawResult(
                stdout = stdout,
                stderr = stderr,
                exitCode = exitCode,
                termuxErrCode = errCode,
                termuxErrMsg = errMsg,
                stdoutOriginalLength = stdoutOrigLen,
                stderrOriginalLength = stderrOrigLen
            )
        )
    }

    companion object {
        const val ACTION_TERMUX_RESULT = "com.yahea.bot.ACTION_TERMUX_RESULT"
        const val EXTRA_EXEC_ID = "monolith_exec_id"
        const val EXTRA_RESULT_BUNDLE = "result"
    }
}
