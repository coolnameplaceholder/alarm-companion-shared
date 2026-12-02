package com.openai.alarmcompanion.core

import org.junit.Assert.*
import org.junit.Test

class AlarmCoordinatorTest {
    private val now = 1_800_000_000_000L

    @Test fun newScheduleArmsExactlyOnce() {
        val fixture = Fixture(now)
        val result = fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000))
        assertEquals(DeviceMutationStatus.ARMED, result.status)
        assertEquals(1, fixture.scheduler.scheduleCalls)
        assertEquals(AlarmState.ARMED, fixture.store.getAlarm("a")!!.state)
    }

    @Test fun noneRemainsDurableButNeverArmsAndCancelsOlderPlatformIntent() {
        val fixture = Fixture(now)
        val command = fixture.command("visible-only", 1, now + 60_000, AlarmMode.NONE)
        val result = fixture.coordinator.schedule(command)
        assertEquals(DeviceMutationStatus.SUPPRESSED, result.status)
        assertEquals(0, fixture.scheduler.scheduleCalls)
        assertEquals(1, fixture.scheduler.cancelCalls)
        assertEquals(AlarmMode.NONE, fixture.store.getAlarm("visible-only")!!.mode)
        assertEquals(AlarmState.PERSISTED, fixture.store.getAlarm("visible-only")!!.state)
        assertEquals(FireDecision.REJECT_STATE,fixture.store.markFiredIfCurrent("visible-only",1,now+60_000))
    }

    @Test fun gentleAndUrgentUseTheSameExactSchedulerPath() {
        val fixture=Fixture(now)
        assertEquals(DeviceMutationStatus.ARMED,fixture.coordinator.schedule(fixture.command("gentle",1,now+60_000,AlarmMode.GENTLE)).status)
        assertEquals(DeviceMutationStatus.ARMED,fixture.coordinator.schedule(fixture.command("urgent",1,now+120_000,AlarmMode.URGENT)).status)
        assertEquals(2,fixture.scheduler.scheduleCalls)
        assertEquals(AlarmState.ARMED,fixture.store.getAlarm("gentle")!!.state)
        assertEquals(AlarmState.ARMED,fixture.store.getAlarm("urgent")!!.state)
    }

    @Test fun duplicateArmedRevisionDoesNotReschedule() {
        val fixture = Fixture(now)
        val cmd = fixture.command("a", 1, now + 60_000)
        assertEquals(DeviceMutationStatus.ARMED, fixture.coordinator.schedule(cmd).status)
        assertEquals(DeviceMutationStatus.ALREADY_ARMED, fixture.coordinator.schedule(cmd).status)
        assertEquals(1, fixture.scheduler.scheduleCalls)
    }

    @Test fun upgradeDeferralCancelsExistingFarFutureExactRegistration(){
        val fixture=Fixture(now);val command=fixture.command("far",1,now+365L*86_400_000)
        assertEquals(DeviceMutationStatus.ARMED,fixture.coordinator.schedule(command).status)
        assertEquals(DeviceMutationStatus.DEFERRED,fixture.coordinator.defer(command).status)
        assertEquals(AlarmState.DEFERRED,fixture.store.getAlarm("far")!!.state)
        assertEquals(1,fixture.scheduler.cancelCalls)
    }

    @Test fun newerRevisionReplacesAndOlderRevisionBecomesStale() {
        val fixture = Fixture(now)
        assertEquals(DeviceMutationStatus.ARMED, fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000)).status)
        assertEquals(DeviceMutationStatus.ARMED, fixture.coordinator.schedule(fixture.command("a", 2, now + 120_000)).status)
        assertEquals(DeviceMutationStatus.STALE_IGNORED, fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000)).status)
        assertEquals(2, fixture.scheduler.scheduleCalls)
        assertEquals(2L, fixture.store.getAlarm("a")!!.revision)
    }

    @Test fun exactAlarmUnavailableFailsClosed() {
        val fixture = Fixture(now, exact = false)
        val result = fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000))
        assertEquals(DeviceMutationStatus.FAILED, result.status)
        assertEquals("exact_alarm_unavailable", result.errorCode)
        assertEquals(0, fixture.scheduler.scheduleCalls)
        assertEquals(AlarmState.ERROR, fixture.store.getAlarm("a")!!.state)
    }

    @Test fun schedulerFailureIsDurablyRecorded() {
        val fixture = Fixture(now)
        fixture.scheduler.failSchedule = true
        val result = fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000))
        assertEquals(DeviceMutationStatus.FAILED, result.status)
        assertEquals(AlarmState.ERROR, fixture.store.getAlarm("a")!!.state)
    }

    @Test fun cancelRequiresHigherRevisionAndSuppressesOldFire() {
        val fixture = Fixture(now)
        fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000))
        val canceled = fixture.coordinator.cancel(CancelAlarmCommand("a", 2, "cancel-1"))
        assertEquals(DeviceMutationStatus.CANCELED, canceled.status)
        assertEquals(1, fixture.scheduler.cancelCalls)
        assertEquals(FireDecision.REJECT_STALE, fixture.store.markFiredIfCurrent("a", 1, now + 60_000))
    }

    @Test fun newerRemoteRevisionSupersedesLocallySnoozedOccurrence() {
        val fixture = Fixture(now)
        fixture.coordinator.schedule(fixture.command("snoozed", 1, now + 60_000))
        assertEquals(FireDecision.ALLOW, fixture.store.markFiredIfCurrent("snoozed", 1, now + 60_000))
        fixture.store.recordEventIfCurrent("snoozed", 1, AlarmEventType.SNOOZED, now + 60_001,
            "minutes=10; fire_at_epoch_ms=${now + 660_000}; snooze_count=1")
        assertEquals(DeviceMutationStatus.ARMED,
            fixture.coordinator.schedule(fixture.command("snoozed", 2, now + 900_000)).status)
        assertEquals(FireDecision.REJECT_STALE, fixture.store.markFiredIfCurrent("snoozed", 1, now + 660_000))
        assertEquals(2L, fixture.store.getAlarm("snoozed")!!.revision)
        assertEquals(now + 900_000, fixture.store.getAlarm("snoozed")!!.fireAtEpochMs)
    }

    @Test fun sameRevisionDifferentPayloadConflicts() {
        val fixture = Fixture(now)
        fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000))
        val changed = fixture.command("a", 1, now + 90_000)
        assertEquals(DeviceMutationStatus.CONFLICT, fixture.coordinator.schedule(changed).status)
    }

    @Test fun reportingFailureCannotPreventScheduleOrArmedCommit() {
        val fixture = Fixture(now, reporter = ThrowingReporter)
        val result = fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000))
        assertEquals(DeviceMutationStatus.ARMED, result.status)
        assertEquals(1, fixture.scheduler.scheduleCalls)
        assertEquals(AlarmState.ARMED, fixture.store.getAlarm("a")!!.state)
    }

    @Test fun reportingFailureCannotPreventLocalCancellation() {
        val fixture = Fixture(now, reporter = ThrowingReporter)
        assertEquals(DeviceMutationStatus.ARMED, fixture.coordinator.schedule(fixture.command("a", 1, now + 60_000)).status)
        val result = fixture.coordinator.cancel(CancelAlarmCommand("a", 2, "cancel-2"))
        assertEquals(DeviceMutationStatus.CANCELED, result.status)
        assertEquals(1, fixture.scheduler.cancelCalls)
        assertEquals(AlarmState.CANCELED, fixture.store.getAlarm("a")!!.state)
    }

    private class Fixture(start: Long, exact: Boolean = true, reporter: BridgeReporter = NoopBridgeReporter) {
        val clock = FakeClock(start)
        val store = InMemoryStore()
        val scheduler = FakeScheduler()
        val readiness = FakeReadiness(exact)
        val coordinator = AlarmCoordinator(store, scheduler, readiness, clock, reporter)

        fun command(id: String, revision: Long, fire: Long, mode:AlarmMode=AlarmMode.LOUD) = ScheduleAlarmCommand(
            id, revision, fire, "America/New_York", "Test $id", mode, "cmd-$id-$revision"
        )
    }
}

