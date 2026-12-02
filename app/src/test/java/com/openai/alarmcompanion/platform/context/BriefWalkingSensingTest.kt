package com.openai.alarmcompanion.platform.context

import android.Manifest
import android.app.Application
import android.os.SystemClock
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import java.util.UUID

internal class RecordingStepBackend(override val available: Boolean = true, override val wakeUp: Boolean? = true): StepSensorBackend {
    var starts = 0; var stops = 0; var success = true
    var callback: ((Long, Float) -> Unit)? = null
    override fun start(observation: (Long, Float) -> Unit): Boolean { starts++; callback = observation; return success }
    override fun stop() { stops++ }
    fun emit(t: Long, value: Float = 1f) = callback!!.invoke(t, value)
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = Application::class)
class BriefWalkingSensingTest {
    private val c get() = ContextSensingTestFixtures.context
    private lateinit var sensor: RecordingStepBackend
    private val scheduled = mutableListOf<ScheduleAlarmCommand>()
    private var haptics = 0
    private lateinit var oldHaptic: ConditionTestHaptic
    @Before fun setup() {
        ContextSensingTestFixtures.reset(); ContextSensingTestFixtures.grantActivityPermission()
        ContextSensorRegistry.backendFactory = { RecordingSensingBackend() }
        sensor = RecordingStepBackend(); ContextStepSensor.backendFactory = { sensor }; ContextStepSensor.serviceReady = { true }
        ContextOutputRelease.testGate = ContextReleaseGate(false, true)
        oldHaptic = ContextConditionTest.haptic; ContextConditionTest.haptic = ConditionTestHaptic { haptics++ }
        ConditionalRuntime.alarmSinkFactory = { object: ContextAlarmSink {
            override fun exactReady() = true
            override fun current(alarmId: String): AlarmRecord? = null
            override fun schedule(command: ScheduleAlarmCommand): DeviceMutationResult {
                scheduled += command; return DeviceMutationResult(DeviceMutationStatus.ARMED, command.alarmId, command.revision)
            }
            override fun cancel(command: CancelAlarmCommand) = DeviceMutationResult(DeviceMutationStatus.CANCELED, command.alarmId, command.revision)
        } }
        scheduled.clear(); haptics = 0
    }
    @After fun cleanup() { ContextConditionTest.haptic = oldHaptic; ContextSensingTestFixtures.reset(); ContextSensingTestFixtures.restoreClock() }
    private fun arm(mode: String = "live", kind: String = "walking_start"): String {
        val id = ContextSensingTestFixtures.seedPlan(mode = mode, conditionKind = kind)
        ContextSensorRegistry.reconcile(c); ContextStepSensor.reconcile(c)
        return id
    }
    private fun threeSteps() { repeat(3) { ContextSensingTestFixtures.advanceClock(700); sensor.emit(SystemClock.elapsedRealtime()) } }

