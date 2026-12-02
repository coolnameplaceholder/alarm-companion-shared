package com.openai.alarmcompanion.platform

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.openai.alarmcompanion.R
import com.openai.alarmcompanion.core.AlarmRecord

class NotificationFactory(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.alarm_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.alarm_channel_description)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            manager.createNotificationChannel(channel)
        }
    }

    fun build(record: AlarmRecord, requestFullScreen: Boolean = true): Notification {
        ensureChannel()
        val showIntent = AlarmIntentFactory.showPendingIntent(context, record.alarmId, record.revision)
        val dismissIntent = AlarmIntentFactory.dismissServicePendingIntent(context, record.alarmId, record.revision)
        val snoozeIntent = AlarmIntentFactory.snoozeServicePendingIntent(context, record.alarmId, record.revision, 10)
        val canFullScreen = Build.VERSION.SDK_INT < 34 || manager.canUseFullScreenIntent()

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_alarm)
            .setContentTitle(record.label)
            .setContentText("Ringing · tap for controls")
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(showIntent)
            .setDeleteIntent(AlarmIntentFactory.restoreNotificationPendingIntent(context, record.alarmId, record.revision))
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(R.drawable.ic_alarm, "Snooze 10 min", snoozeIntent).build())
            .addAction(Notification.Action.Builder(R.drawable.ic_alarm, "Dismiss", dismissIntent).build())

        if (requestFullScreen && canFullScreen) builder.setFullScreenIntent(showIntent, true)
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "active_alarm_v1"
        fun notificationId(alarmId: String): Int = 10_000 + (alarmId.hashCode() and 0x3fffffff) % 900_000
    }
}
