package com.openai.alarmcompanion.core

interface Clock {
    fun nowEpochMs(): Long
}

class SystemClock : Clock {
    override fun nowEpochMs(): Long = System.currentTimeMillis()
}

interface AlarmStore {
    fun getAlarm(alarmId: String): AlarmRecord?
    fun getHighestRevision(alarmId: String): Long?
    fun persistSchedule(command: ScheduleAlarmCommand, nowEpochMs: Long): SchedulePersistResult
    fun markArmed(alarmId: String, revision: Long, nowEpochMs: Long): Boolean
    fun markDeferredIfCurrent(alarmId:String,revision:Long,nowEpochMs:Long,detail:String):Boolean=false
    fun markErrorIfCurrent(
        alarmId: String,
        revision: Long,
        code: String,
        detail: String?,
        nowEpochMs: Long
    ): Boolean
    fun persistCancel(command: CancelAlarmCommand, nowEpochMs: Long): CancelPersistResult
    fun markFiredIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long): FireDecision
    fun markScheduledFireIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long, expectedAt: Long?): FireDecision =
        markFiredIfCurrent(alarmId, revision, nowEpochMs)
    fun markDailyArrivalFiredIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long, expectedAt: Long): FireDecision =
        FireDecision.REJECT_STATE
    fun dailyAlarm(alarmId: String, revision: Long): DailyAlarmCheckpoint? = null
    fun qualifyDailyArrival(alarmId: String, revision: Long, cycle: DailyCycleAlarm, qualifiedAt: Long, earlyFireAt: Long): DailyAlarmCheckpoint? = null
    fun suppressDailyAlarm(alarmId: String, revision: Long, cycle: DailyCycleAlarm) = Unit
    fun pendingDailyArrivalIds(): List<String> = emptyList()
    fun invalidatePendingDailyArrival(alarmId: String): Boolean = false
    fun markOutputStartedIfCurrent(
        alarmId: String,
        revision: Long,
        eventType: AlarmEventType,
        detail: String?,
        nowEpochMs: Long
    ): Boolean
    fun markDismissedIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long): Boolean
    fun beginSnoozeIfCurrent(pending: PendingSnooze): Boolean = false
    fun commitSnoozeIfCurrent(pending: PendingSnooze, nowEpochMs: Long): Boolean = false
    fun listPendingSnoozes(): List<PendingSnooze> = emptyList()
    fun markRearmedIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long, detail: String?): Boolean
    fun recordEventIfCurrent(
        alarmId: String,
        revision: Long,
        type: AlarmEventType,
        nowEpochMs: Long,
        detail: String?
    ): Boolean
    fun listFutureRearmCandidates(nowEpochMs: Long): List<AlarmRecord>
    /** Future canonical rows suitable for UI rendering, including deliberately deferred rows. */
    fun listVisibleFuture(nowEpochMs:Long):List<AlarmRecord> = listFutureRearmCandidates(nowEpochMs)
    /** Read-only calendar projection, including dismissed/past rows; never a rearm input. */
    fun listCalendarRange(fromEpochMs:Long,toEpochMs:Long):List<AlarmRecord> = emptyList()
    fun listRecoveryCandidates(): List<AlarmRecord>
    /** Current fired/output alarms. Used by the durable output watchdog after process death. */
    fun listActiveOutputCandidates(): List<AlarmRecord> = emptyList()
    fun markMissedIfCurrent(
        alarmId: String,
        revision: Long,
        code: String,
        detail: String?,
        nowEpochMs: Long
    ): Boolean
    fun hasRecoveryMark(alarmId: String, revision: Long, recoveryKey: String): Boolean
    fun recordRecoveryMarkIfCurrent(
        alarmId: String,
        revision: Long,
        recoveryKey: String,
        outcome: RecoveryOutcome,
        nowEpochMs: Long,
        detail: String?
    ): Boolean
    fun listEvents(alarmId: String, limit: Int = 100): List<AlarmEvent>
}

interface SystemAlarmScheduler {
    fun schedule(record: AlarmRecord): SchedulerResult
    fun cancel(alarmId: String): SchedulerResult
}

interface AlarmReadinessProvider {
    fun snapshot(): ReadinessSnapshot
}

interface BridgeReporter {
    fun reportAlarmState(record: AlarmRecord, event: AlarmEventType, detail: String? = null)
    fun reportReadiness(snapshot: ReadinessSnapshot)
}

object NoopBridgeReporter : BridgeReporter {
    override fun reportAlarmState(record: AlarmRecord, event: AlarmEventType, detail: String?) = Unit
    override fun reportReadiness(snapshot: ReadinessSnapshot) = Unit
}
