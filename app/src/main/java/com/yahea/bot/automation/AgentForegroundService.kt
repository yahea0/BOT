package com.yahea.bot.automation

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.yahea.bot.BotApplication
import com.yahea.bot.MainActivity
import com.yahea.bot.R

class AgentForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        acquireLocks()
        val notif = buildProgressNotification("جاري العمل على مهمتك في الخلفية...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(BG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(BG_NOTIF_ID, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_TASK -> {
                (application as BotApplication).container.agentEngine.cancelCurrentRun()
                stopSelf()
            }
            ACTION_UPDATE_PROGRESS -> {
                ensureLocksHeld()
                val status = intent.getStringExtra(EXTRA_STATUS) ?: "أنا أعمل حالياً في الخلفية..."
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(BG_NOTIF_ID, buildProgressNotification(status))
            }
        }
        return START_STICKY
    }

    private fun ensureLocksHeld() {
        try {
            if (wakeLock?.isHeld != true) acquireLocks()
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MonolithBot::BackgroundAgentLock").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // حتى 4 ساعات متواصلة
            }
        } catch (_: Exception) {
        }

        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            val lockType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockType, "MonolithBot::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun buildProgressNotification(status: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val openPi = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, AgentForegroundService::class.java).apply {
            action = ACTION_STOP_TASK
        }
        val stopPi = PendingIntent.getService(
            this,
            11,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, BotApplication.CHANNEL_AGENT_BG)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Monolith BOT يعمل في الخلفية (مستمر حتى مع قفل الشاشة)")
            .setContentText(status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(status))
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, "إيقاف", stopPi)
            .build()
    }

    override fun onDestroy() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    companion object {
        private const val BG_NOTIF_ID = 5501
        private const val DONE_NOTIF_ID = 5502
        const val ACTION_UPDATE_PROGRESS = "com.yahea.bot.ACTION_UPDATE_PROGRESS"
        const val ACTION_STOP_TASK = "com.yahea.bot.ACTION_STOP_TASK"
        const val EXTRA_STATUS = "extra_status"

        fun startOrUpdate(context: Context, status: String) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                action = ACTION_UPDATE_PROGRESS
                putExtra(EXTRA_STATUS, status)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentForegroundService::class.java))
        }

        fun notifyTaskFinished(context: Context, botName: String, replyPreview: String) {
            try {
                val openIntent = Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val openPi = PendingIntent.getActivity(
                    context,
                    12,
                    openIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )

                val cleanPreview = replyPreview.replace(Regex("[*_`#]"), "").trim().take(280)
                val notif = NotificationCompat.Builder(context, BotApplication.CHANNEL_AGENT_DONE)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle("الرد جاهز • $botName")
                    .setContentText(cleanPreview)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(cleanPreview))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(openPi)
                    .build()

                context.getSystemService(NotificationManager::class.java).notify(DONE_NOTIF_ID, notif)
            } catch (_: Exception) {
            }
        }
    }
}
