package com.openai.alarmcompanion.platform

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import com.openai.alarmcompanion.R
import com.openai.alarmcompanion.ui.MainActivity
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** Capacity alerts are driven by fresh service evidence and use dedicated phone channels. */
object CapacityGuard {
    private const val MINUTE = 60_000L
    private const val FIRST_ALERT_HOUR = 9
    internal const val WARNING = "capacity_warning_v1"
    internal const val CRITICAL = "capacity_critical_v1"
    internal const val LOW = "capacity_low_v1"
    private enum class Tier(val rank: Int, val channel: String, val channelName: String, val title: String, val icon: Int) {
        VIBRATE(1, WARNING, "Cloudflare warnings", "Alarm sync capacity warning", R.drawable.ic_alarm),
        LOW_ALARM(2, LOW, "Low urgency Cloudflare alarms", "Alarm sync capacity · Low urgency", R.drawable.ic_priority_classic_1),
        HIGH_ALARM(3, CRITICAL, "High urgency Cloudflare alarms", "Alarm sync capacity · High urgency", R.drawable.ic_priority_classic_3)
    }
    private const val ALERT_ID = 0x514100
    private fun prefs(c:Context) = c.createDeviceProtectedStorageContext().getSharedPreferences("capacity_watch_v1",Context.MODE_PRIVATE)
    private fun day(t:Long) = Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).toLocalDate()
    /** Remove the prior version's local timeout, keeping confirmed quota alerts and their daily deduplication. */
    @Synchronized fun retireConnectivityTimer(c: Context) {
        val settings = prefs(c)
        if (!settings.contains("enabled")) return
        val legacyIntent = Intent().setClassName(c, "com.openai.alarmcompanion.platform.CapacityGuardReceiver")
        val timer = PendingIntent.getBroadcast(c, ALERT_ID, legacyIntent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
        if (timer != null) {
            c.getSystemService(AlarmManager::class.java).cancel(timer)
            timer.cancel()
        }
        val notifications = c.getSystemService(NotificationManager::class.java)
        val edit = settings.edit()
        for (active in notifications.activeNotifications) {
            if (active.tag != null) continue
            val extras = active.notification.extras
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val projected = active.id == ALERT_ID + 1 && extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ==
                "The last usage forecast put lockout near this time. The phone has received no newer confirmation."
            val connectionWarning = active.id == ALERT_ID &&
                (title == "Alarm sync check overdue" || title == "Cloudflare usage readings delayed")
            if (connectionWarning || projected) notifications.cancel(active.id)
            if (projected && settings.getInt("rank", 0) == 2 &&
                settings.getString("alert_day", null) == day(active.postTime).toString()) edit.putInt("rank", 1)
        }
        for (key in listOf("enabled", "deadline", "projected", "lost_notified", "stale_notified")) edit.remove(key)
        edit.commit()
    }

    fun channels(c:Context) {
        val notifications=c.getSystemService(NotificationManager::class.java)
        val audio = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build()
        for (tier in Tier.entries) {
            val channel = NotificationChannel(tier.channel, tier.channelName, NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = if (tier == Tier.LOW_ALARM) longArrayOf(0, 160)
                    else longArrayOf(0, 400, 180, 400, 180, 600)
                val sound = when (tier) {
                    Tier.VIBRATE -> null
                    Tier.LOW_ALARM -> Uri.parse("android.resource://${c.packageName}/raw/capacity_low_chime")
                    Tier.HIGH_ALARM -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                }
                setSound(sound, audio)
            }
            notifications.createNotificationChannel(channel)
        }
    }
    private fun notify(c:Context,tier:Tier,body:String,untilMidnightMs:Long):Boolean {
        val m=c.getSystemService(NotificationManager::class.java)
        channels(c)
        val channel=tier.channel
        if(!m.areNotificationsEnabled() || m.getNotificationChannel(channel)?.importance==NotificationManager.IMPORTANCE_NONE)return false
        val open=PendingIntent.getActivity(c,ALERT_ID,Intent(c,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alert=Notification.Builder(c,channel).setSmallIcon(tier.icon).setContentTitle(tier.title)
            .setContentText(body).setStyle(Notification.BigTextStyle().bigText(body)).setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true)
            .setTimeoutAfter(untilMidnightMs).build()
        m.notify(ALERT_ID + if(tier == Tier.VIBRATE) 0 else 1,alert)
        return true
    }
    private fun quotaAlert(c: Context, now: Long, tier: Tier, body: String, observedAt: Long = now) {
        val zone = ZoneId.systemDefault()
        val localNow = Instant.ofEpochMilli(now).atZone(zone)
        val localObservation = Instant.ofEpochMilli(observedAt).atZone(zone)
        // Check both clocks so a delayed overnight sample cannot ring the phone after quiet hours.
        if (localNow.hour < FIRST_ALERT_HOUR || localObservation.hour < FIRST_ALERT_HOUR) return
        val settings = prefs(c)
        val today = day(now).toString()
        val rank = tier.rank
        if (settings.getString("alert_day", "") == today && settings.getInt("rank", 0) >= rank) return
        val midnight = localNow.toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        if (notify(c, tier, body, midnight - now)) {
            settings.edit().putString("alert_day", today).putInt("rank", rank).commit()
        }
    }

    @Synchronized fun observe(c: Context, value: String, now: Long = System.currentTimeMillis()) {
        when (value) {
            "stale", "rollover" -> return
            "blocked-known" -> {
                prefs(c).edit().putString("alert_day", day(now).toString()).putInt("rank", Tier.HIGH_ALARM.rank).commit()
                return
            }
            "blocked" -> {
                quotaAlert(c, now, Tier.HIGH_ALARM, "Cloudflare confirmed its daily database limit. New or changed reminders may fail to sync until midnight UTC.")
                return
            }
        }
        val fields = value.split(',')
        if (fields.size != 6 || fields[1] != day(now).toString() || fields[2] !in setOf("reads", "writes")) return
        val sampledAt = fields[5].toLongOrNull() ?: return
        if (sampledAt !in (now - 46 * MINUTE)..(now + MINUTE)) return
        val percent = fields[3].toIntOrNull()?.takeIf { it >= 0 } ?: return
        val minutesLeft = fields[4].toLongOrNull()?.takeIf { it in 1..1440 }
        val estimate = minutesLeft?.let { " At the recent rate, about $it minutes of capacity remain." }.orEmpty()
        val tier = when (fields[0]) {
            "warning" -> Tier.VIBRATE
            "low" -> Tier.LOW_ALARM
            "high" -> Tier.HIGH_ALARM
            // Previous Worker versions send one critical level for both usage and forecasts.
            "critical" -> if (percent in 30..49 && (minutesLeft == null || minutesLeft > 60))
                Tier.LOW_ALARM else Tier.HIGH_ALARM
            else -> return
        }
        quotaAlert(c, now, tier,
            "Cloudflare estimates that $percent% of today's database ${fields[2]} have been used.$estimate", observedAt = sampledAt)
    }
}
