package com.openai.alarmcompanion.platform

import android.app.AlarmManager
import android.content.Context
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.core.SchedulerResult
import com.openai.alarmcompanion.core.SystemAlarmScheduler

class AndroidSystemAlarmScheduler(private val context: Context) : SystemAlarmScheduler {
    private val alarmManager = context.getSystemService(AlarmManager::class.java)

    override fun schedule(record: AlarmRecord): SchedulerResult = try {
        if (android.os.Build.VERSION.SDK_INT >= 31 && !alarmManager.canScheduleExactAlarms()) {
            SchedulerResult(false, "exact_alarm_unavailable", "AlarmManager.canScheduleExactAlarms() returned false")
        } else {
            val operation = AlarmIntentFactory.firePendingIntent(context, record.alarmId, record.revision)
            val showIntent = AlarmIntentFactory.showPendingIntent(context, record.alarmId, record.revision)
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(record.fireAtEpochMs, showIntent),
                operation
            )
            SchedulerResult(true)
        }
    } catch (e: SecurityException) {
        SchedulerResult(false, "alarm_security_exception", e.message)
    } catch (e: RuntimeException) {
        SchedulerResult(false, "alarm_scheduler_exception", e.message)
    }

    override fun cancel(alarmId: String): SchedulerResult = try {
        AlarmIntentFactory.existingFirePendingIntent(context, alarmId)?.let { alarmManager.cancel(it) }
        SchedulerResult(true)
    } catch (e: RuntimeException) {
        SchedulerResult(false, "alarm_cancel_exception", e.message)
    }
}
