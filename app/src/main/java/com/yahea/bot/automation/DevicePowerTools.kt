package com.yahea.bot.automation

import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.yahea.bot.BotApplication
import com.yahea.bot.MainActivity
import com.yahea.bot.R
import com.yahea.bot.data.BotDatabase
import com.yahea.bot.utils.FileUtils
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class DevicePowerTools(
    private val context: Context,
    private val database: BotDatabase
) {
    /**
     * تقرير شامل ولحظي عن حالة الهاتف (البطارية، الحرارة، الرام، التخزين، الشبكة، الشاشة، الصوت، الوقت)
     */
    fun getDeviceStatusReport(): Pair<Boolean, String> {
        return try {
            val sb = StringBuilder()
            sb.append("=== حالة الهاتف اللحظية ===\n")
            sb.append("• الجهاز: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
            val nowFmt = SimpleDateFormat("EEEE yyyy/MM/dd hh:mm:ss a", Locale("ar")).format(Date())
            sb.append("• الوقت والتاريخ: $nowFmt (${TimeZone.getDefault().id})\n")

            // البطارية
            val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (batIntent != null) {
                val level = batIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = batIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val pct = (level * 100) / scale
                val status = batIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val plugged = batIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                val tempC = batIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
                val voltageMv = batIntent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
                val chargeStr = when (status) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> "يشحن (${when (plugged) {
                        BatteryManager.BATTERY_PLUGGED_AC -> "شاحن حائط"
                        BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "لاسلكي"
                        else -> "متصل"
                    }})"
                    BatteryManager.BATTERY_STATUS_FULL -> "ممتلئة"
                    else -> "على البطارية"
                }
                sb.append("• البطارية: $pct% | $chargeStr | الحرارة: ${tempC}°C | الجهد: ${voltageMv}mV\n")
            }

            // الذاكرة RAM
            val am = context.getSystemService(ActivityManager::class.java)
            if (am != null) {
                val mem = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mem)
                sb.append("• RAM: متاح ${FileUtils.formatFileSize(mem.availMem)} من إجمالي ${FileUtils.formatFileSize(mem.totalMem)}${if (mem.lowMemory) " [ضغط ذاكرة!]" else ""}\n")
            }

            // التخزين الداخلي
            val stat = StatFs(Environment.getDataDirectory().path)
            val totalStorage = stat.blockCountLong * stat.blockSizeLong
            val availStorage = stat.availableBlocksLong * stat.blockSizeLong
            sb.append("• التخزين الداخلي: متاح ${FileUtils.formatFileSize(availStorage)} من ${FileUtils.formatFileSize(totalStorage)}\n")

            // الشبكة
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val net = cm?.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            val netStr = when {
                caps == null -> "غير متصل"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi متصل"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "بيانات الهاتف (Cellular)"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "متصل"
            }
            val vpn = if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) " + VPN" else ""
            val downMbps = caps?.linkDownstreamBandwidthKbps?.let { it / 1000 } ?: 0
            sb.append("• الشبكة: $netStr$vpn${if (downMbps > 0) " (~${downMbps} Mbps)" else ""}\n")

            // الشاشة والسطوع
            val pm = context.getSystemService(PowerManager::class.java)
            val km = context.getSystemService(KeyguardManager::class.java)
            val screenOn = pm?.isInteractive == true
            val locked = km?.isKeyguardLocked == true
            val brightness = runCatching {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            }.getOrDefault(-1)
            sb.append("• الشاشة: ${if (screenOn) "مضاءة" else "مطفأة"} | ${if (locked) "مقفلة" else "مفتوحة"}${if (brightness >= 0) " | السطوع: ${(brightness * 100) / 255}%" else ""}\n")

            // الصوت
            val audio = context.getSystemService(AudioManager::class.java)
            if (audio != null) {
                val ringer = when (audio.ringerMode) {
                    AudioManager.RINGER_MODE_SILENT -> "صامت"
                    AudioManager.RINGER_MODE_VIBRATE -> "اهتزاز"
                    else -> "عادي"
                }
                val medVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val medMax = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                sb.append("• الصوت: الوضع $ringer | الوسائط ${(medVol * 100) / medMax}%\n")
            }

            // مدة التشغيل
            val upMin = SystemClock.elapsedRealtime() / 60_000L
            sb.append("• مدة تشغيل الهاتف منذ آخر إقلاع: ${upMin / 60} س ${upMin % 60} د")

            true to sb.toString()
        } catch (e: Exception) {
            false to "تعذر قراءة حالة الهاتف: ${e.message}"
        }
    }

    /**
     * ضبط منبه أو مؤقت أو إضافة حدث إلى التقويم
     */
    fun launchAlarmOrCalendar(
        actionType: String,
        title: String,
        hour: Int? = null,
        minute: Int? = null,
        timerSeconds: Int? = null,
        beginTimeMs: Long? = null,
        durationMinutes: Int = 60,
        description: String = ""
    ): Pair<Boolean, String> {
        return try {
            when (actionType.lowercase(Locale.US).trim()) {
                "alarm" -> {
                    val h = (hour ?: 8).coerceIn(0, 23)
                    val m = (minute ?: 0).coerceIn(0, 59)
                    val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, h)
                        putExtra(AlarmClock.EXTRA_MINUTES, m)
                        putExtra(AlarmClock.EXTRA_MESSAGE, title.ifBlank { "منبه من Monolith BOT" })
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true to "تم إرسال أمر ضبط المنبه الساعة ${"%02d:%02d".format(h, m)} ($title)."
                }

                "timer" -> {
                    val sec = (timerSeconds ?: 60).coerceIn(1, 86_400)
                    val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, sec)
                        putExtra(AlarmClock.EXTRA_MESSAGE, title.ifBlank { "مؤقت من Monolith BOT" })
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true to "تم ضبط مؤقت لمدة $sec ثانية ($title)."
                }

                "calendar" -> {
                    val startMs = beginTimeMs ?: (System.currentTimeMillis() + 3_600_000L)
                    val endMs = startMs + durationMinutes.coerceIn(5, 1440) * 60_000L
                    val intent = Intent(Intent.ACTION_INSERT).apply {
                        data = CalendarContract.Events.CONTENT_URI
                        putExtra(CalendarContract.Events.TITLE, title.ifBlank { "موعد جديد" })
                        putExtra(CalendarContract.Events.DESCRIPTION, description)
                        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
                        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true to "تم فتح شاشة إضافة الحدث إلى التقويم: $title."
                }

                else -> false to "النوع غير مدعوم ($actionType). استخدم: alarm | timer | calendar."
            }
        } catch (e: Exception) {
            false to "تعذر تنفيذ الأمر ($actionType): ${e.message}"
        }
    }

    /**
     * إرسال إشعار فوري مخصص للمستخدم
     */
    fun sendLocalNotification(title: String, body: String): Pair<Boolean, String> {
        return try {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                context,
                (System.currentTimeMillis() % 10000).toInt(),
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(context, BotApplication.CHANNEL_PROACTIVE)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title.ifBlank { "Monolith BOT" })
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify((System.currentTimeMillis() % 1_000_000L).toInt() + 7000, notif)
            true to "تم إرسال الإشعار بنجاح: $title"
        } catch (e: Exception) {
            false to "فشل إرسال الإشعار: ${e.message}"
        }
    }

    /**
     * البحث الشامل داخل سجل جميع المحادثات السابقة
     */
    suspend fun searchChatHistory(query: String, botId: String = "", limit: Int = 20): Pair<Boolean, String> {
        if (query.isBlank()) return false to "كلمة البحث فارغة."
        val matches = database.chatMessageDao().searchAcrossChats(query.trim(), botId.trim(), limit.coerceIn(1, 40))
        if (matches.isEmpty()) return true to "لا توجد رسائل سابقة مطابقة لـ \"$query\"."
        val formatted = matches.joinToString("\n\n") { m ->
            val roleAr = if (m.role == "user") "المستخدم" else "المساعد"
            "[${FileUtils.formatDateTime(m.timestampMs)} • $roleAr • بوت: ${m.botId}]\n${m.text.take(450)}"
        }
        return true to "نتائج البحث (${matches.size}):\n\n$formatted"
    }
}
