package com.openai.alarmcompanion.platform.context

import android.Manifest
import android.app.Application
import android.os.SystemClock
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import com.openai.alarmcompanion.reconcile.ConditionalProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = Application::class)
class WalkingAlarmDeliveryTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private lateinit var backend: RecordingSensingBackend
    private val scheduled = mutableListOf<ScheduleAlarmCommand>()
    private val canceled = mutableListOf<CancelAlarmCommand>()
    private val records = mutableMapOf<String, AlarmRecord>()
    private var exactReady = true
    private var rejectArming = false
    private var throwArming = false
    private var failCancel = false
    private var throwCancel = false
    private val sink = object : ContextAlarmSink {
        override fun current(alarmId: String) = records[alarmId]
        override fun exactReady() = exactReady
        override fun schedule(command: ScheduleAlarmCommand): DeviceMutationResult {
            scheduled += command
            if (throwArming) error("Injected platform failure")
            if (rejectArming) return DeviceMutationResult(DeviceMutationStatus.FAILED, command.alarmId, command.revision)
            records[command.alarmId] = AlarmRecord(command.alarmId, command.revision, command.fireAtEpochMs,
                command.displayTimezone, command.label, command.mode, AlarmState.ARMED,
                ContextSensingTestFixtures.wall(), ContextSensingTestFixtures.wall(), null, null, null, null, null, null)
            return DeviceMutationResult(DeviceMutationStatus.ARMED, command.alarmId, command.revision)
        }
        override fun cancel(command: CancelAlarmCommand): DeviceMutationResult {
            canceled += command
            if(throwCancel) error("Injected cancellation failure before native persistence")
            records[command.alarmId]?.let { records[command.alarmId] = it.copy(state=AlarmState.CANCELED,revision=command.revision) }
            if(failCancel) return DeviceMutationResult(DeviceMutationStatus.FAILED,command.alarmId,command.revision)
            return DeviceMutationResult(DeviceMutationStatus.CANCELED, command.alarmId, command.revision)
        }
    }
    @Before fun setup() {
        ContextSensingTestFixtures.reset(); ContextSensingTestFixtures.grantActivityPermission()
        backend = RecordingSensingBackend(); ContextSensorRegistry.backendFactory = { backend }
        ContextOutputRelease.testGate = ContextReleaseGate(false, true)
        ConditionalRuntime.alarmSinkFactory = { sink }; scheduled.clear(); canceled.clear(); records.clear()
        exactReady = true; rejectArming = false; throwArming = false; failCancel = false; throwCancel = false
        ContextControlWake.clear(context)
    }
    @After fun cleanup() { ContextSensingTestFixtures.reset(); ContextSensingTestFixtures.restoreClock() }

    private fun observeWalking(id: String) {
        ContextSensorRegistry.reconcile(context)
        val start = SystemClock.elapsedRealtime()
        ContextSensingTestFixtures.advanceClock(60_000)
        ContextActivityPipeline.accept(context, ContextSensorRegistry.registrationGeneration(context),
            listOf(0L, 30_000L, 60_000L).map { MotionObservation(start + it, ContextActivity.WALKING, 90) })
        assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
    }
    @Test fun liveWalkingAutomaticallyRegistersWithoutSimulationOptInOrAConditionTest() {
        val id = ContextSensingTestFixtures.seedPlan(mode = "live")
        assertFalse(ContextSensorRegistry.optedIn(context))
        ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertTrue(ContextSensorRegistry.sensingEnabled(context)); assertFalse(ContextConditionTest.active(context))
        assertEquals(1, backend.transitionRequests); assertEquals(listOf(15_000L), backend.requestedIntervals)
        assertEquals("registered", ContextDiagnostics.snapshot(context, id).getString("raw_registration"))
        assertEquals("no_recent_data", ContextDiagnostics.snapshot(context,id).getString("decision"))
        assertFalse(ContextDiagnostics.view(context,id).ready)
        assertTrue(scheduled.isEmpty())
    }
    @Test fun highWalkingDeliversThroughTheNormalAlarmSinkOnce() = verifyDelivery("high", AlarmMode.URGENT)
    @Test fun lowWalkingDeliversThroughTheNormalAlarmSinkOnce() = verifyDelivery("low", AlarmMode.GENTLE)
    @Test fun noUrgencyWalkingDeliversThroughTheNormalAlarmSinkOnce() = verifyDelivery("no_urgency", AlarmMode.VIBRATE)
    private fun verifyDelivery(delivery: String, mode: AlarmMode) {
        val id = ContextSensingTestFixtures.seedPlan(mode = "live", delivery = delivery)
        observeWalking(id)
        val command = scheduled.single()
        assertEquals(ContextIdentity.activationId(id), command.alarmId); assertEquals(mode, command.mode)
        assertTrue(command.fireAtEpochMs > ContextSensingTestFixtures.wall())
        assertEquals("ARMED", ConditionalRuntime.store(context).dispatch(id)!!.status)
        assertEquals(1, ConditionalRuntime.store(context).pendingReports().count { it.kind == "trigger" })
        ConditionalRuntime.coordinator(context).drainDispatch()
        ContextActivityPipeline.accept(context, ContextSensorRegistry.registrationGeneration(context),
            listOf(MotionObservation(SystemClock.elapsedRealtime(), ContextActivity.WALKING, 90)))
        assertEquals(1, scheduled.size)
    }
    @Test fun stationaryObservationsDoNotScheduleAnAlarm() {
        val id = ContextSensingTestFixtures.seedPlan(mode = "live")
        ContextSensorRegistry.reconcile(context); val start = SystemClock.elapsedRealtime()
        ContextSensingTestFixtures.advanceClock(90_000)
        ContextActivityPipeline.accept(context, ContextSensorRegistry.registrationGeneration(context),
            listOf(0L, 30_000L, 60_000L, 90_000L).map { MotionObservation(start + it, ContextActivity.STILL, 97) })
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed); assertTrue(scheduled.isEmpty())
    }
    @Test fun liveWalkingAfterExpiredBootstrapUsesWatchCueAndHandsOffExactlyOnceWithoutTransition() {
        val id=ContextSensingTestFixtures.seedPlan(mode="live",delivery="high")
        ContextSensorRegistry.reconcile(context)
        ContextSensingTestFixtures.advanceClock(180_001);ContextSensorRegistry.expireVerification(context)
        assertEquals(120_000L,context.getSharedPreferences(ContextSensorRegistry.PREFS,0).getLong("raw_interval",0))
        ContextSensingTestFixtures.advanceClock(60_000)
        repeat(3){index->
            if(index>0)ContextSensingTestFixtures.advanceClock(30_000)
            ContextActivityPipeline.accept(context,ContextSensorRegistry.registrationGeneration(context),
                listOf(MotionObservation(SystemClock.elapsedRealtime(),ContextActivity.WALKING,90)))
        }
        assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
        assertEquals(1,scheduled.size);assertEquals(AlarmMode.URGENT,scheduled.single().mode)
        assertEquals("ARMED",ConditionalRuntime.store(context).dispatch(id)!!.status)
        ContextSensorRegistry.reconcile(context);ConditionalRuntime.coordinator(context).drainDispatch()
        assertEquals(1,scheduled.size)
    }
    @Test fun disablingTheWalkingReleaseRejectsSamplesAndExplainsWhy() {
        val id = ContextSensingTestFixtures.seedPlan(mode = "live")
        ContextSensorRegistry.reconcile(context)
        ContextOutputRelease.testGate = ContextReleaseGate(false, false)
        ContextSensorRegistry.reconcile(context)
        ContextActivityPipeline.accept(context, ContextSensorRegistry.registrationGeneration(context),
            listOf(MotionObservation(SystemClock.elapsedRealtime(), ContextActivity.WALKING, 90)))
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed); assertTrue(scheduled.isEmpty())
        assertFalse(ContextDiagnostics.view(context, id).ready)
        assertEquals("release_disabled", ContextDiagnostics.snapshot(context, id).getString("decision"))
        assertEquals(0L, context.getSharedPreferences(ContextSensorRegistry.PREFS, 0).getLong("raw_interval", 0))
    }
    @Test fun existingSilentSimulationDoesNotBecomeAnAlarmWhenWalkingReleaseIsEnabled() {
        val id = ContextSensingTestFixtures.seedPlan(mode = "dry_run")
        ContextSensingTestFixtures.optedIn(); observeWalking(id)
        assertEquals("dry_run", ConditionalRuntime.store(context).get(id)!!.mode)
        assertEquals("SKIPPED", ConditionalRuntime.store(context).dispatch(id)!!.status)
        assertTrue(scheduled.isEmpty())
        assertTrue(ContextDiagnostics.view(context, id).explanation.contains("No alarm was scheduled"))
    }
    @Test fun permissionLossAndRestorationResumeLiveSensingWithANewGeneration() {
        val id = ContextSensingTestFixtures.seedPlan(mode = "live")
        ContextSensorRegistry.reconcile(context); val generation = ConditionalRuntime.store(context).get(id)!!.cursor.generation
        shadowOf(context).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.UNAVAILABLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertFalse(ContextDiagnostics.view(context, id).ready)
        ContextSensingTestFixtures.grantActivityPermission(); ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertTrue(ConditionalRuntime.store(context).get(id)!!.cursor.generation > generation)
        assertTrue(backend.rawRequests >= 2); assertTrue(scheduled.isEmpty())
    }
    @Test fun missingExactAccessCannotShowReadyOrClearItselfAndRestorationRearmsFreshEvidence() {
        exactReady = false
        val id = ContextSensingTestFixtures.seedPlan(mode = "live")
        repeat(3) { ContextSensorRegistry.reconcile(context) }
        val blocked = ConditionalRuntime.store(context).get(id)!!
        assertEquals(ContextState.UNAVAILABLE, blocked.cursor.state)
        assertEquals("output_unavailable", blocked.cursor.gapReason)
        assertFalse(ContextDiagnostics.view(context, id).ready)
        assertEquals("alarm_access_missing", ContextDiagnostics.snapshot(context, id).getString("decision"))
        assertFalse(blocked.consumed); assertTrue(scheduled.isEmpty()); assertEquals(0, backend.rawRequests)
        exactReady = true; ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertTrue(ConditionalRuntime.store(context).get(id)!!.cursor.generation > blocked.cursor.generation)
        assertEquals("no_recent_data",ContextDiagnostics.snapshot(context,id).getString("decision"))
        assertFalse(ContextDiagnostics.view(context,id).ready)
        observeWalking(id); assertEquals(1, scheduled.size)
        assertEquals("Alarm scheduled", ContextDiagnostics.view(context, id).status)
    }
    @Test fun failedArmingRetainsBoundedWakeAndCanRecoverWithoutMoreSensorEvidence() {
        rejectArming = true
        val id = ContextSensingTestFixtures.seedPlan(mode = "live")
        observeWalking(id)
        val store = ConditionalRuntime.store(context)
        assertEquals("PENDING", store.dispatch(id)!!.status)
        assertTrue(scheduled.isNotEmpty()); assertTrue(records.isEmpty())
        repeat(2) {
            val wake = context.getSharedPreferences("context_control_wake", 0).getLong("scheduled_at", 0)
            assertTrue(wake > ContextSensingTestFixtures.wall())
            assertTrue(wake <= store.dispatch(id)!!.qualifiedAt + 120_000)
            ContextSensingTestFixtures.advanceClock(wake - ContextSensingTestFixtures.wall())
            ContextControlWake.clear(context)
            ConditionalRuntime.coordinator(context).drainDispatch()
            assertEquals("PENDING", store.dispatch(id)!!.status)
        }
        rejectArming = false
        ContextSensingTestFixtures.advanceClock(10_000); ContextControlWake.clear(context)
        ConditionalRuntime.coordinator(context).drainDispatch()
        assertEquals("ARMED", store.dispatch(id)!!.status)
        assertEquals(1, scheduled.map { it.alarmId }.distinct().size)
        assertEquals(1, records.size)
        assertEquals(1, store.pendingReports().count { it.kind == "trigger" })
        val attempts = scheduled.size
        ConditionalRuntime.coordinator(context).drainDispatch()
        assertEquals(attempts, scheduled.size)
    }
    @Test fun platformExceptionLeavesRetryWakeAndDeadlineStopsAllLateOutput() {
        throwArming = true
        val id = ContextSensingTestFixtures.seedPlan(mode = "live")
        observeWalking(id)
        val store = ConditionalRuntime.store(context)
        assertEquals("PENDING", store.dispatch(id)!!.status)
        assertTrue(context.getSharedPreferences("context_control_wake", 0).getLong("scheduled_at", 0) > ContextSensingTestFixtures.wall())
        val attempts = scheduled.size
        ContextSensingTestFixtures.advanceClock(120_000); ContextControlWake.clear(context)
        throwArming = false; ConditionalRuntime.coordinator(context).drainDispatch()
        assertEquals("MISSED", store.dispatch(id)!!.status)
        assertEquals(attempts, scheduled.size); assertTrue(records.isEmpty())
        assertEquals(0L, context.getSharedPreferences("context_control_wake", 0).getLong("scheduled_at", 0))
        assertEquals("Alarm delivery missed", ContextDiagnostics.view(context, id).status)
    }
    @Test fun durableCancellationRecoversPendingAndArmedHandoffsEvenWithReleaseGateClosed() {
        for (pending in listOf(true, false)) {
            rejectArming = pending
            val id = ContextSensingTestFixtures.seedPlan(mode = "live")
            observeWalking(id)
            val store = ConditionalRuntime.store(context)
            assertEquals(if (pending) "PENDING" else "ARMED", store.dispatch(id)!!.status)
            // Crash after persisting cancellation, before calling the ordinary alarm cancel path.
            store.writableDatabase.execSQL("UPDATE plan SET canceled=1 WHERE plan_id=?", arrayOf(id))
            ContextOutputRelease.testGate = ContextReleaseGate(false, false)
            val attempts = scheduled.size
            ConditionalRuntime.coordinator(context).drainDispatch()
            assertEquals("CANCELED", store.dispatch(id)!!.status)
            assertEquals(attempts, scheduled.size)
            assertTrue(records[ContextIdentity.activationId(id)]?.state in setOf(null, AlarmState.CANCELED))
            assertEquals(if (pending) 0 else 1, canceled.count { it.alarmId == ContextIdentity.activationId(id) })
            assertTrue(store.pendingDispatch().none { it.planId == id })
            ConditionalRuntime.coordinator(context).drainDispatch()
            assertEquals(attempts, scheduled.size)
            ContextOutputRelease.testGate = ContextReleaseGate(false, true)
        }
    }
    @Test fun expiredRecordedControlWakeCannotStarveAnotherDispatchRetry() {
        val prefs = context.getSharedPreferences("context_control_wake", 0)
        prefs.edit().putLong("scheduled_at", ContextSensingTestFixtures.wall() - 1).commit()
        val next = ContextSensingTestFixtures.wall() + 10_000
        ContextControlWake.schedule(context, next)
        assertEquals(next, prefs.getLong("scheduled_at", 0))
    }
    private fun replayCanceledDesired(id:String) {
        val p=ConditionalRuntime.store(context).get(id)!!
        val row=JSONObject().put("plan_id",id).put("desired_revision",if(p.canceled)p.revision else p.revision+1).put("definition_hash",p.hash)
            .put("grant_id",p.grantId).put("device_id",p.deviceId).put("definition_json",p.definitionJson)
            .put("canceled",true).put("consumed",true)
        val desired=ConditionalProtocol.desired(JSONObject().put("version","1").put("plans",JSONArray().put(row))
            .put("places",JSONArray()).toString()).plans.single()
        ConditionalRuntime.coordinator(context).apply(desired)
    }
    @Test fun cancellationReplayAndPersistBeforeReceiptCrashCannotInflateNativeRevision() {
        val id=ContextSensingTestFixtures.seedPlan(mode="live"); observeWalking(id)
        val activation=ContextIdentity.activationId(id)
        val before=records.getValue(activation)
        // Native cancel was persisted; process died before dispatch was marked canceled.
        records[activation]=before.copy(state=AlarmState.CANCELED,revision=before.revision+1)
        replayCanceledDesired(id)
        assertEquals(before.revision+1,canceled.single().revision)
        assertEquals("CANCELED",ConditionalRuntime.store(context).dispatch(id)!!.status)
        repeat(3){replayCanceledDesired(id);ConditionalRuntime.coordinator(context).drainDispatch()}
        assertEquals(1,canceled.size)
        assertEquals(before.revision+1,records.getValue(activation).revision)
        assertEquals(1,scheduled.size)
    }
    @Test fun cancellationFailureRetriesUntilNativeSuppressionAndNeverSchedulesAgain() {
        val id=ContextSensingTestFixtures.seedPlan(mode="live"); observeWalking(id)
        val activation=ContextIdentity.activationId(id)
        throwCancel=true; replayCanceledDesired(id)
        assertEquals("ARMED",ConditionalRuntime.store(context).dispatch(id)!!.status)
        assertEquals(AlarmState.ARMED,records.getValue(activation).state)
        assertTrue(ConditionalRuntime.store(context).pendingDispatch().any{it.planId==id})
        assertTrue(context.getSharedPreferences("context_control_wake",0).getLong("scheduled_at",0)>ContextSensingTestFixtures.wall())
        throwCancel=false; failCancel=true
        ConditionalRuntime.coordinator(context).drainDispatch()
        // A failed platform removal is safe only after durable native suppression is independently visible.
        assertEquals(AlarmState.CANCELED,records.getValue(activation).state)
        assertEquals("CANCELED",ConditionalRuntime.store(context).dispatch(id)!!.status)
        assertEquals(canceled[0].revision,canceled[1].revision)
        repeat(2){replayCanceledDesired(id);ConditionalRuntime.coordinator(context).drainDispatch()}
        assertEquals(2,canceled.size);assertEquals(1,scheduled.size)
    }
}
