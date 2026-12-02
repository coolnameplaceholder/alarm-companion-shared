package com.openai.alarmcompanion.platform

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.AudioAttributes
import android.net.Uri
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.ui.ScheduledActionsActivity

object ScheduledActionIntentFactory {
    const val EXTRA_ACTION_ID = "scheduled_action_id"
    const val EXTRA_REVISION = "scheduled_action_revision"
    private const val SCHEME = "alarm-companion-action"

    private fun requestCode(id: String) = id.hashCode() xor 0x50415553

    fun execute(context: Context, id: String, revision: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        requestCode(id),
        Intent(context, ScheduledActionReceiver::class.java).apply {
            action = ScheduledActionReceiver.ACTION_EXECUTE
            data = Uri.parse("$SCHEME://execute/${Uri.encode(id)}")
            putExtra(EXTRA_ACTION_ID, id)
            putExtra(EXTRA_REVISION, revision)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    fun existing(context: Context, id: String): PendingIntent? = PendingIntent.getBroadcast(
        context,
        requestCode(id),
        Intent(context, ScheduledActionReceiver::class.java).apply {
            action = ScheduledActionReceiver.ACTION_EXECUTE
            data = Uri.parse("$SCHEME://execute/${Uri.encode(id)}")
        },
        PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
    )

    fun show(context: Context, id: String): PendingIntent = PendingIntent.getActivity(
        context,
        requestCode(id) xor 0x5110,
        Intent(context, ScheduledActionsActivity::class.java).apply {
            action = ScheduledActionsActivity.ACTION_SHOW
            data = Uri.parse("$SCHEME://show/${Uri.encode(id)}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

class AndroidScheduledActionScheduler(private val context: Context) : ScheduledActionScheduler {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    override fun schedule(record: ScheduledActionRecord): ScheduledActionScheduleResult = try {
        if (android.os.Build.VERSION.SDK_INT >= 31 && !alarmManager.canScheduleExactAlarms()) {
            ScheduledActionScheduleResult(false, "exact_alarm_unavailable", "AlarmManager.canScheduleExactAlarms() returned false")
        } else {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(record.executeAtEpochMs, ScheduledActionIntentFactory.show(context, record.actionId)),
                ScheduledActionIntentFactory.execute(context, record.actionId, record.revision)
            )
            ScheduledActionScheduleResult(true)
        }
    } catch (e: SecurityException) {
        ScheduledActionScheduleResult(false, "action_schedule_security_exception", e.message)
    } catch (e: RuntimeException) {
        ScheduledActionScheduleResult(false, "action_schedule_exception", e.message)
    }

    override fun cancel(actionId: String): ScheduledActionScheduleResult = try {
        ScheduledActionIntentFactory.existing(context, actionId)?.let(alarmManager::cancel)
        ScheduledActionScheduleResult(true)
    } catch (e: RuntimeException) {
        ScheduledActionScheduleResult(false, "action_cancel_exception", e.message)
    }
}

/** Grants MediaSessionManager access only; it intentionally observes no notifications. */
class MediaControlAccessService : NotificationListenerService()

internal interface PausableMediaSession {
    val packageName: String
    val isPlaying: Boolean
    val isOrdinaryMedia: Boolean
    fun pause()
}

internal object GlobalPausePolicy {
    fun pausePlaying(sessions: List<PausableMediaSession>, ownPackage: String): MediaPauseResult {
        val targets = sessions.filter { it.packageName != ownPackage && it.isPlaying && it.isOrdinaryMedia }
        if (targets.isEmpty()) return MediaPauseResult.NoPlayingSessions
        var paused = 0
        val failures = mutableListOf<String>()
        targets.forEach { session ->
            try { session.pause(); paused++ } catch (e: RuntimeException) { failures += "${session.packageName}:${e::class.java.simpleName}" }
        }
        return if (failures.isEmpty()) MediaPauseResult.Paused(paused)
        else MediaPauseResult.Failed("media_pause_partial_failure", "paused=$paused; failed=${failures.joinToString(",")}")
    }
}

class AndroidMediaPauseExecutor(private val context: Context) : MediaPauseExecutor {
    override fun pausePlayingSessions(): MediaPauseResult {
        if (!hasNotificationListenerAccess(context)) return MediaPauseResult.PermissionMissing
        return try {
            val component = ComponentName(context, MediaControlAccessService::class.java)
            val manager = context.getSystemService(MediaSessionManager::class.java)
            val sessions = manager.getActiveSessions(component).map(::AndroidPausableSession)
            GlobalPausePolicy.pausePlaying(sessions, context.packageName)
        } catch (_: SecurityException) {
            MediaPauseResult.PermissionMissing
        } catch (e: RuntimeException) {
            MediaPauseResult.Failed("media_session_query_failed", e.message)
        }
    }

    private class AndroidPausableSession(private val controller: MediaController) : PausableMediaSession {
        override val packageName: String get() = controller.packageName
        override val isPlaying: Boolean get() = controller.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
        override val isOrdinaryMedia: Boolean get() = controller.playbackInfo?.audioAttributes?.usage in setOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME
        )
        override fun pause() = controller.transportControls.pause()
    }

    companion object {
        fun hasNotificationListenerAccess(context: Context): Boolean {
            val component = ComponentName(context, MediaControlAccessService::class.java)
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            return enabled.split(':').mapNotNull(ComponentName::unflattenFromString).any { it == component }
        }
    }
}