    @Test fun newBriefRuleLeavesArmingAndRegistersNativeSensingWithoutLocation() {
        val id = arm()
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(c).get(id)!!.cursor.state)
        assertTrue(ContextStepSensor.wanted(c)); assertFalse(ContextSensorRegistry.needsLocation(c))
        assertEquals("registered", JSONObject(ContextStepSensor.snapshot(c)!!).getString("registration"))
        assertEquals(1, sensor.starts); assertTrue(scheduled.isEmpty())
    }
    @Test fun threeStepsReachTheRealDurableCommitAndFakeAlarmSinkOnce() {
        val id = arm(); val callback = sensor.callback!!
        threeSteps()
        assertTrue(ConditionalRuntime.store(c).get(id)!!.consumed)
        assertEquals(1, scheduled.size); assertEquals(AlarmMode.URGENT, scheduled.single().mode)
        assertEquals("ARMED", ConditionalRuntime.store(c).dispatch(id)!!.status)
        assertEquals(1, ConditionalRuntime.store(c).pendingReports().count { it.kind == "trigger" })
        callback(SystemClock.elapsedRealtime(), 1f); ConditionalRuntime.coordinator(c).drainDispatch()
        assertEquals(1, scheduled.size); assertFalse(ContextStepSensor.wanted(c)); assertTrue(sensor.stops > 0)
    }
    @Test fun stillAndUnknownCallbacksDoNotBlockActualFreshStepsOrPretendTheyAreWalking() {
        val id = arm()
        ContextActivityPipeline.accept(c, ContextSensorRegistry.registrationGeneration(c), listOf(MotionObservation(SystemClock.elapsedRealtime(), ContextActivity.UNKNOWN, 40)))
        ContextSensingTestFixtures.advanceClock(700); sensor.emit(SystemClock.elapsedRealtime())
        assertTrue(ConditionalRuntime.store(c).evidence(id).any { it.kind == EvidenceKind.STEP && it.activity == null && it.confidence == 0 })
        repeat(2) { ContextSensingTestFixtures.advanceClock(700); sensor.emit(SystemClock.elapsedRealtime()) }
        assertTrue(ConditionalRuntime.store(c).get(id)!!.consumed)
    }
    @Test fun sustainedPlansRemainSustainedAndDoNotStartAContinuousStepSubscription() {
        val id = arm(kind = "sustained_activity")
        assertFalse(ContextStepSensor.wanted(c)); assertEquals(0, sensor.starts)
        repeat(3) { ContextSensingTestFixtures.advanceClock(700); ContextStepPipeline.accept(c, ContextSensorRegistry.registrationGeneration(c), ContextSensorRegistry.boot(c), SystemClock.elapsedRealtime()) }
        assertFalse(ConditionalRuntime.store(c).get(id)!!.consumed); assertTrue(scheduled.isEmpty())
    }
    @Test fun pausedHighReminderTestVibratesOnlyAndRetainsStepProgressInEncodedHealth() {
        val id = arm(); ContextSensorRegistry.setPaused(c, id, true)
        assertTrue(ContextConditionTest.start(c, id)); ContextStepSensor.reconcile(c)
        threeSteps()
        assertEquals(1, haptics); assertTrue(scheduled.isEmpty()); assertFalse(ConditionalRuntime.store(c).get(id)!!.consumed)
        assertTrue(ContextSensorRegistry.isPaused(c, id))
        val (rows, total) = ContextDiagnostics.reports(c)
        val report = DeviceHealthEnvelope(UUID.randomUUID().toString(), ContextSensingTestFixtures.wall(), true,true,true,false,false,false,null,null,true,false,false,0,0,null,
            contextDiagnostics = rows, contextDiagnosticsTotal = total, contextFirstWalkingSupported = true, contextStepSensing = ContextStepSensor.snapshot(c))
        val encoded = HttpUrlConnectionBridgeTransport.encodeHealth(report)
        val test = JSONObject(encoded).getJSONArray("context_diagnostics").getJSONObject(0).getJSONObject("condition_test")
        assertEquals("succeeded", test.getString("state")); assertEquals(3, test.getInt("progress_steps"))
        assertEquals("first_detected", test.getString("walking_detection")); assertEquals(0, test.getInt("raw_received"))
        assertFalse(encoded.contains("private note")); assertFalse(encoded.contains("Walk when safe"))
        assertTrue(encoded.toByteArray().size < 32768)
        assertEquals(8, JSONObject(encoded).getJSONObject("context_step_sensing").length())
    }
    @Test fun silentSimulationConsumesOnceWithZeroHapticAndZeroAlarmOutput() {
        ContextSensingTestFixtures.optedIn(); val id = arm(mode = "dry_run"); threeSteps()
        assertTrue(ConditionalRuntime.store(c).get(id)!!.consumed); assertEquals(0, haptics); assertTrue(scheduled.isEmpty())
        assertEquals("SKIPPED", ConditionalRuntime.store(c).dispatch(id)!!.status)
    }
    @Test fun duplicateEventsDoNotDoubleCountAndSparseStepsCannotQualify() {
        val id = arm(); val start = SystemClock.elapsedRealtime()
        sensor.emit(start); sensor.emit(start); sensor.emit(start)
        assertEquals(1, ContextDiagnostics.snapshot(c,id).getInt("progress_steps"))
        ContextSensingTestFixtures.advanceClock(6000); sensor.emit(SystemClock.elapsedRealtime())
        ContextSensingTestFixtures.advanceClock(6000); sensor.emit(SystemClock.elapsedRealtime())
        assertFalse(ConditionalRuntime.store(c).get(id)!!.consumed); assertTrue(scheduled.isEmpty())
    }
    @Test fun delayedOutOfOrderBatchQualifiesWithoutWaitingAnotherMinute() {
        val id = arm(); val start = SystemClock.elapsedRealtime(); ContextSensingTestFixtures.advanceClock(60_000)
        listOf(start+1400,start,start+700).forEach { sensor.emit(it) }
        assertTrue(ConditionalRuntime.store(c).get(id)!!.consumed); assertEquals(1, scheduled.size)
    }
    @Test fun staleFutureInvalidAndRetiredGenerationCallbacksAreRejected() {
        val id = arm(); val old = sensor.callback!!
        ContextSensingTestFixtures.advanceClock(181_000)
        old(0,1f); old(SystemClock.elapsedRealtime()+1,1f); old(SystemClock.elapsedRealtime(),2f)
        ContextSensorRegistry.retry(c); ContextStepSensor.reconcile(c)
        old(SystemClock.elapsedRealtime(),1f)
        assertTrue(ConditionalRuntime.store(c).evidence(id).isEmpty()); assertTrue(scheduled.isEmpty())
        val diag=JSONObject(ContextStepSensor.snapshot(c)!!)
        assertEquals("wrong_generation",diag.getString("last_rejection")); assertTrue(diag.getLong("rejected_events")>=4)
    }
    @Test fun permissionRevocationRejectsAlreadyQueuedStepsAndRestorationReRegisters() {
        val id = arm(); val callback = sensor.callback!!
        shadowOf(c).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        repeat(3) { ContextSensingTestFixtures.advanceClock(700); callback(SystemClock.elapsedRealtime(),1f) }
        assertEquals(ContextState.UNAVAILABLE, ConditionalRuntime.store(c).get(id)!!.cursor.state); assertTrue(scheduled.isEmpty())
        ContextSensingTestFixtures.grantActivityPermission(); ContextSensorRegistry.reconcile(c); ContextStepSensor.reconcile(c)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(c).get(id)!!.cursor.state); assertTrue(sensor.starts>=2)
    }
    @Test fun hardwareAbsenceFailureAndNonWakeLimitAreExplainedWithoutClaimingNoWalking() {
        sensor = RecordingStepBackend(available = false, wakeUp = null); val id = arm()
        assertTrue(ContextDiagnostics.view(c,id).explanation.contains("no step detector"))
        sensor = RecordingStepBackend(wakeUp = false); sensor.success = false; ContextStepSensor.reconcile(c)
        assertTrue(ContextDiagnostics.view(c,id).explanation.contains("registration failed"))
        sensor.success = true; ContextStepSensor.reconcile(c); ConditionTestDiagnostics.service(c,"running")
        assertTrue(ContextDiagnostics.view(c,id).explanation.contains("screen is off"))
    }
    @Test fun quietHealthServiceOutlivesArBurstForNativeStepsAndStopsAfterPause() {
        val id = arm(); val controller = Robolectric.buildService(ContextVerificationService::class.java).create()
        try {
            val service = controller.get(); assertEquals(android.app.Service.START_STICKY, service.onStartCommand(null,0,1))
            ContextSensingTestFixtures.advanceClock(180_001)
            assertTrue(ContextVerificationService.running); assertTrue(ContextStepSensor.wanted(c))
            assertEquals(120_000L,c.getSharedPreferences(ContextSensorRegistry.PREFS,0).getLong("raw_interval",0))
            ContextSensorRegistry.setPaused(c,id,true); service.onStartCommand(null,0,2)
            assertFalse(ContextStepSensor.wanted(c)); assertTrue(sensor.stops>0)
            val channel=c.getSystemService(android.app.NotificationManager::class.java).getNotificationChannel("context_motion_verification")
            assertNull(channel.sound); assertFalse(channel.shouldVibrate())
        } finally { controller.destroy() }
    }
    @Test fun listenerCannotReattachAfterForegroundServiceLeaseIsLost() {
        arm(); var alive=true; ContextStepSensor.serviceReady={alive}
        ContextStepSensor.stop(c); alive=false
        val previousStarts=sensor.starts
        ContextStepSensor.reconcile(c)
        assertEquals(previousStarts,sensor.starts)
        assertEquals("off",JSONObject(ContextStepSensor.snapshot(c)!!).getString("registration"))
    }
    @Test fun processRecreationUsesNewRegistrationAndDoesNotCreditQueuedOldEvents() {
        val id=arm(); val old=sensor.callback!!; val previous=sensor.starts
        ContextStepSensor.stop(c)
        c.getSharedPreferences(ContextSensorRegistry.PREFS,0).edit().putString("fingerprint","old-process").putString("service_process","old-process").putString("verification_service","running").commit()
        ContextSensorRegistry.reconcile(c); ContextStepSensor.reconcile(c)
        old(SystemClock.elapsedRealtime(),1f)
        assertEquals(previous+1,sensor.starts); assertFalse(ConditionalRuntime.store(c).get(id)!!.consumed)
        assertEquals("wrong_generation",JSONObject(ContextStepSensor.snapshot(c)!!).getString("last_rejection"))
        assertEquals("off",JSONObject(ContextStepSensor.snapshot(c)!!).getString("service"))
    }
    @Test fun revisionUpdateRearmsFreshStepEvidenceAndQueuedOldRegistrationCannotCommit() {
        val id=arm(); sensor.emit(SystemClock.elapsedRealtime()); val oldCallback=sensor.callback!!
        val row=ConditionalRuntime.store(c).get(id)!!
        val desired=ConditionalProtocol.desired(JSONObject().put("version","1").put("places",org.json.JSONArray()).put("plans",org.json.JSONArray().put(
            JSONObject().put("plan_id",id).put("desired_revision",2).put("definition_hash","b".repeat(64)).put("grant_id",row.grantId).put("device_id",row.deviceId).put("definition_json",row.definitionJson)
        )).toString()).plans.single()
        assertTrue(ConditionalRuntime.coordinator(c).apply(desired));ContextSensorRegistry.reconcile(c);ContextStepSensor.reconcile(c)
        repeat(3) { ContextSensingTestFixtures.advanceClock(700);oldCallback(SystemClock.elapsedRealtime(),1f) }
        assertFalse(ConditionalRuntime.store(c).get(id)!!.consumed);assertTrue(ConditionalRuntime.store(c).evidence(id).isEmpty())
        threeSteps(); assertTrue(ConditionalRuntime.store(c).get(id)!!.consumed);assertEquals(1,scheduled.size)
    }
    @Test fun durableCancellationStopsTheListenerAndQueuedStepsCannotCreateAnAlarm() {
        val id=arm();val callback=sensor.callback!!
        ConditionalRuntime.store(c).writableDatabase.execSQL("UPDATE plan SET canceled=1 WHERE plan_id=?",arrayOf(id))
        ContextSensorRegistry.reconcile(c)
        repeat(3) { ContextSensingTestFixtures.advanceClock(700);callback(SystemClock.elapsedRealtime(),1f) }
        assertTrue(scheduled.isEmpty());assertFalse(ContextStepSensor.wanted(c));assertTrue(sensor.stops>0)
    }
    @Test fun rebootReRegistersAndRejectsOldBootCallbacksWithoutHistoricalCredit() {
        val id = arm(); val callback = sensor.callback!!; val oldBoot = ContextSensorRegistry.boot(c)
        android.provider.Settings.Global.putInt(c.contentResolver,android.provider.Settings.Global.BOOT_COUNT,oldBoot.toInt()+1)
        ContextSensorRegistry.reconcile(c); ContextStepSensor.reconcile(c)
        callback(SystemClock.elapsedRealtime(),1f)
        assertFalse(ConditionalRuntime.store(c).get(id)!!.consumed); assertTrue(scheduled.isEmpty())
        assertTrue(sensor.starts>=2); assertEquals(ContextSensorRegistry.boot(c),ConditionalRuntime.store(c).get(id)!!.cursor.bootId)
    }
}
