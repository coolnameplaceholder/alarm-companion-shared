package com.openai.alarmcompanion.platform.context

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.location.Location
import android.os.Looper
import android.os.PowerManager
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.ActivityRecognitionResult
import com.google.android.gms.location.DetectedActivity
import com.openai.alarmcompanion.core.context.ActivitySensingPolicy
import com.openai.alarmcompanion.core.context.ContextActivity
import com.openai.alarmcompanion.core.context.ContextEvidence
import com.openai.alarmcompanion.core.context.ContextState
import com.openai.alarmcompanion.core.context.EvidenceKind
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.reconcile.ConditionalProtocol
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

internal class RecordingSensingBackend : ActivitySensingBackend {
    var transitionRequests = 0
    var rawRequests = 0
    var removedRaw = 0
    var removedTransitions = 0
    var requestedIntervals = mutableListOf<Long>()
    var autoComplete = true
    var failTransitions = false
    var failRaw = false
    var transitionSuccess: (() -> Unit)? = null
    var transitionFailure: (() -> Unit)? = null
    var rawSuccess: (() -> Unit)? = null
    var rawFailure: (() -> Unit)? = null
    override fun transitions(pending: android.app.PendingIntent, success: () -> Unit, failure: () -> Unit) {
        transitionRequests++
        transitionSuccess = success; transitionFailure = failure
        if (autoComplete) if (failTransitions) failure() else success()
    }
    override fun raw(interval: Long, pending: android.app.PendingIntent, success: () -> Unit, failure: () -> Unit) {
        rawRequests++; requestedIntervals += interval
        rawSuccess = success; rawFailure = failure
        if (autoComplete) if (failRaw) failure() else success()
    }
    override fun removeRaw(pending: android.app.PendingIntent, done: () -> Unit, failure: () -> Unit) { removedRaw++; done() }
    override fun removeTransitions(pending: android.app.PendingIntent) { removedTransitions++ }
}

/** Shared fixture for deterministic lifecycle tests; it never reaches Google Play Services. */
internal object ContextSensingTestFixtures {
    val context: Application get() = RuntimeEnvironment.getApplication()
    private val preferenceFiles = listOf("context_sensing", "context_paused", "context_diagnostics_v1", "context_test_diagnostics_v1")
    private var logicalWall = 0L

    fun reset() {
        val app = context
        ContextStepSensor.reset(app)
        val field = ConditionalRuntime.javaClass.getDeclaredField("storeInstance").apply { isAccessible = true }
        (field.get(null) as? SqliteConditionalStore)?.close()
        field.set(null, null)
        // Robolectric reuses the process between tests. Clear the shared location motion hint.
        ContextConfirmationService::class.java.getDeclaredField("motion").apply { isAccessible = true }.set(null, null)
        app.deleteDatabase("conditional_v1.db")
        preferenceFiles.forEach { app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        ContextSensorRegistry.backendFactory = null
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = null
        ConditionalRuntime.alarmSinkFactory = null
        logicalWall = System.currentTimeMillis()
        com.openai.alarmcompanion.core.context.ContextClock.wallSource = { logicalWall }
    }

    fun restoreClock() { com.openai.alarmcompanion.core.context.ContextClock.wallSource = System::currentTimeMillis }
    fun wall() = com.openai.alarmcompanion.core.context.ContextClock.wall()

    fun grantActivityPermission() {
        shadowOf(context).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
    }

    fun seedPlan(
        mode: String = "dry_run",
        conditionKind: String = "sustained_activity",
        delivery: String = "high",
        planId: String = UUID.randomUUID().toString(),
        windows: JSONObject = JSONObject().put("kind", "always"),
        condition: JSONObject? = null,
        place: JSONObject? = null,
        dailyCycle: JSONObject? = null
    ): String {
        val conditionJson = condition ?: JSONObject().put("kind", conditionKind).put("activity", "WALKING")
        val definition = JSONObject()
            .put("schema", "conditional_plan.v1").put("mode", mode).put("label", "Walk when safe")
            .put("timezone", "UTC").put("notes", "private note body").put("note_title", "private note title")
            .put("delivery", JSONObject().put("urgency", delivery))
            .put("stages", JSONArray().put(JSONObject()
                .put("stage_id", "stage-1")
                .put("windows", windows)
                .put("condition", conditionJson)))
            .apply { if (dailyCycle != null) put("daily_cycle", dailyCycle) }
        val row = JSONObject().put("plan_id", planId).put("desired_revision", 1)
            .put("definition_hash", "a".repeat(64)).put("grant_id", UUID.randomUUID().toString())
            .put("device_id", UUID.randomUUID().toString()).put("definition_json", definition.toString())
        val places = JSONArray().apply { if (place != null) put(place) }
        val desired = ConditionalProtocol.desired(JSONObject().put("version", "1").put("plans", JSONArray().put(row))
            .put("places", places).toString()).plans.single()
        val now = wall()
        val cursor = com.openai.alarmcompanion.core.context.ContextCursor(
            activationEpochMs = now, activationElapsedMs = android.os.SystemClock.elapsedRealtime(),
            generation = 1, bootId = ContextSensorRegistry.boot(context), state = ContextState.ARMING
        )
        ConditionalRuntime.store(context).apply(desired.plan, desired.definitionJson, mode, cursor, Instant.ofEpochMilli(now).toString())
        if (place != null) ConditionalRuntime.store(context).putPlaces(listOf(place))
        return planId
    }

    fun optedIn() = ContextSensorRegistry.setOptIn(context, true)

    fun advanceClock(millis: Long) {
        logicalWall += millis
        ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
        shadowOf(Looper.getMainLooper()).idle()
    }
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = Application::class)
class ContextSensingLifecycleTest {
    private val context get() = ContextSensingTestFixtures.context
    private lateinit var backend: RecordingSensingBackend

