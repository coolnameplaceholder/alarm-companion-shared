package com.openai.alarmcompanion.core

/**
 * Makes the local state durable before touching AlarmManager. Output is deliberately not stopped
 * here: callers stop it only after this returns [SnoozeResult.Scheduled].
 */
class SnoozeEngine(
    private val store: AlarmStore,
    private val scheduler: SystemAlarmScheduler,
    private val clock: Clock
) {
    fun snooze(alarmId: String, revision: Long, minutes: Int): SnoozeResult {
        if (minutes !in MINUTES_MIN..MINUTES_MAX) return SnoozeResult.Rejected("minutes_out_of_range")
        val now = clock.nowEpochMs()
        val pending = PendingSnooze(alarmId, revision, now + minutes * 60_000L, minutes, now)
        if (!store.beginSnoozeIfCurrent(pending)) return SnoozeResult.Rejected("alarm_not_active")
        val record = store.getAlarm(alarmId)
            ?.takeIf { it.revision == revision }
            ?: return SnoozeResult.Rejected("alarm_missing_after_persist")
        val schedule = scheduler.schedule(record.copy(fireAtEpochMs = pending.fireAtEpochMs))
        if (!schedule.success) return SnoozeResult.Rejected(schedule.errorCode ?: "snooze_schedule_failed")
        if (!store.commitSnoozeIfCurrent(pending, clock.nowEpochMs())) return SnoozeResult.Rejected("snooze_commit_failed")
        val updated = store.getAlarm(alarmId)
            ?.takeIf { it.revision == revision && it.state == AlarmState.ARMED && it.fireAtEpochMs == pending.fireAtEpochMs }
            ?: return SnoozeResult.Rejected("snooze_verify_failed")
        return SnoozeResult.Scheduled(updated, pending)
    }

    /** Replays only pre-committed snoozes after process death or reboot. */
    fun recoverPending(): Int = store.listPendingSnoozes().count { pending ->
        val record = store.getAlarm(pending.alarmId)
        if (record?.revision != pending.revision) false
        else scheduler.schedule(record.copy(fireAtEpochMs = pending.fireAtEpochMs)).success &&
            store.commitSnoozeIfCurrent(pending, clock.nowEpochMs())
    }

    sealed interface SnoozeResult {
        data class Scheduled(val record: AlarmRecord, val pending: PendingSnooze) : SnoozeResult
        data class Rejected(val code: String) : SnoozeResult
    }

    companion object {
        const val MINUTES_MIN = 1
        const val MINUTES_MAX = 1_440
    }
}
