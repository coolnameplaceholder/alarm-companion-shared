package com.openai.alarmcompanion.platform.context

import android.Manifest
import android.app.Application
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.location.Location
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import com.openai.alarmcompanion.core.context.ActivitySensingPolicy
import com.openai.alarmcompanion.core.context.ContextActivity
import com.openai.alarmcompanion.core.context.ContextIdentity
import com.openai.alarmcompanion.core.context.ContextOutputRelease
import com.openai.alarmcompanion.core.context.ContextReleaseGate
import com.openai.alarmcompanion.core.context.ContextState
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ContextPlaceSensingLifecycleTest {
    private val c get() = ContextSensingTestFixtures.context
    private val prefs get() = c.getSharedPreferences(ContextSensorRegistry.PREFS, Context.MODE_PRIVATE)
    private val placeId = "41111111-1111-4111-8111-111111111111"
    private val fenceId get() = "$placeId:1"
    private val fences = RecordingGeofences()
    private val provider = RecordingLocations()

    @Before fun prepare() {
        ContextSensingTestFixtures.reset()
        c.getSharedPreferences("context_location_budget", Context.MODE_PRIVATE).edit().clear().commit()
        Settings.Global.putInt(c.contentResolver, Settings.Global.BOOT_COUNT, 1)
        shadowOf(c).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            Manifest.permission.ACTIVITY_RECOGNITION)
        ContextSensorRegistry.backendFactory = { RecordingSensingBackend() }
        ContextGeofences.backendFactory = { fences }
        ContextLocationProviders.factory = { provider }
        ContextOutputRelease.testGate = ContextReleaseGate(false, true, setOf(placeId))
    }

    @After fun cleanup() {
        ContextLocationFallback.retry(c)
        ContextGeofences.backendFactory = null
        ContextLocationProviders.factory = null
        ContextSensingTestFixtures.reset()
        ContextSensingTestFixtures.restoreClock()
    }

    private fun plan(windows: JSONObject = JSONObject().put("kind", "always"), mode: String = "live", kind: String = "place_enter"): String {
        val place = JSONObject().put("place_id", placeId).put("revision", 1).put("alias", "fixture")
            .put("category", "property").put("calibration_status", "calibrated")
            .put("center", JSONObject().put("latitude", 0).put("longitude", 0))
            .put("radius_m", 100).put("confirmation_radius_m", 20).put("outer_margin_m", 30)
        return ContextSensingTestFixtures.seedPlan(mode = mode, delivery = "calendar_only", place = place, windows = windows,
            condition = JSONObject().put("kind", kind).put("place", placeId).put("place_revision", 1))
    }

    private fun reconcile() = ContextSensorRegistry.reconcile(c)
    private fun advance(ms: Long) = ContextSensingTestFixtures.advanceClock(ms)
    private fun location(meters: Double, accuracyMeters: Float = 4f) = Location("fixture").apply {
        latitude = 0.0
        longitude = meters / 111_195.0
        accuracy = accuracyMeters
        elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    @Test fun motionWatchdogAndProcessStartupKeepGeofenceAndPendingIntent() {
        plan()
        reconcile()
        val generation = ContextGeofences.generation(c)
        val original = fences.added.single()
        assertEquals(setOf(fenceId, "$fenceId:approach"), original.first.geofences.map { it.requestId }.toSet())
        assertEquals(GeofencingRequest.INITIAL_TRIGGER_ENTER, original.first.initialTrigger)

        ContextSensingTestFixtures.optedIn()
        ContextSensingTestFixtures.seedPlan()
        reconcile()
        advance(ActivitySensingPolicy.BURST_MS + 1L)
        ContextSensorRegistry.expireVerification(c)
        advance(ActivitySensingPolicy.WATCHDOG_MS)
        reconcile()
        assertEquals(1L, prefs.getLong("watchdog_restarts", 0L))
        prefs.edit().putString("fingerprint", "previous-process").commit()
        reconcile()
        assertEquals(generation, ContextGeofences.generation(c))
        assertEquals(listOf(original), fences.added)
        assertTrue(fences.removed.isEmpty())
    }

    @Test fun unavailableCallbackInvalidatesRegistrationAndRetriesWithoutMotionChanges() {
        plan()
        reconcile()
        val generation = ContextGeofences.generation(c)
        val motionGeneration = ContextSensorRegistry.registrationGeneration(c)
        ContextGeofences.failureFromCallback(c, generation, GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE)
        assertEquals("failed", prefs.getString("geofence_status", null))
        reconcile()
        assertEquals(1, fences.added.size)
        advance(60_001L)
        reconcile()
        assertEquals(2, fences.added.size)
        assertEquals(generation + 1, ContextGeofences.generation(c))
        assertEquals(motionGeneration, ContextSensorRegistry.registrationGeneration(c))
        assertEquals("registered", prefs.getString("geofence_status", null))
        ContextGeofences.failureFromCallback(c, generation, GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE)
        assertEquals("registered", prefs.getString("geofence_status", null))
    }

    @Test fun newlyEligibleOccurrenceRetriesMissingBootstrapAndRebootResetsThrottle() {
        shadowOf(c.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(c.packageName,true)
        val start = Instant.ofEpochMilli(ContextSensingTestFixtures.wall()).plusSeconds(120).atZone(ZoneOffset.UTC)
        val end = start.plusHours(1)
        val id = plan(JSONObject().put("kind", "once").put("date", start.toLocalDate().toString())
            .put("start", start.toLocalTime().withSecond(0).withNano(0).toString())
            .put("end", end.toLocalTime().withSecond(0).withNano(0).toString()))
        reconcile()
        assertEquals(ContextState.WAIT_WINDOW, ConditionalRuntime.store(c).get(id)!!.cursor.state)
        assertTrue(provider.active.isEmpty())
        assertNull(shadowOf(c).nextStartedService)
        advance(120_000L)
        reconcile()
        val active = ConditionalRuntime.store(c).get(id)!!.cursor
        assertEquals(ContextState.ELIGIBLE, active.state)
        assertNotNull(active.activeOccurrenceId)
        assertEquals(1, provider.active.size)
        assertEquals(Priority.PRIORITY_PASSIVE, provider.passive.single().priority)
        assertEquals("bootstrap",shadowOf(c).nextStartedService?.getStringExtra("source"))
        provider.active.last().failure()
        reconcile()
        assertEquals(1, provider.active.size)
        assertNull(shadowOf(c).nextStartedService)
        advance(120_001L)
        reconcile()
        assertEquals(2, provider.active.size)
        Settings.Global.putInt(c.contentResolver, Settings.Global.BOOT_COUNT, 2)
        reconcile()
        assertEquals(3, provider.active.size)
        assertEquals(2, fences.added.size)
        assertEquals(2, provider.passive.size)
    }

    @Test fun successfulGeofenceHintCannotInventAnOriginOrDuplicateTheSameFix() {
        val id = plan()
        reconcile()
        val inside = location(0.0)
        val generation = ContextGeofences.generation(c)
        ContextGeofencePipeline.accept(c, generation, Geofence.GEOFENCE_TRANSITION_ENTER, setOf(fenceId), inside)
        ContextConfirmationService.observe(c, inside)
        assertEquals(1, ConditionalRuntime.store(c).evidence(id).size)
        repeat(3) { advance(7_500L); ContextConfirmationService.observe(c, location(0.0)) }
        assertFalse(ConditionalRuntime.store(c).get(id)!!.consumed)
    }

    @Test fun deniedBackgroundWatchKeepsFallbackWithoutRecursiveStarts() {
        plan()
        ConditionalRuntime.coordinator(c).tick()
        shadowOf(c.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(c.packageName, true)
        var starts = 0
        val denied = object : ContextWrapper(c) {
            override fun startForegroundService(service: Intent): ComponentName? {
                starts++
                throw IllegalStateException("fixture")
            }
        }
        ContextLocationFallback.reconcile(denied)
        ContextLocationFallback.reconcile(denied)
        assertEquals(1, starts)
        assertEquals(Priority.PRIORITY_PASSIVE, provider.passive.single().priority)
        assertEquals(1, provider.active.size)
        assertFalse(ContextConfirmationService.running)
    }

    @Test fun approachWatchStaysOnUntilARealNarrowCrossing() {
        val id = plan()
        reconcile()
        val service = Robolectric.buildService(ContextConfirmationService::class.java).create()
        try {
            val intent = Intent().putExtra("source", "geofence").putExtra("direction", "enter")
                .putStringArrayListExtra("fences", arrayListOf("$fenceId:approach"))
            assertEquals(Service.START_STICKY, service.get().onStartCommand(intent, 0, 1))
            provider.fix(location(900.0))
            advance(30_000L)
            provider.fix(location(850.0))
            assertTrue(ConditionalRuntime.store(c).get(id)!!.cursor.hasFreshPlaceOrigin(SystemClock.elapsedRealtime()))
            advance(15_001L)
            assertEquals(ContextLocationRate.APPROACH.intervalMs, provider.active.last().request.intervalMillis)
            assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, provider.active.last().request.priority)
            assertTrue(ContextConfirmationService.running)
            provider.fix(location(120.0))
            assertEquals(Priority.PRIORITY_HIGH_ACCURACY, provider.active.last().request.priority)
            repeat(4) { advance(5_000L); provider.fix(location(0.0)) }
            assertTrue(ConditionalRuntime.store(c).get(id)!!.consumed)
        } finally { service.destroy() }
    }

    @Test fun newlyAddedPlanReportsActiveOnAnExistingAcknowledgedSubscription() {
        plan()
        ContextSensingTestFixtures.optedIn()
        reconcile()
        val service = Robolectric.buildService(ContextConfirmationService::class.java).create()
        try {
            service.get().onStartCommand(Intent().putExtra("source", "user"), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            val currentSubscription = provider.active.last()
            val requestCount = provider.active.size
            assertEquals(Priority.PRIORITY_HIGH_ACCURACY, currentSubscription.request.priority)

            val added = plan(mode = "dry_run")
            reconcile()
            shadowOf(Looper.getMainLooper()).idle()
            fun summary() = LocationTrace.snapshot(c, added)!!.getJSONObject("summary")
            ContextConfirmationService.observe(c, location(0.0), "passive")
            assertTrue(summary().has("last_admitted_at"))
            assertFalse(summary().has("provider_state"))

            advance(1_000L)
            provider.fix(location(0.0))
            assertEquals("active", summary().getString("provider_state"))
            assertEquals(ContextSensingTestFixtures.wall(), summary().getLong("last_admitted_at"))
            assertEquals(requestCount, provider.active.size)
            assertSame(currentSubscription, provider.active.last())
        } finally { service.destroy() }
    }

    @Test fun exhaustedMotionBudgetKeepsPlainCrossingsOnTheirLocationProgress() {
        val arrival = plan()
        val departure = plan(kind = "place_exit")
        ContextSensingTestFixtures.optedIn()
        val walking = ContextSensingTestFixtures.seedPlan()
        reconcile()
        val service = Robolectric.buildService(ContextConfirmationService::class.java).create()
        try {
            service.get().onStartCommand(Intent().putExtra("source", "user"), 0, 1)
            shadowOf(Looper.getMainLooper()).idle()
            provider.fix(location(120.0))
            advance(30_000L)
            provider.fix(location(120.0))
            assertTrue(ConditionalRuntime.store(c).get(arrival)!!.cursor.hasFreshPlaceOrigin(SystemClock.elapsedRealtime()))

            prefs.edit().putString("budget_reason", "gap").putLong("verify_until", 0L).commit()
            assertEquals("waiting_for_destination", ContextDiagnostics.snapshot(c, arrival).getString("decision"))
            assertEquals("waiting_for_origin", ContextDiagnostics.snapshot(c, departure).getString("decision"))
            assertEquals("gap", ContextDiagnostics.snapshot(c, walking).getString("decision"))
        } finally { service.destroy() }
    }

    @Test fun dailyChildrenShareMotionCuesWithoutPerPlanWritesAndCurrentCyclesLeadHealth() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val walking = ContextSensingTestFixtures.seedPlan()
        ContextSensingTestFixtures.optedIn()
        val now = Instant.ofEpochMilli(ContextSensingTestFixtures.wall()).atZone(ZoneOffset.UTC)
        val morning = now.hour < 12
        val firstRoutine = "71111111-1111-4111-8111-111111111111"
        val secondRoutine = "81111111-1111-4111-8111-111111111111"
        fun cycle(id: String, routine: String, daysAway: Long): String {
            val date = now.toLocalDate().plusDays(daysAway)
            val start = date.atStartOfDay(ZoneOffset.UTC).plusHours(if (morning) 0 else 12).toInstant()
            val cutoff = start.plusSeconds(23 * 3_600L)
            val place = JSONObject().put("place_id", placeId).put("revision", 1).put("alias", "fixture")
                .put("category", "property").put("calibration_status", "calibrated")
                .put("center", JSONObject().put("latitude", 0).put("longitude", 0)).put("radius_m", 100)
            return ContextSensingTestFixtures.seedPlan(mode = "live", delivery = "no_urgency", place = place, planId = id,
                condition = JSONObject().put("kind", "place_enter").put("place", placeId).put("place_revision", 1),
                windows = JSONObject().put("kind", "once").put("date", date.toString())
                    .put("start", if (morning) "00:00" else "12:00").put("end", if (morning) "23:00" else "11:00"),
                dailyCycle = JSONObject().put("routine_id", routine).put("cycle_date", date.toString())
                    .put("window_start_epoch_ms", start.toEpochMilli()).put("cutoff_epoch_ms", cutoff.toEpochMilli())
                    .put("alarm_id", ContextIdentity.activationId(id)).put("alarm_revision", 1))
        }
        val active = cycle("f1111111-1111-4111-8111-111111111111", firstRoutine, 0)
        val otherCurrent = cycle("f2222222-2222-4222-8222-222222222222", secondRoutine, 0)
        val future = (1..58).map { index ->
            cycle("01111111-1111-4111-8111-${index.toString().padStart(12, '0')}",
                if (index % 2 == 0) firstRoutine else secondRoutine, (index + 1L) / 2)
        }
        reconcile()
        val service = Robolectric.buildService(ContextConfirmationService::class.java).create()
        try {
            service.get().onStartCommand(Intent().putExtra("source", "user"), 0, 1)
            provider.fix(location(3_000.0))
            advance(45_001L)
            assertEquals(ContextLocationRate.FAR_STILL.intervalMs, provider.active.last().request.intervalMillis)

            val elapsed = SystemClock.elapsedRealtime()
            val registration = ContextSensorRegistry.registrationGeneration(c)
            val batch = listOf(MotionObservation(elapsed, ContextActivity.WALKING, 90))
            ContextActivityPipeline.accept(c, registration - 1, batch)
            ContextActivityPipeline.accept(c, registration, batch)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ContextLocationRate.FAR_MOVING.intervalMs, provider.active.last().request.intervalMillis)

            val diagnostics = c.getSharedPreferences("context_diagnostics_v1", Context.MODE_PRIVATE)
            fun motionCounts(id: String) = JSONObject(diagnostics.getString(id, "{}")!!)
            assertEquals(1L, motionCounts(walking).optLong("raw_received"))
            assertEquals(1L, motionCounts(walking).optLong("evidence_rejected"))
            assertEquals(1L, motionCounts(walking).optLong("evidence_admitted"))
            LocationTrace.recordAll(c, "sampling_changed", JSONObject().put("source", "fused").put("result", "balanced"))
            fun hasSampling(id: String): Boolean {
                val events = LocationTrace.snapshot(c, id)?.optJSONArray("records") ?: return false
                return (0 until events.length()).any { events.getJSONObject(it).optString("code") == "sampling_changed" }
            }
            assertTrue(hasSampling(active))
            assertTrue(hasSampling(otherCurrent))
            assertFalse(future.any(::hasSampling))
            (future + active + otherCurrent).forEach { id ->
                assertEquals(0L, motionCounts(id).optLong("raw_received"))
                assertEquals(0L, motionCounts(id).optLong("evidence_rejected"))
            }

            ConditionalRuntime.coordinator(c).sensingReadiness(otherCurrent, "background_precise_location_missing")
            val (reports, total) = ContextDiagnostics.reports(c)
            assertEquals(61, total)
            assertEquals(20, reports.size)
            val reported = reports.map { JSONObject(it).getString("plan_id") }
            assertEquals(setOf(active, walking, otherCurrent), reported.take(3).toSet())
        } finally { service.destroy() }
    }

    @Test fun realCueStillGetsPrecisionWhenRoutineBudgetIsExhaustedAndProviderFailureFallsBack() {
        plan()
        reconcile()
        val now = SystemClock.elapsedRealtime()
        assertTrue(ContextLocationPolicy.reserveHigh(c, now, ContextLocationPolicy.HIGH_PER_HOUR_MS).until > now)
        val service = Robolectric.buildService(ContextConfirmationService::class.java).create()
        try {
            service.get().onStartCommand(Intent().putExtra("source", "user"), 0, 1)
            assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, provider.active.last().request.priority)
            val cue = Intent().putExtra("source", "geofence").putExtra("direction", "enter")
                .putExtra("event_elapsed", now).putStringArrayListExtra("fences", arrayListOf(fenceId))
            service.get().onStartCommand(cue, 0, 2)
            assertEquals(Priority.PRIORITY_HIGH_ACCURACY, provider.active.last().request.priority)
            val count = provider.active.size
            service.get().onStartCommand(cue, 0, 3)
            assertEquals(count, provider.active.size)
            provider.active.last().failure()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, provider.active.last().request.priority)
            assertTrue(ContextConfirmationService.running)
            repeat(4) { index ->
                advance(90_001L)
                val freshCue = Intent(cue).putExtra("event_elapsed", SystemClock.elapsedRealtime())
                service.get().onStartCommand(freshCue, 0, 4 + index)
                assertEquals(Priority.PRIORITY_HIGH_ACCURACY, provider.active.last().request.priority)
            }
            advance(90_001L)
            service.get().onStartCommand(cue, 0, 8)
            assertEquals(Priority.PRIORITY_BALANCED_POWER_ACCURACY, provider.active.last().request.priority)
        } finally { service.destroy() }
    }

    @Test fun cueRenewalReplacesExpiredLocationSubscriptionAtTheSamePrecision() {
        plan()
        reconcile()
        val service = Robolectric.buildService(ContextConfirmationService::class.java).create()
        try {
            service.get().onStartCommand(Intent().putExtra("source", "user"), 0, 1)
            val original = provider.active.last()
            assertEquals(Priority.PRIORITY_HIGH_ACCURACY, original.request.priority)
            advance(20_000L)
            provider.fix(location(900.0))
            advance(10_000L)
            val cue = Intent().putExtra("source", "geofence").putExtra("direction", "enter")
                .putExtra("event_elapsed", SystemClock.elapsedRealtime())
                .putStringArrayListExtra("fences", arrayListOf(fenceId))
            service.get().onStartCommand(cue, 0, 2)
            assertSame(original, provider.active.last())
            advance(15_001L)
            val renewed = provider.active.last()
            assertNotSame(original.target, renewed.target)
            assertEquals(Priority.PRIORITY_HIGH_ACCURACY, renewed.request.priority)
        } finally { service.destroy() }
    }

    @Test fun silentFarSubscriptionIsReplacedAfterItsCadenceBasedTimeout() {
        plan()
        reconcile()
        val service = Robolectric.buildService(ContextConfirmationService::class.java).create()
        try {
            service.get().onStartCommand(Intent().putExtra("source", "user"), 0, 1)
            provider.fix(location(3_000.0))
            advance(45_001L)
            val far = provider.active.last()
            assertEquals(ContextLocationRate.FAR_STILL.intervalMs, far.request.intervalMillis)
            advance(ContextLocationRate.FAR_STILL.intervalMs * 2 + 1)
            assertSame(far, provider.active.last())
            advance(30_001L)
            val recovered = provider.active.last()
            assertNotSame(far.target, recovered.target)
            assertEquals(ContextLocationRate.FAR_STILL.intervalMs, recovered.request.intervalMillis)
        } finally { service.destroy() }
    }

    private class RecordingGeofences : ContextGeofenceBackend {
        val added = mutableListOf<Pair<GeofencingRequest, PendingIntent>>()
        val removed = mutableListOf<PendingIntent>()
        override fun add(request: GeofencingRequest, pending: PendingIntent, success: () -> Unit, failure: () -> Unit) {
            added += request to pending
            success()
        }
        override fun remove(pending: PendingIntent) { removed += pending }
    }

    private class RecordingLocations : ContextLocationProvider {
        data class Update(val request: LocationRequest, val target: LocationCallback, val failure: () -> Unit)
        val active = mutableListOf<Update>()
        val passive = mutableListOf<LocationRequest>()
        fun fix(location: Location) = active.last().target.onLocationResult(LocationResult.create(listOf(location)))
        override fun request(request: LocationRequest, target: LocationCallback, success: () -> Unit, failure: () -> Unit) {
            active += Update(request, target, failure)
            success()
        }
        override fun request(request: LocationRequest, target: PendingIntent, success: () -> Unit, failure: () -> Unit) {
            passive += request
            success()
        }
        override fun remove(target: LocationCallback) = Unit
        override fun remove(target: PendingIntent) = Unit
    }
}