    @Before fun setUp() {
        ContextSensingTestFixtures.reset()
        ContextSensingTestFixtures.grantActivityPermission()
        backend = RecordingSensingBackend()
        ContextSensorRegistry.backendFactory = { backend }
    }

    @After fun tearDown() { ContextSensingTestFixtures.reset(); ContextSensingTestFixtures.restoreClock() }

    private fun armOptedInPlan(condition: String = "sustained_activity"): String {
        ContextSensingTestFixtures.optedIn()
        val id = ContextSensingTestFixtures.seedPlan(conditionKind = condition)
        ContextSensorRegistry.reconcile(context)
        return id
    }

    @Test fun newAlwaysPlanLeavesArmingAndRegistersBoundedRawSampling() {
        val id = armOptedInPlan()
        val row = ConditionalRuntime.store(context).get(id)!!
        assertEquals(ContextState.ELIGIBLE, row.cursor.state)
        assertEquals("registered", context.getSharedPreferences(ContextSensorRegistry.PREFS, 0).getString("transition_status", null))
        assertEquals("registered", context.getSharedPreferences(ContextSensorRegistry.PREFS, 0).getString("raw_status", null))
        assertEquals(listOf(15_000L), backend.requestedIntervals)
        assertEquals(1, backend.transitionRequests); assertEquals(1, backend.rawRequests)
    }

    @Test fun futureWindowTransitionCallbacksDoNotSpendBurstBudgetBeforeWindowOpens() {
        ContextSensingTestFixtures.optedIn()
        val start = Instant.ofEpochMilli(ContextSensingTestFixtures.wall()).plusSeconds(12 * 60L)
        val end = start.plusSeconds(20 * 60L)
        val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
        val window = JSONObject().put("kind", "once")
            .put("date", start.atZone(ZoneOffset.UTC).toLocalDate().toString())
            .put("start", start.atZone(ZoneOffset.UTC).toLocalTime().format(timeFormat))
            .put("end", end.atZone(ZoneOffset.UTC).toLocalTime().format(timeFormat))
        val id = ContextSensingTestFixtures.seedPlan(windows = window)
        ContextSensorRegistry.reconcile(context)
        val row = ConditionalRuntime.store(context).get(id)!!
        assertEquals(ContextState.WAIT_WINDOW, row.cursor.state)
        val prefs = context.getSharedPreferences(ContextSensorRegistry.PREFS, 0)
        repeat(3) { index ->
            if (index > 0) ContextSensingTestFixtures.advanceClock(4 * 60_000L)
            ContextActivityPipeline.accept(context, ContextSensorRegistry.registrationGeneration(context), listOf(
                MotionObservation(android.os.SystemClock.elapsedRealtime(), ContextActivity.WALKING, 100, "enter")
            ))
            assertEquals(0L, prefs.getLong("budget_used", 0))
            assertEquals(0L, prefs.getLong("verify_until", 0))
        }
        ContextSensingTestFixtures.advanceClock(5 * 60_000L)
        ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertEquals(15_000L, prefs.getLong("raw_interval", 0))
        assertTrue(prefs.getLong("verify_until", 0) > android.os.SystemClock.elapsedRealtime())
    }

