package com.openai.alarmcompanion.platform

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.openai.alarmcompanion.core.AlarmOperationIdentity
import com.openai.alarmcompanion.ui.AlarmActivity

object AlarmIntentFactory {
    const val EXTRA_ALARM_ID = "alarm_id"
    const val EXTRA_REVISION = "revision"
    const val EXTRA_EXPECTED_FIRE_AT = "expected_fire_at"

    fun firePendingIntent(context: Context, alarmId: String, revision: Long, expectedFireAt: Long? = null): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_FIRE
            data = Uri.parse(AlarmOperationIdentity.fireDataUri(alarmId))
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_REVISION, revision)
            expectedFireAt?.let { putExtra(EXTRA_EXPECTED_FIRE_AT, it) }
        }
        return PendingIntent.getBroadcast(
            context,
            AlarmOperationIdentity.requestCode(alarmId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun existingFirePendingIntent(context: Context, alarmId: String): PendingIntent? {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = AlarmReceiver.ACTION_FIRE
            data = Uri.parse(AlarmOperationIdentity.fireDataUri(alarmId))
        }
        return PendingIntent.getBroadcast(
            context,
            AlarmOperationIdentity.requestCode(alarmId),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun showIntent(context: Context, alarmId: String, revision: Long) = Intent(context, AlarmActivity::class.java).apply {
            action = AlarmActivity.ACTION_SHOW
            data = Uri.parse(AlarmOperationIdentity.showDataUri(alarmId))
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_REVISION, revision)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

    fun showPendingIntent(context: Context, alarmId: String, revision: Long): PendingIntent {
        val intent = showIntent(context, alarmId, revision)
        return PendingIntent.getActivity(
            context,
            AlarmOperationIdentity.requestCode(alarmId) xor 0x4A11,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun restoreNotificationPendingIntent(context: Context, alarmId: String, revision: Long): PendingIntent =
        PendingIntent.getService(context, AlarmOperationIdentity.requestCode(alarmId) xor 0xA17,
            Intent(context, AlarmService::class.java).apply {
                action = AlarmService.ACTION_RESTORE_NOTIFICATION
                data = Uri.parse("alarm-companion://restore-notification/${Uri.encode(alarmId)}")
                putExtra(EXTRA_ALARM_ID, alarmId)
                putExtra(EXTRA_REVISION, revision)
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun dismissServicePendingIntent(context: Context, alarmId: String, revision: Long): PendingIntent {
        val intent = Intent(context, AlarmService::class.java).apply {
            action = AlarmService.ACTION_DISMISS
            data = Uri.parse(AlarmOperationIdentity.dismissDataUri(alarmId))
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_REVISION, revision)
        }
        return PendingIntent.getService(
            context,
            AlarmOperationIdentity.requestCode(alarmId) xor 0xD15,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun snoozeServicePendingIntent(context: Context, alarmId: String, revision: Long, minutes: Int): PendingIntent {
        val intent = Intent(context, AlarmService::class.java).apply {
            action = AlarmService.ACTION_SNOOZE
            data = Uri.parse("alarm-companion://snooze/${Uri.encode(alarmId)}?minutes=$minutes")
            putExtra(EXTRA_ALARM_ID, alarmId)
            putExtra(EXTRA_REVISION, revision)
            putExtra(AlarmService.EXTRA_SNOOZE_MINUTES, minutes)
        }
        return PendingIntent.getService(
            context, AlarmOperationIdentity.requestCode(alarmId) xor 0x510,
            intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

}
