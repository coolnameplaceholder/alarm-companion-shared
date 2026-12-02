package com.openai.alarmcompanion.core

/**
 * Reduces the durable event stream for presentation only. The stored alarm row
 * can briefly lag a later lifecycle acknowledgement, so user surfaces must not
 * label a definitively armed, fired, snoozed, dismissed, or canceled revision as
 * "Sync pending" merely because the row still says PERSISTED.
 */
data class LifecyclePresentation(val pending:Boolean,val snoozed:Boolean,val definitive:AlarmEventType?){
    /** NONE is intentionally durable without an AlarmManager registration. */
    fun pendingFor(mode:AlarmMode):Boolean=pending&&mode!=AlarmMode.NONE
}

object LifecyclePresentationReducer {
    private val definitive = setOf(
        AlarmEventType.ARMED, AlarmEventType.REARMED_AFTER_BOOT,
        AlarmEventType.FIRED, AlarmEventType.ARMED_INFERRED_FROM_FIRE,
        AlarmEventType.OUTPUT_STARTED, AlarmEventType.SNOOZED,
        AlarmEventType.DISMISSED, AlarmEventType.CANCELED,
        AlarmEventType.MISSED_DURING_DEVICE_OFFLINE, AlarmEventType.ERROR
    )

    fun reduce(state:AlarmState, revision:Long, events:List<AlarmEvent>):LifecyclePresentation {
        val ordered=events.asSequence().filter{it.revision==revision}.sortedByDescending{it.sequence}.toList()
        val latestDefinitive=ordered.firstOrNull{it.type in definitive}?.type
        val terminalAfterSnooze=latestDefinitive in setOf(
            AlarmEventType.DISMISSED,AlarmEventType.CANCELED,AlarmEventType.FIRED,
            AlarmEventType.OUTPUT_STARTED,AlarmEventType.MISSED_DURING_DEVICE_OFFLINE,AlarmEventType.ERROR
        )
        return LifecyclePresentation(
            pending=state==AlarmState.PERSISTED&&latestDefinitive==null,
            snoozed=ordered.any{it.type==AlarmEventType.SNOOZED}&&!terminalAfterSnooze,
            definitive=latestDefinitive
        )
    }
}
