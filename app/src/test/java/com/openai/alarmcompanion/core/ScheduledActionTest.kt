package com.openai.alarmcompanion.core

import org.junit.Assert.*
import org.junit.Test

class ScheduledActionTest {
    private val start = 1_800_000_000_000L

    @Test fun duePauseDispatchesExactlyOnceAndNeverHasAPlayOrToggleFallback() {
        val f = Fixture(start)
        f.coordinator.apply(f.desired("one", start + 1_000))
        f.clock.now = start + 1_000
        assertEquals(ScheduledActionClaimOutcome.CLAIMED, f.dispatcher.dispatch("one", 1).outcome)
        assertEquals(1, f.pause.calls)
        assertEquals(ScheduledActionState.EXECUTED, f.store.get("one")!!.state)
        assertEquals(ScheduledActionClaimOutcome.TERMINAL, f.dispatcher.dispatch("one", 1).outcome)
        assertEquals(1, f.pause.calls)
        // MediaPauseExecutor intentionally exposes only pausePlayingSessions(); no play/toggle API exists.
        assertEquals(setOf("pausePlayingSessions"), MediaPauseExecutor::class.java.declaredMethods.map { it.name }.toSet())
    }

    @Test fun cancellationRevisionIsAuthoritativeAndNeverExecutes() {
        val f=Fixture(start);f.coordinator.apply(f.desired("cancel",start+1_000));f.coordinator.apply(f.desired("cancel",start+1_000,revision=2,cancelled=true));f.clock.now=start+1_000
        assertEquals(ScheduledActionClaimOutcome.STALE,f.dispatcher.dispatch("cancel",1).outcome)
        assertEquals(0,f.pause.calls);assertEquals(ScheduledActionState.CANCELLED,f.store.get("cancel")!!.state);assertEquals(1,f.scheduler.cancelCalls)
    }

    @Test fun terminalStateSurvivesReloadAndDuplicateDelivery() {
        val f=Fixture(start);f.coordinator.apply(f.desired("durable",start+1));f.clock.now=start+1;f.dispatcher.dispatch("durable",1)
        val reloaded=ScheduledActionDispatcher(f.store,f.pause,f.clock)
        assertEquals(ScheduledActionClaimOutcome.TERMINAL,reloaded.dispatch("durable",1).outcome);assertEquals(1,f.pause.calls)
    }

    @Test fun futurePendingActionCanBeRearmedButTerminalOnesCannot() {
        val f=Fixture(start);f.coordinator.apply(f.desired("future",start+60_000));assertEquals(1,f.scheduler.scheduleCalls)
        f.coordinator.apply(f.desired("future",start+60_000));assertEquals(ScheduledActionApplyOutcome.ALREADY_CURRENT,f.store.lastApply);assertEquals(1,f.scheduler.scheduleCalls)
        assertEquals(listOf("future"),f.store.pendingForRecovery().map{it.actionId})
        f.coordinator.apply(f.desired("future",start+60_000,revision=2,cancelled=true));assertTrue(f.store.pendingForRecovery().isEmpty())
    }

    @Test fun expiredCommandFailsClosedWithoutPausing() {
        val f=Fixture(start);f.coordinator.apply(f.desired("late",start+1_000,expires=start+2_000));f.clock.now=start+2_001
        assertEquals(ScheduledActionClaimOutcome.EXPIRED,f.dispatcher.dispatch("late",1).outcome);assertEquals(0,f.pause.calls);assertEquals(ScheduledActionState.EXPIRED,f.store.get("late")!!.state)
    }

    @Test fun missingPermissionIsDurableFailure() {
        val f=Fixture(start);f.pause.result=MediaPauseResult.PermissionMissing;f.coordinator.apply(f.desired("permission",start+1));f.clock.now=start+1;f.dispatcher.dispatch("permission",1)
        assertEquals(ScheduledActionState.FAILED,f.store.get("permission")!!.state);assertEquals("media_control_permission_missing",f.store.get("permission")!!.resultCode)
    }

    @Test fun noPlayingSessionsIsHarmlessExecutedNoTarget() {
        val f=Fixture(start);f.pause.result=MediaPauseResult.NoPlayingSessions;f.coordinator.apply(f.desired("empty",start+1));f.clock.now=start+1;f.dispatcher.dispatch("empty",1)
        assertEquals(ScheduledActionState.EXECUTED,f.store.get("empty")!!.state);assertEquals("no_playing_sessions",f.store.get("empty")!!.resultCode)
    }