private object ThrowingReporter : BridgeReporter {
    override fun reportAlarmState(record: AlarmRecord, event: AlarmEventType, detail: String?) {
        throw IllegalStateException("injected outbox failure")
    }

    override fun reportReadiness(snapshot: ReadinessSnapshot) {
        throw IllegalStateException("injected telemetry failure")
    }
}

private class FakeClock(private var now: Long) : Clock {
    override fun nowEpochMs(): Long = now
}

private class FakeReadiness(private val exact: Boolean) : AlarmReadinessProvider {
    override fun snapshot() = ReadinessSnapshot(exact, true, true, true, false, false)
}

private class FakeScheduler : SystemAlarmScheduler {
    var scheduleCalls = 0
    var cancelCalls = 0
    var failSchedule = false
    override fun schedule(record: AlarmRecord): SchedulerResult {
        scheduleCalls++
        return if (failSchedule) SchedulerResult(false, "fake_failure") else SchedulerResult(true)
    }
    override fun cancel(alarmId: String): SchedulerResult {
        cancelCalls++
        return SchedulerResult(true)
    }
}

private class InMemoryStore : AlarmStore {
    private val heads = mutableMapOf<String, Long>()
    private val alarms = mutableMapOf<String, AlarmRecord>()
    private val events = mutableListOf<AlarmEvent>()
    private var seq = 0L

