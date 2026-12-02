package com.openai.alarmcompanion.platform.context

import android.app.Application
import android.os.SystemClock
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Real registry/pipeline/reducer with fake Android registration; no physical output. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = Application::class)
class ContextWatchRecoveryTest {
    private val context get() = ContextSensingTestFixtures.context
    private val prefs get() = context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
    private lateinit var backend: RecordingSensingBackend

    @Before fun setUp() {
        ContextSensingTestFixtures.reset();ContextSensingTestFixtures.grantActivityPermission()
        backend=RecordingSensingBackend();ContextSensorRegistry.backendFactory={backend}
        ContextSensingTestFixtures.optedIn()
    }
    @After fun tearDown(){ContextSensingTestFixtures.reset();ContextSensingTestFixtures.restoreClock()}
    private fun arm():String=ContextSensingTestFixtures.seedPlan().also{ContextSensorRegistry.reconcile(context)}
    private fun watch():String=arm().also{
        ContextSensingTestFixtures.advanceClock(ActivitySensingPolicy.BURST_MS+1)
        ContextSensorRegistry.expireVerification(context)
        assertEquals(ActivitySensingPolicy.WATCH_INTERVAL_MS,prefs.getLong("raw_interval",0))
    }
    private fun sample(activity:ContextActivity,confidence:Int=90,elapsed:Long=SystemClock.elapsedRealtime()) {
        ContextActivityPipeline.accept(context,ContextSensorRegistry.registrationGeneration(context),
            listOf(MotionObservation(elapsed,activity,confidence)))
    }