    private class Fixture(start:Long){
        val clock=MutableClock(start);val store=MemoryActionStore();val scheduler=MemoryActionScheduler();val pause=FakePause()
        val coordinator=ScheduledActionCoordinator(store,scheduler,clock);val dispatcher=ScheduledActionDispatcher(store,pause,clock)
        fun desired(id:String,at:Long,expires:Long=at+15*60_000,revision:Long=1,cancelled:Boolean=false)=DesiredScheduledAction(id,revision,ScheduledActionType.PAUSE_MEDIA,at,expires,cancelled)
    }
}

private class MutableClock(var now:Long):Clock{override fun nowEpochMs()=now}
private class FakePause:MediaPauseExecutor{var calls=0;var result:MediaPauseResult=MediaPauseResult.Paused(1);override fun pausePlayingSessions():MediaPauseResult{calls++;return result}}
private class MemoryActionScheduler:ScheduledActionScheduler{var scheduleCalls=0;var cancelCalls=0;override fun schedule(record:ScheduledActionRecord)=ScheduledActionScheduleResult(true).also{scheduleCalls++};override fun cancel(actionId:String)=ScheduledActionScheduleResult(true).also{cancelCalls++}}
private class MemoryActionStore:ScheduledActionStore{
    private val rows=linkedMapOf<String,ScheduledActionRecord>();var lastApply=ScheduledActionApplyOutcome.APPLIED
    override fun get(actionId:String)=rows[actionId]
    override fun applyDesired(d:DesiredScheduledAction,now:Long):ScheduledActionApplyResult{
        val old=rows[d.actionId]
        val outcome=when{old!=null&&old.revision>d.revision->ScheduledActionApplyOutcome.STALE;old!=null&&old.revision==d.revision->ScheduledActionApplyOutcome.ALREADY_CURRENT;else->ScheduledActionApplyOutcome.APPLIED}
        if(outcome==ScheduledActionApplyOutcome.APPLIED)rows[d.actionId]=ScheduledActionRecord(d.actionId,d.revision,d.type,d.executeAtEpochMs,d.expiresAtEpochMs,if(d.cancelled)ScheduledActionState.CANCELLED else ScheduledActionState.PENDING,old?.createdAtEpochMs?:now,now)
        lastApply=outcome;return ScheduledActionApplyResult(outcome,rows[d.actionId])
    }
    override fun claim(id:String,revision:Long,now:Long):ScheduledActionClaimResult{
        val r=rows[id]?:return ScheduledActionClaimResult(ScheduledActionClaimOutcome.MISSING)
        if(r.revision!=revision)return ScheduledActionClaimResult(ScheduledActionClaimOutcome.STALE,r)
        if(r.state !in setOf(ScheduledActionState.PENDING,ScheduledActionState.EXECUTING))return ScheduledActionClaimResult(ScheduledActionClaimOutcome.TERMINAL,r)
        if(now>r.expiresAtEpochMs){rows[id]=r.copy(state=ScheduledActionState.EXPIRED,resultCode="expired",updatedAtEpochMs=now);return ScheduledActionClaimResult(ScheduledActionClaimOutcome.EXPIRED,rows[id])}
        if(now<r.executeAtEpochMs)return ScheduledActionClaimResult(ScheduledActionClaimOutcome.NOT_DUE,r)
        rows[id]=r.copy(state=ScheduledActionState.EXECUTING,updatedAtEpochMs=now);return ScheduledActionClaimResult(ScheduledActionClaimOutcome.CLAIMED,rows[id])
    }
    override fun markTerminal(id:String,revision:Long,state:ScheduledActionState,resultCode:String,resultDetail:String?,now:Long):Boolean{val r=rows[id]?:return false;if(r.revision!=revision||r.state!=ScheduledActionState.EXECUTING)return false;rows[id]=r.copy(state=state,resultCode=resultCode,resultDetail=resultDetail,updatedAtEpochMs=now);return true}
    override fun markScheduled(actionId:String,revision:Long,nowEpochMs:Long):Boolean{val r=rows[actionId]?:return false;rows[actionId]=r.copy(resultCode="scheduled",updatedAtEpochMs=nowEpochMs);return true}
    override fun markScheduleFailure(actionId:String,revision:Long,code:String,detail:String?,nowEpochMs:Long)=true
    override fun markReported(actionId:String,revision:Long,state:ScheduledActionState,nowEpochMs:Long)=true
    override fun pendingForRecovery()=rows.values.filter{it.state in setOf(ScheduledActionState.PENDING,ScheduledActionState.EXECUTING)}
    override fun unreportedReportable()=rows.values.filter{(it.state==ScheduledActionState.PENDING&&it.resultCode=="scheduled")||it.state in setOf(ScheduledActionState.EXECUTED,ScheduledActionState.CANCELLED,ScheduledActionState.FAILED,ScheduledActionState.EXPIRED)}
    override fun list(limit:Int)=rows.values.take(limit)
}