    override fun getAlarm(alarmId: String) = alarms[alarmId]
    override fun getHighestRevision(alarmId: String) = heads[alarmId]

    override fun persistSchedule(command: ScheduleAlarmCommand, nowEpochMs: Long): SchedulePersistResult {
        val head = heads[command.alarmId]
        if (head != null && head > command.revision) return SchedulePersistResult(SchedulePersistOutcome.STALE, head, alarms[command.alarmId])
        val old = alarms[command.alarmId]
        if (head == command.revision) {
            if (old == null) return SchedulePersistResult(SchedulePersistOutcome.CONFLICT, head, null)
            val same = old.fireAtEpochMs == command.fireAtEpochMs && old.displayTimezone == command.displayTimezone && old.label == command.label && old.mode == command.mode
            if (!same) return SchedulePersistResult(SchedulePersistOutcome.CONFLICT, head, old)
            return when (old.state) {
                AlarmState.ARMED -> SchedulePersistResult(SchedulePersistOutcome.ALREADY_ARMED, head, old)
                AlarmState.FIRED, AlarmState.OUTPUT_STARTED, AlarmState.DISMISSED, AlarmState.CANCELED -> SchedulePersistResult(SchedulePersistOutcome.TERMINAL_DUPLICATE, head, old)
                else -> {
                    val updated = old.copy(state = AlarmState.PERSISTED, updatedAtEpochMs = nowEpochMs, lastErrorCode = null, lastErrorDetail = null)
                    alarms[command.alarmId] = updated
                    event(command.alarmId, command.revision, AlarmEventType.PERSISTED_RETRY, nowEpochMs)
                    SchedulePersistResult(SchedulePersistOutcome.RETRY, head, updated)
                }
            }
        }
        heads[command.alarmId] = command.revision
        val record = AlarmRecord(
            command.alarmId, command.revision, command.fireAtEpochMs, command.displayTimezone, command.label,
            command.mode, AlarmState.PERSISTED, old?.createdAtEpochMs ?: nowEpochMs, nowEpochMs,
            null, null, command.serverCommandId, null, null, null
        )
        alarms[command.alarmId] = record
        event(command.alarmId, command.revision, AlarmEventType.PERSISTED, nowEpochMs)
        return SchedulePersistResult(SchedulePersistOutcome.NEW, command.revision, record)
    }

    override fun markArmed(alarmId: String, revision: Long, nowEpochMs: Long): Boolean = mutate(alarmId, revision) {
        it.copy(state = AlarmState.ARMED, updatedAtEpochMs = nowEpochMs, lastErrorCode = null, lastErrorDetail = null)
    }.also { if (it) event(alarmId, revision, AlarmEventType.ARMED, nowEpochMs) }

    override fun markDeferredIfCurrent(alarmId:String,revision:Long,nowEpochMs:Long,detail:String):Boolean=mutate(alarmId,revision){
        it.copy(state=AlarmState.DEFERRED,updatedAtEpochMs=nowEpochMs,lastErrorCode=null,lastErrorDetail=null)
    }.also{if(it)event(alarmId,revision,AlarmEventType.PERSISTED,nowEpochMs,detail)}

    override fun markErrorIfCurrent(alarmId: String, revision: Long, code: String, detail: String?, nowEpochMs: Long): Boolean = mutate(alarmId, revision) {
        it.copy(state = AlarmState.ERROR, updatedAtEpochMs = nowEpochMs, lastErrorCode = code, lastErrorDetail = detail)
    }.also { if (it) event(alarmId, revision, AlarmEventType.ERROR, nowEpochMs) }

    override fun persistCancel(command: CancelAlarmCommand, nowEpochMs: Long): CancelPersistResult {
        val head = heads[command.alarmId]
        if (head != null && head > command.revision) return CancelPersistResult(CancelPersistOutcome.STALE, head)
        val old = alarms[command.alarmId]
        if (head == command.revision) return if (old?.state == AlarmState.CANCELED) CancelPersistResult(CancelPersistOutcome.ALREADY_CANCELED, head) else CancelPersistResult(CancelPersistOutcome.CONFLICT, head)
        heads[command.alarmId] = command.revision
        if (old != null) alarms[command.alarmId] = old.copy(revision = command.revision, state = AlarmState.CANCELED, updatedAtEpochMs = nowEpochMs)
        event(command.alarmId, command.revision, AlarmEventType.CANCELED, nowEpochMs)
        return CancelPersistResult(CancelPersistOutcome.APPLIED, command.revision)
    }