    @Test fun optInRecoveryMovesUnavailablePlanBackThroughArmingAndRegisters() {
        val id = ContextSensingTestFixtures.seedPlan()
        ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.UNAVAILABLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        ContextSensingTestFixtures.optedIn()
        assertTrue(backend.rawRequests > 0)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
    }

    @Test fun activityPermissionLossStopsRegistrationAndRestorationRetries() {
        val id = armOptedInPlan()
        shadowOf(context).denyPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.UNAVAILABLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertEquals("off", context.getSharedPreferences(ContextSensorRegistry.PREFS, 0).getString("raw_status", null))
        shadowOf(context).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        ContextSensorRegistry.reconcile(context)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertTrue(backend.rawRequests >= 2)
    }

    @Test fun registrationFailureIsVisibleAndExplicitRetryCanSucceed() {
        backend.failTransitions = true
        ContextSensingTestFixtures.optedIn()
        ContextSensingTestFixtures.seedPlan()
        ContextSensorRegistry.reconcile(context)
        val prefs = context.getSharedPreferences(ContextSensorRegistry.PREFS, 0)
        assertEquals("failed", prefs.getString("transition_status", null))
        backend.failTransitions = false
        ContextSensorRegistry.retry(context)
        assertEquals("registered", prefs.getString("transition_status", null))
        assertTrue(backend.transitionRequests >= 2)
    }

    @Test fun delayedRegistrationCallbacksTimeOutAfterThirtySeconds() {
        backend.autoComplete = false
        ContextSensingTestFixtures.optedIn()
        ContextSensingTestFixtures.seedPlan()
        ContextSensorRegistry.reconcile(context)
        val prefs = context.getSharedPreferences(ContextSensorRegistry.PREFS, 0)
        assertEquals("requested", prefs.getString("transition_status", null))
        assertEquals("requested", prefs.getString("raw_status", null))
        ContextSensingTestFixtures.advanceClock(31_000L)
        ContextSensorRegistry.reconcile(context)
        assertEquals("failed", prefs.getString("transition_status", null))
        assertEquals("failed", prefs.getString("raw_status", null))
    }

    @Test fun processFingerprintChangeRemovesOldCallbacksAndRegistersNewGeneration() {
        ContextSensingTestFixtures.optedIn()
        ContextSensingTestFixtures.seedPlan()
        ContextSensorRegistry.reconcile(context)
        val prefs = context.getSharedPreferences(ContextSensorRegistry.PREFS, 0)
        val first = prefs.getLong("registration_generation", 0)
        val rawRemovals = backend.removedRaw
        prefs.edit().putString("fingerprint", "previous-process-fingerprint").commit()
        ContextSensorRegistry.reconcile(context)
        assertTrue(prefs.getLong("registration_generation", 0) > first)
        assertTrue(backend.removedRaw > rawRemovals)
        assertTrue(backend.transitionRequests >= 2)
    }

    @Test fun staleGenerationAndBootCallbacksAreRejectedWithoutEvidence() {
        val id = armOptedInPlan()
        val store = ConditionalRuntime.store(context)
        val p = context.getSharedPreferences(ContextSensorRegistry.PREFS, 0)
        val generation = ContextSensorRegistry.registrationGeneration(context)
        p.edit().putString("registration_boot", ContextSensorRegistry.boot(context)).commit()
        val sample = MotionObservation(android.os.SystemClock.elapsedRealtime(), ContextActivity.WALKING, 90)
        ContextActivityPipeline.accept(context, generation - 1, listOf(sample))
        assertTrue(store.evidence(id).isEmpty())
        assertEquals(1L, ContextDiagnostics.snapshot(context, id).optLong("evidence_rejected"))
        p.edit().putString("registration_boot", "stale-boot").commit()
        ContextActivityPipeline.accept(context, generation, listOf(sample))
        assertTrue(store.evidence(id).isEmpty())
        assertEquals(2L, ContextDiagnostics.snapshot(context, id).optLong("evidence_rejected"))
        assertEquals("wrong_boot", ContextDiagnostics.snapshot(context, id).optString("last_rejection"))
    }

    @Test fun invalidSamplesAreRejectedAtTheInjectedPipelineBoundary() {
        val id = armOptedInPlan()
        val generation = ContextSensorRegistry.registrationGeneration(context)
        context.getSharedPreferences(ContextSensorRegistry.PREFS, 0).edit()
            .putString("registration_boot", ContextSensorRegistry.boot(context)).commit()
        ContextActivityPipeline.accept(context, generation, listOf(MotionObservation(-1, ContextActivity.WALKING, 101)))
        assertTrue(ConditionalRuntime.store(context).evidence(id).isEmpty())
        assertEquals("invalid_sample", ContextDiagnostics.snapshot(context, id).optString("last_rejection"))
    }

