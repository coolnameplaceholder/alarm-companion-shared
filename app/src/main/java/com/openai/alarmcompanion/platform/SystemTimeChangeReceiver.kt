package com.openai.alarmcompanion.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.time.OneTimeAlarmTime
import com.openai.alarmcompanion.time.SystemClockChangeAction
import com.openai.alarmcompanion.time.SystemClockChangeKind
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater
import java.util.concurrent.Executors

/**
 * One-time alarms are stored as absolute instants. A timezone change is therefore a no-op.
 * A wall-clock correction causes future local registrations to be idempotently re-registered
 * at their already-persisted epoch milliseconds; it never recomputes from local wall time.
 */
class SystemTimeChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val kind = when (intent.action) {
            Intent.ACTION_TIME_CHANGED -> SystemClockChangeKind.WALL_CLOCK_SET
            Intent.ACTION_TIMEZONE_CHANGED -> SystemClockChangeKind.TIMEZONE_CHANGED
            else -> return
        }
        if (OneTimeAlarmTime.actionForSystemClockChange(kind) != SystemClockChangeAction.REARM_FUTURE_AT_STORED_INSTANT) {
            return
        }

        val pending = goAsync()
        EXECUTOR.execute {
            try {
                if (kind == SystemClockChangeKind.WALL_CLOCK_SET)
                    runCatching { DailyArrivalWake.invalidateAfterClockSet(context.applicationContext,ServiceLocator.store(context)) }
                RearmCoordinator(context.applicationContext).rearm(intent.action ?: "system_time_changed")
                ScheduledActionRecovery(context.applicationContext).recover()
                runCatching { com.openai.alarmcompanion.reconcile.ConditionalRuntime.recover(context.applicationContext) }
                runCatching { AlarmWidgetUpdater.requestUpdate(context.applicationContext) }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
