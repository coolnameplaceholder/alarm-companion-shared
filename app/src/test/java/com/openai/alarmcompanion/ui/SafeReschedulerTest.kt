package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.DeviceMutationResult
import com.openai.alarmcompanion.core.DeviceMutationStatus
import com.openai.alarmcompanion.reconcile.DesiredAlarmSnapshot
import com.openai.alarmcompanion.reconcile.RescheduleRequest
import com.openai.alarmcompanion.reconcile.MutationScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeReschedulerTest {
    private val request = RescheduleRequest("request", "alarm", "2026-10-01", "09:00", "America/New_York")
    private val desired = DesiredAlarmSnapshot("alarm", 2, 1_800_000_000_000, "America/New_York", "Test", AlarmMode.LOUD, false)

    @Test fun serverFailureDoesNotApplyOrClaimCommit() {
        var applyCalls = 0
        val subject = SafeRescheduler(CanonicalRescheduleGateway { error("offline") }, CanonicalAlarmApplier { applyCalls++; result(DeviceMutationStatus.ARMED) },now={desired.fireAtEpochMs-86_400_000})
        val outcome = subject.reschedule(request, 1) as SafeRescheduleResult.Failed
        assertFalse(outcome.serverCommitted)
        assertEquals(0, applyCalls)
    }

    @Test fun canonicalCommitWithLocalArmFailureIsNotSuccess() {
        val subject = SafeRescheduler(CanonicalRescheduleGateway { desired }, CanonicalAlarmApplier { result(DeviceMutationStatus.FAILED, "exact_alarm_unavailable") },now={desired.fireAtEpochMs-86_400_000})
        val outcome = subject.reschedule(request, 1) as SafeRescheduleResult.Failed
        assertTrue(outcome.serverCommitted)
        assertEquals("exact_alarm_unavailable", outcome.code)
        assertEquals(desired, outcome.desired)
    }

    @Test fun onlyArmedCanonicalRevisionCompletesHandshake() {
        val subject = SafeRescheduler(CanonicalRescheduleGateway { desired }, CanonicalAlarmApplier { result(DeviceMutationStatus.ARMED) },now={desired.fireAtEpochMs-86_400_000})
        assertEquals(SafeRescheduleResult.Armed(desired), subject.reschedule(request, 1))
    }

    @Test fun staleOrMismatchedCanonicalResponseIsRejectedBeforeApply() {
        var applyCalls = 0
        val stale = desired.copy(revision = 1)
        val subject = SafeRescheduler(CanonicalRescheduleGateway { stale }, CanonicalAlarmApplier { applyCalls++; result(DeviceMutationStatus.ARMED) },now={desired.fireAtEpochMs-86_400_000})
        val outcome = subject.reschedule(request, 1) as SafeRescheduleResult.Failed
        assertTrue(outcome.serverCommitted)
        assertEquals("invalid_canonical_response", outcome.code)
        assertEquals(0, applyCalls)
    }

    @Test fun followingSplitArmsNewOccurrenceThenCancelsOldOccurrence() {
        val splitDesired=desired.copy(alarmId="new-occurrence",revision=1)
        var applied="";var canceled=""
        val subject=SafeRescheduler(
            CanonicalRescheduleGateway{splitDesired},
            CanonicalAlarmApplier{applied=it.alarmId;DeviceMutationResult(DeviceMutationStatus.ARMED,it.alarmId,it.revision)},
            CanonicalAlarmCanceler{canceled=it.alarmId;DeviceMutationResult(DeviceMutationStatus.CANCELED,it.alarmId,it.revision)},now={desired.fireAtEpochMs-86_400_000}
        )
        val split=request.copy(scope=MutationScope.THIS_AND_FOLLOWING)
        assertEquals(SafeRescheduleResult.Armed(splitDesired),subject.reschedule(split,1))
        assertEquals("new-occurrence",applied)
        assertEquals("alarm",canceled)
    }

    @Test fun followingSplitCannotClaimSuccessIfOldOccurrenceCleanupFails() {
        val splitDesired=desired.copy(alarmId="new-occurrence",revision=1)
        val subject=SafeRescheduler(
            CanonicalRescheduleGateway{splitDesired},
            CanonicalAlarmApplier{DeviceMutationResult(DeviceMutationStatus.ARMED,it.alarmId,it.revision)},
            CanonicalAlarmCanceler{DeviceMutationResult(DeviceMutationStatus.FAILED,it.alarmId,it.revision,"cancel_failed")},now={desired.fireAtEpochMs-86_400_000}
        )
        val outcome=subject.reschedule(request.copy(scope=MutationScope.THIS_AND_FOLLOWING),1) as SafeRescheduleResult.Failed
        assertTrue(outcome.serverCommitted)
        assertEquals("cancel_failed",outcome.code)
    }

    @Test fun farFutureCanonicalCommitIsDeferredWithoutExactArm(){
        var armCalls=0;var deferCalls=0
        val subject=SafeRescheduler(CanonicalRescheduleGateway{desired},CanonicalAlarmApplier{armCalls++;result(DeviceMutationStatus.ARMED)},deferrer=CanonicalAlarmDeferrer{deferCalls++;result(DeviceMutationStatus.DEFERRED)},now={desired.fireAtEpochMs-31L*86_400_000})
        assertEquals(SafeRescheduleResult.Deferred(desired),subject.reschedule(request,1));assertEquals(0,armCalls);assertEquals(1,deferCalls)
    }

    @Test fun calendarOnlyMoveIsPersistedWithoutClaimingAnArmedAlarm(){
        val event=desired.copy(mode=AlarmMode.NONE)
        val subject=SafeRescheduler(CanonicalRescheduleGateway{event},CanonicalAlarmApplier{result(DeviceMutationStatus.SUPPRESSED)},now={desired.fireAtEpochMs-86_400_000})
        assertEquals(SafeRescheduleResult.CalendarOnly(event),subject.reschedule(request,1))
    }

    @Test fun suppressedAudibleReminderCannotClaimSuccess(){
        val subject=SafeRescheduler(CanonicalRescheduleGateway{desired},CanonicalAlarmApplier{result(DeviceMutationStatus.SUPPRESSED)},now={desired.fireAtEpochMs-86_400_000})
        assertTrue(subject.reschedule(request,1) is SafeRescheduleResult.Failed)
    }

    private fun result(status: DeviceMutationStatus, error: String? = null) = DeviceMutationResult(status, "alarm", 2, error)
}