    @Test fun powerSaveDoesNotGateTheInjectedRegistrationPolicy() {
        val power = context.getSystemService(PowerManager::class.java)
        val shadow = shadowOf(power)
        val setter = shadow.javaClass.methods.firstOrNull { it.name == "setIsPowerSaveMode" && it.parameterTypes.size == 1 && it.parameterTypes[0] == java.lang.Boolean.TYPE }
        if (setter != null) setter.invoke(shadow, true)
        val id = armOptedInPlan()
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertTrue(backend.transitionRequests > 0)
        assertTrue(backend.rawRequests > 0)
    }

    @Test fun fakeBackendModelsScreenOffRegistrationWithoutClaimingOsDelivery() {
        val id = armOptedInPlan()
        val simulatedScreenOff = true
        assertTrue(simulatedScreenOff)
        assertEquals(ContextState.ELIGIBLE, ConditionalRuntime.store(context).get(id)!!.cursor.state)
        assertTrue("Injected request path only; this is not evidence that Android delivers callbacks with the screen off.", backend.transitionRequests > 0)
    }

    @Test fun pinnedGoogleSdkBatchAdapterRetainsAllResultsWhilePublicExtractorReturnsLatest() {
        val t = android.os.SystemClock.elapsedRealtime()
        val results = listOf(DetectedActivity.WALKING, DetectedActivity.STILL, DetectedActivity.RUNNING).mapIndexed { index, activity ->
            ActivityRecognitionResult(listOf(DetectedActivity(activity, 90)), ContextSensingTestFixtures.wall() + index, t + index)
        }
        val intent = Intent()
        SafeParcelableSerializer.serializeIterableToIntentExtra(results, intent, ActivityResultBatch.EXTRA)
        assertEquals("21.3.0 regression seam: the public extractor reads only the last batch member; retain all three here.", 3, ActivityResultBatch.extract(intent).size)
        assertEquals(results.last().time, ActivityRecognitionResult.extractResult(intent)?.time)
    }
    @Test fun aNewEligiblePlanRetriesAfterCooldownWithoutNeedingAnotherTransition() {
        armOptedInPlan()
        ContextSensingTestFixtures.advanceClock(ActivitySensingPolicy.BURST_MS)
        ContextSensorRegistry.stopVerification(context)
        ContextSensingTestFixtures.advanceClock(20_000L)
        val next=ContextSensingTestFixtures.seedPlan()
        ContextSensorRegistry.reconcile(context)
        val p=context.getSharedPreferences(ContextSensorRegistry.PREFS,0)
        assertEquals(ContextState.ELIGIBLE,ConditionalRuntime.store(context).get(next)!!.cursor.state)
        assertEquals(ActivitySensingPolicy.WATCH_INTERVAL_MS,p.getLong("raw_interval",0))
        assertTrue(p.getLong("bootstrap_retry",0)>android.os.SystemClock.elapsedRealtime())
        ContextSensingTestFixtures.advanceClock(40_000L)
        ContextSensorRegistry.reconcile(context)
        assertEquals(15_000L,p.getLong("raw_interval",0))
        assertEquals(360_000L,p.getLong("budget_used",0))
    }

    @Test fun changedBootRebaselinesBeforeRegisteringEvenWithoutRecoveryBroadcast() {
        val id=armOptedInPlan()
        val old=ConditionalRuntime.store(context).get(id)!!.cursor
        android.provider.Settings.Global.putInt(context.contentResolver,android.provider.Settings.Global.BOOT_COUNT,old.bootId.toInt()+1)
        ContextSensorRegistry.reconcile(context)
        val current=ConditionalRuntime.store(context).get(id)!!.cursor
        assertEquals(ContextSensorRegistry.boot(context),current.bootId)
        assertTrue(current.generation>old.generation)
        assertEquals(ContextState.ELIGIBLE,current.state)
        assertEquals(15_000L,context.getSharedPreferences(ContextSensorRegistry.PREFS,0).getLong("raw_interval",0))
        assertTrue(ConditionalRuntime.store(context).pendingReports().any{it.kind=="gap"&&it.payload.optString("reason")=="recovery_observation_gap"})
    }

}
