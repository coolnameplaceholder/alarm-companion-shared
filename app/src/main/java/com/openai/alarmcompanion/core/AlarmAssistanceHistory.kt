package com.openai.alarmcompanion.core

/** Presentation evidence only. No alarm delivery or urgency decisions depend on this. */
object AlarmAssistanceHistory {
    private val scheduledTime = Regex("(?:^|; )scheduled_fire_at_epoch_ms=(\\d+)")

    fun scheduleDetail(command: ScheduleAlarmCommand, previous: AlarmRecord?, events: List<AlarmEvent>): String {
        val priorEvents = events.filter { it.revision == previous?.revision }
        val knownCanonicalTime = priorEvents.firstNotNullOfOrNull { event ->
            if (event.type == AlarmEventType.PERSISTED) scheduledTime.find(event.detail.orEmpty())?.groupValues?.get(1)?.toLongOrNull() else null
        } ?: previous?.fireAtEpochMs?.takeUnless { priorEvents.any { event -> event.type == AlarmEventType.SNOOZED } }
        val moved = previous != null && knownCanonicalTime != null && knownCanonicalTime != command.fireAtEpochMs
        return "scheduled_fire_at_epoch_ms=${command.fireAtEpochMs}; rescheduled=$moved"
    }

    fun deferralCount(events: List<AlarmEvent>): Int = events.distinctBy { it.sequence }.count {
        it.type == AlarmEventType.SNOOZED || (it.type == AlarmEventType.PERSISTED && it.detail.orEmpty().endsWith("; rescheduled=true"))
    }
}