    override fun markFiredIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long): FireDecision {
        val old = alarms[alarmId]
        val policy = AlarmFirePolicy.evaluate(heads[alarmId], revision, old?.state, old?.mode)
        if (policy.decision != FireDecision.ALLOW) return policy.decision
        checkNotNull(old)
        if (policy.inferArmedFromDelivery) event(alarmId, revision, AlarmEventType.ARMED_INFERRED_FROM_FIRE, nowEpochMs)
        alarms[alarmId] = old.copy(state = AlarmState.FIRED, updatedAtEpochMs = nowEpochMs, firedAtEpochMs = nowEpochMs)
        event(alarmId, revision, AlarmEventType.FIRED, nowEpochMs)
        return FireDecision.ALLOW
    }

    override fun markOutputStartedIfCurrent(alarmId: String, revision: Long, eventType: AlarmEventType, detail: String?, nowEpochMs: Long): Boolean = mutate(alarmId, revision) {
        it.copy(state = AlarmState.OUTPUT_STARTED, updatedAtEpochMs = nowEpochMs, outputStartedAtEpochMs = it.outputStartedAtEpochMs ?: nowEpochMs)
    }

    override fun markDismissedIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long): Boolean = mutate(alarmId, revision) {
        it.copy(state = AlarmState.DISMISSED, updatedAtEpochMs = nowEpochMs, dismissedAtEpochMs = nowEpochMs)
    }

    override fun markRearmedIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long, detail: String?): Boolean = mutate(alarmId, revision) {
        it.copy(state = AlarmState.ARMED, updatedAtEpochMs = nowEpochMs)
    }

    override fun recordEventIfCurrent(alarmId: String, revision: Long, type: AlarmEventType, nowEpochMs: Long, detail: String?): Boolean {
        if (heads[alarmId] != revision) return false
        event(alarmId, revision, type, nowEpochMs, detail)
        return true
    }

    override fun listFutureRearmCandidates(nowEpochMs: Long) = alarms.values.filter {
        heads[it.alarmId] == it.revision && it.fireAtEpochMs > nowEpochMs && it.state in setOf(AlarmState.ARMED, AlarmState.PERSISTED, AlarmState.ERROR)
    }.sortedBy { it.fireAtEpochMs }

    override fun listRecoveryCandidates() = alarms.values.filter {
        heads[it.alarmId] == it.revision && it.state in setOf(AlarmState.ARMED, AlarmState.PERSISTED, AlarmState.ERROR)
    }.sortedBy { it.fireAtEpochMs }

    override fun markMissedIfCurrent(alarmId: String, revision: Long, code: String, detail: String?, nowEpochMs: Long): Boolean = mutate(alarmId, revision) {
        it.copy(state = AlarmState.ERROR, updatedAtEpochMs = nowEpochMs, lastErrorCode = code, lastErrorDetail = detail)
    }.also { if (it) event(alarmId, revision, AlarmEventType.MISSED_DURING_DEVICE_OFFLINE, nowEpochMs, detail) }

    private val recoveryMarks = mutableSetOf<Triple<String, Long, String>>()
    override fun hasRecoveryMark(alarmId: String, revision: Long, recoveryKey: String) = Triple(alarmId, revision, recoveryKey) in recoveryMarks
    override fun recordRecoveryMarkIfCurrent(alarmId: String, revision: Long, recoveryKey: String, outcome: RecoveryOutcome, nowEpochMs: Long, detail: String?): Boolean {
        if (heads[alarmId] != revision) return false
        recoveryMarks += Triple(alarmId, revision, recoveryKey)
        return true
    }

    override fun listEvents(alarmId: String, limit: Int) = events.filter { it.alarmId == alarmId }.takeLast(limit).reversed()

    private fun mutate(id: String, rev: Long, f: (AlarmRecord) -> AlarmRecord): Boolean {
        if (heads[id] != rev) return false
        val old = alarms[id] ?: return false
        if (old.revision != rev) return false
        alarms[id] = f(old)
        return true
    }

    private fun event(id: String, rev: Long, type: AlarmEventType, at: Long, detail: String? = null) {
        events += AlarmEvent(++seq, id, rev, type, at, detail)
    }
}
