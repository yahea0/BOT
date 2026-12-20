package com.yahea.bot.automation

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import com.yahea.bot.BotApplication
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.data.ScheduledTaskEntity
import com.yahea.bot.utils.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class ProactiveScheduler(
    private val context: Context,
    private val database: BotDatabase
) {
    private val dao = database.scheduledTaskDao()

    fun observeTasks(): Flow<List<ScheduledTaskEntity>> = dao.observeAll()

    fun canScheduleExactAlarms(): Boolean {
        val am = context.getSystemService(AlarmManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            am.canScheduleExactAlarms()
        } else {
            true
        }
    }

    suspend fun createOrUpdateTask(
        existingId: String? = null,
        botId: String,
        title: String,
        prompt: String,
        intervalMinutes: Int,
        isOneShot: Boolean = false,
        enabled: Boolean = true,
        sendNotification: Boolean = true,
        speakOutLoud: Boolean = false,
        firstDelayMinutes: Int? = null
    ): ScheduledTaskEntity = withContext(Dispatchers.IO) {
        val safeInterval = intervalMinutes.coerceIn(5, 60 * 24 * 30)
        val now = System.currentTimeMillis()
        val id = existingId ?: UUID.randomUUID().toString()
        val old = existingId?.let { dao.getById(it) }
        val delayMin = (firstDelayMinutes ?: safeInterval).coerceIn(1, 60 * 24 * 30)
        val nextMs = if (enabled) now + delayMin * 60_000L else 0L

        val entity = ScheduledTaskEntity(
            id = id,
            botId = botId,
            title = title.trim().ifBlank { "مهمة مجدولة" },
            prompt = prompt.trim(),
            intervalMinutes = safeInterval,
            isOneShot = isOneShot,
            enabled = enabled,
            sendNotification = sendNotification,
            speakOutLoud = speakOutLoud,
            lastRunAtMs = old?.lastRunAtMs ?: 0L,
            nextRunAtMs = nextMs,
            runCount = old?.runCount ?: 0,
            lastStatus = if (enabled) "مجدولة • ${formatIntervalLabel(safeInterval, isOneShot)}" else "متوقفة",
            createdAtMs = old?.createdAtMs ?: now
        )
        dao.upsert(entity)
        if (enabled) scheduleAlarm(entity) else cancelAlarm(entity.id)
        entity
    }

    suspend fun setTaskEnabled(taskId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val task = dao.getById(taskId) ?: return@withContext
        val now = System.currentTimeMillis()
        val nextMs = if (enabled) now + task.intervalMinutes.coerceAtLeast(1) * 60_000L else 0L
        val updated = task.copy(
            enabled = enabled,
            nextRunAtMs = nextMs,
            lastStatus = if (enabled) "نشطة • ستُنفذ بعد ${formatIntervalLabel(task.intervalMinutes, task.isOneShot)}" else "متوقفة"
        )
        dao.upsert(updated)
        if (enabled) scheduleAlarm(updated) else cancelAlarm(taskId)
    }

    suspend fun deleteTask(taskId: String) = withContext(Dispatchers.IO) {
        cancelAlarm(taskId)
        dao.deleteById(taskId)
    }

    suspend fun markTaskExecutedAndReschedule(taskId: String, success: Boolean, statusNote: String) = withContext(Dispatchers.IO) {
        val task = dao.getById(taskId) ?: return@withContext
        val now = System.currentTimeMillis()
        if (task.isOneShot) {
            cancelAlarm(task.id)
            dao.upsert(
                task.copy(
                    enabled = false,
                    lastRunAtMs = now,
                    nextRunAtMs = 0L,
                    runCount = task.runCount + 1,
                    lastStatus = statusNote.take(120)
                )
            )
        } else {
            val nextMs = now + task.intervalMinutes.coerceAtLeast(5) * 60_000L
            val updated = task.copy(
                lastRunAtMs = now,
                nextRunAtMs = if (task.enabled) nextMs else 0L,
                runCount = task.runCount + 1,
                lastStatus = if (success) "نجحت ✓ • ${FileUtils.formatDateTime(now)}" else statusNote.take(120)
            )
            dao.upsert(updated)
            if (updated.enabled) scheduleAlarm(updated)
        }
    }

    suspend fun postponeTaskBriefly(taskId: String, delayMinutes: Int = 2) = withContext(Dispatchers.IO) {
        val task = dao.getById(taskId) ?: return@withContext
        if (!task.enabled) return@withContext
        val nextMs = System.currentTimeMillis() + delayMinutes.coerceAtLeast(1) * 60_000L
        val updated = task.copy(nextRunAtMs = nextMs, lastStatus = "مؤجلة ${delayMinutes} د لوجود مهمة جارية")
        dao.upsert(updated)
        scheduleAlarm(updated)
    }

    suspend fun rescheduleAllEnabledTasks() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val enabledTasks = dao.getEnabledOnce()
        for (task in enabledTasks) {
            val effectiveNext = if (task.nextRunAtMs > now + 10_000L) {
                task.nextRunAtMs
            } else {
                now + 60_000L // إعادة تشغيل أي مهمة فات وقتها بعد دقيقة من الإقلاع
            }
            val updated = task.copy(nextRunAtMs = effectiveNext)
            dao.upsert(updated)
            scheduleAlarm(updated)
        }
    }

    fun scheduleAlarm(task: ScheduledTaskEntity) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = buildPendingIntent(task.id)
        val triggerAt = task.nextRunAtMs.coerceAtLeast(System.currentTimeMillis() + 15_000L)

        try {
            if (canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (_: SecurityException) {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
        }
    }

    fun cancelAlarm(taskId: String) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { am.cancel(buildPendingIntent(taskId)) }
    }

    private fun buildPendingIntent(taskId: String): PendingIntent {
        val intent = Intent(context, ScheduledTaskReceiver::class.java).apply {
            action = ScheduledTaskReceiver.ACTION_RUN_SCHEDULED_TASK
            putExtra(ScheduledTaskReceiver.EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context,
            taskId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        fun formatIntervalLabel(intervalMinutes: Int, isOneShot: Boolean): String {
            if (isOneShot) return "مرة واحدة"
            return when {
                intervalMinutes % (60 * 24) == 0 -> {
                    val d = intervalMinutes / (60 * 24)
                    if (d == 1) "يومياً" else "كل $d أيام"
                }
                intervalMinutes % 60 == 0 -> {
                    val h = intervalMinutes / 60
                    when (h) {
                        1 -> "كل ساعة"
                        2 -> "كل ساعتين"
                        else -> "كل $h ساعات"
                    }
                }
                else -> "كل $intervalMinutes دقيقة"
            }
        }
    }
}

class ScheduledTaskReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        val app = context.applicationContext as? BotApplication ?: return
        val container = app.container

        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                val pending = goAsync()
                container.applicationScope.launch {
                    try {
                        container.proactiveScheduler.rescheduleAllEnabledTasks()
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_RUN_SCHEDULED_TASK -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return
                val pm = context.getSystemService(PowerManager::class.java)
                val wakeLock = runCatching {
                    pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MonolithBot::ScheduledWake")?.apply {
                        setReferenceCounted(false)
                        acquire(45_000L)
                    }
                }.getOrNull()

                val pending = goAsync()
                container.applicationScope.launch {
                    try {
                        val task = container.database.scheduledTaskDao().getById(taskId)
                        if (task != null && task.enabled) {
                            runCatching {
                                AgentForegroundService.startOrUpdate(context, "تنفيذ مهمة مجدولة: ${task.title}")
                            }
                            container.agentEngine.triggerProactiveScheduledTask(task)
                        }
                    } finally {
                        runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_RUN_SCHEDULED_TASK = "com.yahea.bot.ACTION_RUN_SCHEDULED_TASK"
        const val EXTRA_TASK_ID = "extra_scheduled_task_id"
    }
}
