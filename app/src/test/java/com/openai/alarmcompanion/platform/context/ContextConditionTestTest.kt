package com.openai.alarmcompanion.platform.context

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.os.SystemClock
import com.openai.alarmcompanion.core.context.ContextActivity
import com.openai.alarmcompanion.core.context.ContextEvidence
import com.openai.alarmcompanion.core.context.EvidenceKind
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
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
class ContextConditionTestTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private var hapticCalls = 0
    private var stateAtPulse: String? = null
    private lateinit var planId: String
    private lateinit var originalHaptic: ConditionTestHaptic

    @Before fun setUp() {
        ContextSensingTestFixtures.reset()
        ContextSensingTestFixtures.grantActivityPermission()
        ContextSensorRegistry.backendFactory = { RecordingSensingBackend() }
        hapticCalls = 0; stateAtPulse = null
        originalHaptic = ContextConditionTest.haptic
        planId = ContextSensingTestFixtures.seedPlan(delivery = "high")
        ContextConditionTest.haptic = ConditionTestHaptic {
            hapticCalls++
            stateAtPulse = ContextConditionTest.session(context, planId)?.optString("state")
        }
    }

    @After fun tearDown() {
        ContextConditionTest.haptic = originalHaptic
        ContextSensingTestFixtures.reset()
        ContextSensingTestFixtures.restoreClock()
    }

    @Test fun explicitStartCreatesWaitingSessionWithoutConsumingOriginalPlan() {
        assertTrue(ContextConditionTest.start(context, planId))
        val row = ConditionalRuntime.store(context).get(planId)!!
        assertEquals("waiting", ContextConditionTest.session(context, planId)!!.optString("state"))
        assertTrue(ContextConditionTest.isWaiting(context, planId))
        assertFalse(row.consumed)
        assertEquals(0, hapticCalls)
        assertTrue(ConditionalRuntime.store(context).pendingDispatch().isEmpty())
    }

    @Test fun missingPermissionPreventsStartingTheLocalConditionTest() {
        shadowOf(context).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        assertFalse(ContextConditionTest.start(context, planId))
        assertNull(ContextConditionTest.session(context, planId))
        assertEquals(0, hapticCalls)
    }

    @Test fun explicitTestGetsFullBudgetedCoverageEvenNearTheEndOfAnExistingBurst() {
        ContextSensingTestFixtures.optedIn()
        ContextSensorRegistry.reconcile(context)
        ContextSensingTestFixtures.advanceClock(170_000L)
        assertTrue(ContextConditionTest.start(context, planId))
        val prefs = context.getSharedPreferences(ContextSensorRegistry.PREFS, 0)
        assertTrue(prefs.getLong("verify_until", 0) >= SystemClock.elapsedRealtime() + ContextConditionTest.DURATION_MS)
        assertEquals(350_000L, prefs.getLong("budget_used", 0))
        ContextSensingTestFixtures.advanceClock(11_000L)
        ContextSensorRegistry.reconcile(context)
        assertTrue(ContextConditionTest.isWaiting(context, planId))
        assertEquals(15_000L, prefs.getLong("raw_interval", 0))
    }

    @Test fun pipelineKeepsActiveTestProgressInsteadOfReducingEmptyOrdinaryEvidence() {
        assertTrue(ContextConditionTest.start(context, planId))
        val started = SystemClock.elapsedRealtime()
        ContextSensingTestFixtures.advanceClock(30_000L)
        ContextActivityPipeline.accept(context, ContextSensorRegistry.registrationGeneration(context),
            listOf(0L, 15_000L, 30_000L).map { MotionObservation(started + it, ContextActivity.WALKING, 90) })
        assertEquals(30, ContextDiagnostics.snapshot(context, planId).getInt("progress_seconds"))
        assertEquals("walking_longer", ContextDiagnostics.snapshot(context, planId).getString("decision"))
        assertTrue(ContextDiagnostics.view(context, planId).explanation.contains("30 seconds"))
        assertEquals(0, hapticCalls)
        assertFalse(ConditionalRuntime.store(context).get(planId)!!.consumed)
    }

    @Test fun oldExpiryCannotStopTheNewerBudgetedTestBurst() {
        ContextSensingTestFixtures.optedIn();ContextSensorRegistry.reconcile(context)
        val prefs=context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
        val oldDeadline=prefs.getLong("verify_until",0)
        ContextSensingTestFixtures.advanceClock(170_000L)
        assertTrue(ContextConditionTest.start(context,planId))
        val newDeadline=prefs.getLong("verify_until",0)
        ContextSensingTestFixtures.advanceClock(11_000L)
        assertFalse(ContextSensorRegistry.expireVerification(context,oldDeadline))
        assertFalse(ContextSensorRegistry.expireVerification(context))
        assertEquals(newDeadline,prefs.getLong("verify_until",0))
        assertEquals(15_000L,prefs.getLong("raw_interval",0))
    }

    @Test fun expiryPreservesItsOwnObservationsAndDoesNotStartAnotherBurst() {
        ContextSensingTestFixtures.optedIn()
        assertTrue(ContextConditionTest.start(context,planId))
        val start=SystemClock.elapsedRealtime()
        ContextSensingTestFixtures.advanceClock(30_000L)
        ContextActivityPipeline.accept(context,ContextSensorRegistry.registrationGeneration(context),
            listOf(0L,15_000L,30_000L).map{MotionObservation(start+it,ContextActivity.WALKING,85,
                confidences=mapOf(ContextActivity.WALKING to 85,ContextActivity.STILL to 5))})
        ContextSensingTestFixtures.advanceClock(151_000L)
        ContextSensorRegistry.reconcile(context)
        val saved=ContextDiagnostics.snapshot(context,planId).getJSONObject("condition_test")
        assertEquals("expired",saved.getString("state"))
        assertEquals(3L,saved.getLong("raw_received"))
        assertEquals(30,saved.getInt("progress_seconds"))
        assertEquals("walking_longer",saved.getString("decision"))
        assertEquals(85,saved.getJSONArray("observations").getJSONObject(2).getInt("walking"))
        assertTrue(ConditionalRuntime.store(context).evidence(ContextConditionTest.evidenceKey(context,planId)).isEmpty())
        val prefs=context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
        assertEquals(180_000L,prefs.getLong("budget_used",0))
        assertTrue(prefs.getLong("verify_until",0)<=SystemClock.elapsedRealtime())
        assertTrue(ContextDiagnostics.view(context,planId).testOutcome!!.contains("3 activity observations"))
        assertEquals(0,hapticCalls)
        ContextSensingTestFixtures.advanceClock(60_000L);ContextSensorRegistry.reconcile(context)
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
        assertEquals(180_000L,prefs.getLong("budget_used",0))
    }

    @Test fun noCallbacksRemainDistinctFromStationaryCallbacksAndHistoryIsBounded() {
        assertTrue(ContextConditionTest.start(context,planId))
        ContextSensingTestFixtures.advanceClock(181_000L);ContextSensorRegistry.reconcile(context)
        assertEquals(0L,ContextDiagnostics.snapshot(context,planId).getJSONObject("condition_test").getLong("raw_received"))
        assertTrue(ContextDiagnostics.view(context,planId).testOutcome!!.contains("no activity observations"))
        assertTrue(ContextConditionTest.start(context,planId))
        repeat(10){
            ContextSensingTestFixtures.advanceClock(1_000L)
            ContextActivityPipeline.accept(context,ContextSensorRegistry.registrationGeneration(context),
                listOf(MotionObservation(SystemClock.elapsedRealtime(),ContextActivity.STILL,100)))
        }
        ContextConditionTest.cancel(context,planId)
        val result=ContextDiagnostics.snapshot(context,planId).getJSONObject("condition_test")
        assertEquals(10L,result.getLong("raw_received"));assertEquals(8,result.getJSONArray("observations").length())
        assertEquals("negative_evidence",result.getString("decision"))
        assertFalse(result.toString().contains("private note"))
        assertEquals(0,hapticCalls)
    }

    @Test fun insufficientBudgetRefusesAnActiveTestAndNeverFabricatesFullCoverage() {
        ContextSensorRegistry.reconcile(context)
        val p=context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
        p.edit().putString("budget_boot",ContextSensorRegistry.boot(context)).putLong("budget_used",600_000L)
            .putLong("budget_start",SystemClock.elapsedRealtime()).putLong("verify_until",0).commit()
        assertFalse(ContextConditionTest.start(context,planId))
        assertFalse(ContextConditionTest.isWaiting(context,planId))
        assertEquals("gap",ContextDiagnostics.snapshot(context,planId).getJSONObject("condition_test").getString("decision"))
        assertEquals(600_000L,p.getLong("budget_used",0))
        assertEquals(0,hapticCalls)
    }

    @Test fun cancelingTestPreservesAlreadyPaidCoverageForOtherWaitingPlans() {
        ContextSensingTestFixtures.optedIn()
        val other=ContextSensingTestFixtures.seedPlan()
        ContextSensorRegistry.reconcile(context)
        assertTrue(ContextConditionTest.start(context,planId))
        val p=context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
        val until=p.getLong("verify_until",0)
        ContextSensingTestFixtures.advanceClock(20_000L)
        ContextConditionTest.cancel(context,planId)
        assertEquals(until,p.getLong("verify_until",0))
        assertEquals(15_000L,p.getLong("raw_interval",0))
        assertEquals(com.openai.alarmcompanion.core.context.ContextState.ELIGIBLE,ConditionalRuntime.store(context).get(other)!!.cursor.state)
        assertEquals(0,hapticCalls)
    }

    @Test fun processRecoveryDoesNotReuseOldForegroundServiceRunningStatus() {
        val p=context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
        p.edit().putString("verification_service","running").putString("service_process","dead-process").commit()
        assertTrue(ContextConditionTest.start(context,planId))
        assertEquals("off",ContextDiagnostics.snapshot(context,planId).getJSONObject("condition_test").getString("service"))
        ConditionTestDiagnostics.service(context,"failed")
        ContextConditionTest.cancel(context,planId)
        assertEquals("failed",ContextDiagnostics.snapshot(context,planId).getJSONObject("condition_test").getString("service"))
        assertTrue(ContextDiagnostics.view(context,planId).testOutcome!!.contains("did not allow"))
    }

    @Test fun overdueForegroundServiceTimerLeavesANewerBurstRegistered() {
        ContextSensingTestFixtures.optedIn();ContextSensorRegistry.reconcile(context)
        val controller=org.robolectric.Robolectric.buildService(ContextVerificationService::class.java).create()
        val service=controller.get()
        try {
            service.onStartCommand(null,0,1)
            ContextSensingTestFixtures.advanceClock(170_000L)
            assertTrue(ContextConditionTest.start(context,planId))
            val p=context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
            val extended=p.getLong("verify_until",0)
            // Run the OLD timer before a new service-start callback has been delivered.
            ContextSensingTestFixtures.advanceClock(11_000L)
            assertEquals(extended,p.getLong("verify_until",0))
            assertEquals(15_000L,p.getLong("raw_interval",0))
            assertEquals("running",ContextDiagnostics.snapshot(context,planId).getJSONObject("condition_test").getString("service"))
        } finally {controller.destroy()}
    }

    @Test fun qualifyingTestClaimsOncePulsesOnceAndNeverDispatchesOriginalAlarm() {
        assertTrue(ContextConditionTest.start(context, planId))
        val store = ConditionalRuntime.store(context)
        val session = ContextConditionTest.session(context, planId)!!
        val startElapsed = session.getLong("started")
        val startWall = session.getLong("started_at")
        // Advance the virtual clock so these are post-start observations, not fabricated future data.
        ContextSensingTestFixtures.advanceClock(62_000L)
        val received = SystemClock.elapsedRealtime()
        val original = store.get(planId)!!
        val samples = listOf(1_000L, 31_000L, 61_000L).map { offset ->
            val elapsed = startElapsed + offset
            ContextEvidence(EvidenceKind.ACTIVITY, "gms_raw", original.cursor.generation, original.cursor.bootId,
                elapsed, received, startWall + offset, original.hash, "stage-1", activity = ContextActivity.WALKING, confidence = 90)
        }

        ContextConditionTest.acceptBatch(context, planId, samples)
        assertEquals("succeeded", ContextConditionTest.session(context, planId)!!.optString("state"))
        assertEquals("succeeded", stateAtPulse)
        assertEquals(1, hapticCalls)
        assertFalse(store.get(planId)!!.consumed)
        assertTrue(store.pendingDispatch().isEmpty())
        assertEquals(0, store.readableDatabase.rawQuery("SELECT COUNT(*) FROM receipt WHERE plan_id=?", arrayOf(planId)).use { it.moveToFirst(); it.getInt(0) })

        ContextConditionTest.acceptBatch(context, planId, samples)
        assertEquals(1, hapticCalls)
        assertTrue(store.pendingDispatch().isEmpty())
    }

    @Test fun propertyDepartureLocationObservationsQualifyInTheFrozenTestEvidenceStream() {
        shadowOf(context).grantPermissions(
            Manifest.permission.ACTIVITY_RECOGNITION,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION
        )
        val propertyId = "home-place"
        val property = org.json.JSONObject()
            .put("place_id", propertyId).put("revision", 1).put("category", "home")
            .put("center", org.json.JSONObject().put("latitude", 37.0).put("longitude", -122.0))
            .put("radius_m", 100).put("confirmation_radius_m", 100).put("outer_margin_m", 30)
        val condition = org.json.JSONObject().put("kind", "property_departure_vehicle")
            .put("property", propertyId).put("property_revision", 1).put("travel_role", "driver_or_passenger")
        planId = ContextSensingTestFixtures.seedPlan(
            conditionKind = "property_departure_vehicle", condition = condition, place = property
        )
        assertTrue(ContextConditionTest.start(context, planId))
        val row = ConditionalRuntime.store(context).get(planId)!!
        val stage = "stage-1"

        fun observe(latitude: Double) {
            val elapsed = SystemClock.elapsedRealtime()
            val location = Location("test").apply {
                this.latitude = latitude
                longitude = -122.0
                accuracy = 5f
                time = ContextSensingTestFixtures.wall()
                elapsedRealtimeNanos = elapsed * 1_000_000L
            }
            ContextConfirmationService.observe(context, location)
        }

        fun vehicleObservation() {
            val elapsed = SystemClock.elapsedRealtime()
            val now = ContextSensingTestFixtures.wall()
            ContextConditionTest.acceptBatch(context, planId, listOf(ContextEvidence(
                EvidenceKind.ACTIVITY, "gms_raw", row.cursor.generation, row.cursor.bootId,
                elapsed, elapsed, now, row.hash, stage, activity = ContextActivity.IN_VEHICLE, confidence = 95
            )))
        }

        // Stable inside evidence, followed by a stable >500 m departure and 150 seconds of vehicle travel.
        observe(37.0)
        repeat(2) { ContextSensingTestFixtures.advanceClock(20_000L); observe(37.0) }
        ContextSensingTestFixtures.advanceClock(20_000L)
        observe(37.01)
        repeat(3) { index ->
            ContextSensingTestFixtures.advanceClock(30_000L)
            observe(37.01)
            if (index == 2) {
                val testEvidence = ConditionalRuntime.store(context).evidence(ContextConditionTest.evidenceKey(context, planId))
                assertEquals(7, testEvidence.count { it.kind == EvidenceKind.PLACE })
                assertEquals(2, testEvidence.count { it.activity == ContextActivity.IN_VEHICLE })
            }
            vehicleObservation()
            if (index < 2) assertEquals("waiting", ContextConditionTest.session(context, planId)!!.optString("state"))
        }

        assertEquals("succeeded", ContextConditionTest.session(context, planId)!!.optString("state"))
        assertEquals(1, hapticCalls)
        assertFalse(ConditionalRuntime.store(context).get(planId)!!.consumed)
        assertTrue(ConditionalRuntime.store(context).pendingDispatch().isEmpty())
    }

    @Test fun incompleteWalkingEvidenceIsSilentAndCreatesNoAlarmDispatch() {
        assertTrue(ContextConditionTest.start(context, planId))
        val session = ContextConditionTest.session(context, planId)!!
        val startElapsed = session.getLong("started")
        val startWall = session.getLong("started_at")
        ContextSensingTestFixtures.advanceClock(20_000L)
        val received = SystemClock.elapsedRealtime()
        val original = ConditionalRuntime.store(context).get(planId)!!
        val samples = listOf(1_000L, 9_000L, 17_000L).map { offset ->
            ContextEvidence(EvidenceKind.ACTIVITY, "gms_raw", original.cursor.generation, original.cursor.bootId,
                startElapsed + offset, received, startWall + offset, original.hash, "stage-1", activity = ContextActivity.STILL, confidence = 95)
        }
        ContextConditionTest.acceptBatch(context, planId, samples)
        assertEquals(0, hapticCalls)
        assertTrue(ConditionalRuntime.store(context).pendingDispatch().isEmpty())
        assertFalse(ConditionalRuntime.store(context).get(planId)!!.consumed)
    }

    @Test fun expiredAndCanceledSessionsCannotPulse() {
        assertTrue(ContextConditionTest.start(context, planId))
        val store = ConditionalRuntime.store(context)
        ContextSensingTestFixtures.advanceClock(ContextConditionTest.DURATION_MS + 1)
        ContextConditionTest.expire(context)
        assertEquals("expired", ContextConditionTest.session(context, planId)!!.optString("state"))
        assertEquals(0, hapticCalls)

        assertTrue(ContextConditionTest.start(context, planId))
        ContextConditionTest.cancel(context, planId)
        assertEquals("canceled", ContextConditionTest.session(context, planId)!!.optString("state"))
        assertEquals(0, hapticCalls)
        assertTrue(store.pendingDispatch().isEmpty())
    }

    @Test fun wrongGenerationEvidenceIsRejectedWithoutChangingTestOrPulsing() {
        assertTrue(ContextConditionTest.start(context, planId))
        val row = ConditionalRuntime.store(context).get(planId)!!
        val elapsed = SystemClock.elapsedRealtime()
        val evidence = ContextEvidence(EvidenceKind.ACTIVITY, "gms_raw", row.cursor.generation - 1, row.cursor.bootId,
            elapsed, elapsed, ContextSensingTestFixtures.wall(), row.hash, "stage-1", activity = ContextActivity.WALKING, confidence = 90)
        ContextConditionTest.acceptBatch(context, planId, listOf(evidence))
        assertEquals("waiting", ContextConditionTest.session(context, planId)!!.optString("state"))
        assertEquals(0, hapticCalls)
        assertEquals(1L, ContextDiagnostics.snapshot(context, planId).optLong("evidence_rejected"))
    }

    @Test fun manualTestOnNoUrgencyPlanHasNoAlarmOutputPath() {
        ContextSensingTestFixtures.reset()
        ContextSensingTestFixtures.grantActivityPermission()
        ContextSensorRegistry.backendFactory = { RecordingSensingBackend() }
        planId = ContextSensingTestFixtures.seedPlan(delivery = "no_urgency")
        assertTrue(ContextConditionTest.start(context, planId))
        assertTrue(ConditionalRuntime.store(context).pendingDispatch().isEmpty())
        assertEquals(0, hapticCalls)
        assertFalse(ConditionalRuntime.store(context).get(planId)!!.consumed)
    }
}