    @Test fun bootstrapExpiryLeavesWatchAvailableWithoutContinuingFastSampling() {
        val id=watch()
        repeat(20){ContextSensorRegistry.reconcile(context)}
        assertEquals(listOf(15_000L,120_000L),backend.requestedIntervals)
        assertEquals(180_000L,prefs.getLong("budget_used",0))
        assertEquals(ContextState.ELIGIBLE,ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
    }
    @Test fun walkingAfterBootstrapQualifiesWithoutAnyWalkingTransition() {
        val id=watch();ContextSensingTestFixtures.advanceClock(60_000)
        sample(ContextActivity.WALKING)
        assertEquals(15_000L,prefs.getLong("raw_interval",0))
        assertEquals(360_000L,prefs.getLong("budget_used",0))
        val deadline=prefs.getLong("verify_until",0)
        ContextSensingTestFixtures.advanceClock(30_000);sample(ContextActivity.WALKING)
        assertEquals(deadline,prefs.getLong("verify_until",0))
        ContextSensingTestFixtures.advanceClock(30_000);sample(ContextActivity.WALKING)
        val store=ConditionalRuntime.store(context)
        assertTrue(store.get(id)!!.consumed)
        assertEquals("SKIPPED",store.dispatch(id)!!.status)
        assertEquals(1,store.pendingReports().count{it.kind=="trigger"})
        assertEquals(0L,prefs.getLong("raw_interval",0))
        sample(ContextActivity.WALKING)
        assertEquals(1,store.pendingReports().count{it.kind=="trigger"})
    }
    @Test fun stationaryWatchDoesNotSpendMoreFastBudgetOrRotateHealthyRegistrations() {
        val id=watch();val generation=ContextSensorRegistry.registrationGeneration(context)
        repeat(15){ContextSensingTestFixtures.advanceClock(120_000);sample(ContextActivity.STILL,100)}
        assertEquals(generation,ContextSensorRegistry.registrationGeneration(context))
        assertEquals(0L,prefs.getLong("watchdog_restarts",0))
        assertEquals(180_000L,prefs.getLong("budget_used",0))
        assertEquals(1,backend.requestedIntervals.count{it==15_000L})
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
    }
    @Test fun noCallbacksCausesOneBoundedListenerRestartAndRejectsOldGeneration() {
        val id=watch();val old=ContextSensorRegistry.registrationGeneration(context)
        ContextSensingTestFixtures.advanceClock(ActivitySensingPolicy.WATCHDOG_MS)
        ContextSensorRegistry.reconcile(context)
        assertEquals(old+1,ContextSensorRegistry.registrationGeneration(context))
        assertEquals(1L,prefs.getLong("watchdog_restarts",0))
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
        repeat(20){ContextSensorRegistry.reconcile(context)}
        assertEquals(old+1,ContextSensorRegistry.registrationGeneration(context))
        ContextActivityPipeline.accept(context,old,listOf(MotionObservation(SystemClock.elapsedRealtime(),ContextActivity.WALKING,90)))
        assertEquals("wrong_generation",ContextDiagnostics.snapshot(context,id).getString("last_rejection"))
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
        assertEquals(180_000L,prefs.getLong("budget_used",0))
    }
    @Test fun processRestartAfterExpiryRestoresWatchWithoutInventingAnEnterOrBurst() {
        val id=watch();val old=ContextSensorRegistry.registrationGeneration(context)
        prefs.edit().putString("fingerprint","previous-process").commit();ContextSensorRegistry.reconcile(context)
        assertTrue(ContextSensorRegistry.registrationGeneration(context)>old)
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
        assertEquals(180_000L,prefs.getLong("budget_used",0))
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
    }
    @Test fun budgetExhaustionKeepsCheapWatchButCannotStartAnotherFastBurst() {
        val id=watch()
        prefs.edit().putLong("budget_used",600_000).putLong("budget_start",SystemClock.elapsedRealtime()).commit()
        ContextSensingTestFixtures.advanceClock(60_000);sample(ContextActivity.WALKING)
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
        assertEquals(600_000L,prefs.getLong("budget_used",0))
        assertTrue(prefs.getLong("bootstrap_retry",0)>SystemClock.elapsedRealtime())
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
    }
    @Test fun staleAndFutureRawSamplesCannotRestartVerificationOrPoisonLatestObservation() {
        val id=watch();ContextSensingTestFixtures.advanceClock(60_000)
        sample(ContextActivity.WALKING,90,SystemClock.elapsedRealtime()-180_001)
        sample(ContextActivity.WALKING,90,SystemClock.elapsedRealtime()+60_000)
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
        assertEquals(180_000L,prefs.getLong("budget_used",0))
        assertTrue(ContextDiagnostics.snapshot(context,id).isNull("last_activity"))
        sample(ContextActivity.STILL,100)
        assertEquals("STILL",ContextDiagnostics.snapshot(context,id).getString("last_activity"))
    }
    @Test fun staleStillIsNoRecentDataRatherThanCurrentNegativeEvidenceOrReady() {
        val id=arm();sample(ContextActivity.STILL,100)
        ContextSensingTestFixtures.advanceClock(13*60*60_000L);ContextSensorRegistry.reconcile(context)
        val snapshot=ContextDiagnostics.snapshot(context,id);val view=ContextDiagnostics.view(context,id)
        assertEquals("no_recent_data",snapshot.getString("decision"))
        assertEquals(0,snapshot.getInt("progress_seconds"));assertFalse(view.ready)
        assertEquals("Waiting for motion data",view.status)
        assertTrue(view.explanation.contains("No fresh motion data"))
        assertTrue(snapshot.getLong("watchdog_restarts")>0)
        assertFalse(snapshot.isNull("next_sensing_check_at"))
        val earlierWall=ContextSensingTestFixtures.wall()-13*60*60_000L
        ContextClock.wallSource={earlierWall}
        assertFalse(ContextDiagnostics.view(context,id).ready)
        assertTrue(ContextDiagnostics.view(context,id).lastObservation.contains("780 min"))
    }
    @Test fun staleSameGenerationRawCallbacksCannotOverwriteOrRemoveNewWatch() {
        backend.autoComplete=false
        arm();val oldSuccess=backend.rawSuccess!!;val oldFailure=backend.rawFailure!!
        backend.transitionSuccess!!();oldSuccess()
        ContextSensingTestFixtures.advanceClock(180_001);ContextSensorRegistry.expireVerification(context)
        val watchSuccess=backend.rawSuccess!!;watchSuccess()
        val removed=backend.removedRaw
        oldFailure();oldSuccess()
        assertEquals("registered",prefs.getString("raw_status",null))
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
        assertEquals(0L,prefs.getLong("retry_at",0))
        assertEquals(removed,backend.removedRaw)
    }
    @Test fun explicitRetryRefreshesTheListenerWithoutResettingItsBudget() {
        watch();val old=ContextSensorRegistry.registrationGeneration(context)
        ContextSensorRegistry.retry(context)
        assertTrue(ContextSensorRegistry.registrationGeneration(context)>old)
        assertEquals(180_000L,prefs.getLong("budget_used",0))
        assertEquals("registered",prefs.getString("raw_status",null))
        assertEquals(120_000L,prefs.getLong("raw_interval",0))
    }
    @Test fun staleSameGenerationTransitionCallbacksCannotUndoTheLatestRetry() {
        backend.autoComplete=false;arm()
        backend.rawSuccess!!()
        val oldSuccess=backend.transitionSuccess!!;val oldFailure=backend.transitionFailure!!
        oldFailure();ContextSensingTestFixtures.advanceClock(60_001);ContextSensorRegistry.reconcile(context)
        backend.transitionSuccess!!()
        val removed=backend.removedTransitions
        oldFailure();oldSuccess()
        assertEquals("registered",prefs.getString("transition_status",null))
        assertEquals(removed,backend.removedTransitions)
    }
}
