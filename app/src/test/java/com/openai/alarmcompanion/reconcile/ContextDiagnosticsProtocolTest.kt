package com.openai.alarmcompanion.reconcile

import android.content.Context
import com.openai.alarmcompanion.platform.context.ContextDiagnostics
import com.openai.alarmcompanion.platform.context.ContextSensingTestFixtures
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class ContextDiagnosticsProtocolTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() = ContextSensingTestFixtures.reset()
    @After fun tearDown() { org.robolectric.Shadows.shadowOf(context.getSystemService(android.os.UserManager::class.java)).setUserUnlocked(true); ContextSensingTestFixtures.reset(); ContextSensingTestFixtures.restoreClock() }

    @Test fun healthEncodesIndependentOutputGatesAndLegacyOmissionRemainsUnknown() {
        val legacy = DeviceHealthEnvelope(UUID.randomUUID().toString(), ContextSensingTestFixtures.wall(), true, true, true,
            false, false, false, null, null, true, false, false, 0, 0, null)
        val unknown = JSONObject(HttpUrlConnectionBridgeTransport.encodeHealth(legacy))
        assertFalse(unknown.has("context_output_enabled")); assertFalse(unknown.has("context_walking_output_enabled"))
        val observed = JSONObject(HttpUrlConnectionBridgeTransport.encodeHealth(legacy.copy(contextOutputEnabled = false, contextWalkingOutputEnabled = true, contextPlaceCrossingSupported = true, contextPlaceWindowsSupported = true, contextPlaceOutputEnabled = true)))
        assertFalse(observed.getBoolean("context_output_enabled")); assertTrue(observed.getBoolean("context_walking_output_enabled"))
        assertTrue(observed.getBoolean("context_place_windows_supported")); assertFalse(unknown.has("context_place_windows_supported"));
        assertTrue(observed.getBoolean("context_place_crossing_supported")); assertTrue(observed.getBoolean("context_place_output_enabled"))
        assertFalse(unknown.has("context_place_crossing_supported")); assertFalse(unknown.has("context_place_output_enabled"))
    }

    @Test fun diagnosticsSnapshotHasExactlyTheTwentyFiveAllowlistedFields() {
        val id = ContextSensingTestFixtures.seedPlan()
        val snapshot = ContextDiagnostics.snapshot(context, id)
        val expected = setOf(
            "plan_id", "state", "sensing_enabled", "activity_permission", "location_permission", "registration_generation",
            "transition_registration", "raw_registration", "geofence_registration", "raw_interval_ms", "last_activity", "confidence", "last_observed_at",
            "last_transition", "transitions_received", "raw_received", "evidence_admitted", "evidence_rejected", "last_rejection",
            "progress_seconds", "decision", "verification_until", "retry_at", "watchdog_restarts", "next_sensing_check_at"
        )
        assertEquals(25, snapshot.length())
        assertEquals(expected, snapshot.keys().asSequence().toSet())
        assertFalse(snapshot.toString().contains("private note body"))
        assertFalse(snapshot.has("label")); assertFalse(snapshot.has("notes")); assertFalse(snapshot.has("latitude"))
    }

    @Test fun eventHistoryIsBoundedAndAcceptsOnlyFixedCodeTokens() {
        repeat(80) { ContextDiagnostics.event(context, "registration_event") }
        val rows = ContextDiagnostics.history(context)
        assertEquals(64, rows.length())
        assertEquals("registration_event", rows.getJSONObject(63).getString("code"))
        assertTrue(runCatching { ContextDiagnostics.event(context, "private note body") }.isFailure)
        assertFalse(rows.toString().contains("private note body"))
    }

    @Test fun reportsCapRowsAtTwentyAndRetainTotalCoverageCount() {
        repeat(23) { ContextSensingTestFixtures.seedPlan(planId = UUID.randomUUID().toString()) }
        val (rows, total) = ContextDiagnostics.reports(context)
        assertEquals(20, rows.size)
        assertEquals(23, total)
        rows.forEach { raw -> assertEquals(25, JSONObject(raw).length()) }
    }

    @Test fun encodedHealthPreservesTwentyFiveStrictFieldsAndBoundedPrivacySafeRows() {
        repeat(22) { ContextSensingTestFixtures.seedPlan(planId = UUID.randomUUID().toString()) }
        val (diagnostics, total) = ContextDiagnostics.reports(context)
        val report = DeviceHealthEnvelope(
            healthReportId = UUID.randomUUID().toString(), observedAtEpochMs = ContextSensingTestFixtures.wall(),
            exactAlarmCapable = true, notificationsEnabled = true, fullScreenIntentAllowed = true,
            ignoringBatteryOptimizations = false, powerSaveMode = false, deviceIdleMode = false,
            batteryPercent = null, charging = null, bridgeConfigured = true, pushTokenPresent = false,
            pushTokenRegistrationPending = false, pendingReportCount = 0, permanentReportFailureCount = 0,
            oldestPendingReportAtEpochMs = null, contextDiagnostics = diagnostics, contextDiagnosticsTotal = total
        )
        val encoded = HttpUrlConnectionBridgeTransport.encodeHealth(report)
        val root = JSONObject(encoded)
        val rows = root.getJSONArray("context_diagnostics")
        assertEquals(20, rows.length())
        assertEquals(22, root.getInt("context_diagnostics_total"))
        assertTrue(root.getBoolean("context_diagnostics_truncated"))
        for (i in 0 until rows.length()) assertEquals(25, rows.getJSONObject(i).length())
        assertFalse(encoded.contains("Walk when safe"))
        assertFalse(encoded.contains("private note body"))
        assertTrue(encoded.contains("context_diagnostics"))
    }

    @Test fun diagnosticViewUsesHumanTextAndDoesNotExposeAuthoredDetails() {
        val id = ContextSensingTestFixtures.seedPlan()
        val view = ContextDiagnostics.view(context, id)
        val safeText = listOf(view.status, view.lastObservation, view.explanation, view.progress, view.testOutcome.orEmpty()).joinToString(" ")
        assertFalse(safeText.contains("private note body"))
        assertFalse(safeText.contains("Walk when safe"))
        assertFalse(safeText.contains("latitude", ignoreCase = true))
    }
    @Test fun lockedBootOmitsUnknownContextCoverage() {
        org.robolectric.Shadows.shadowOf(context.getSystemService(android.os.UserManager::class.java)).setUserUnlocked(false)
        assertNull(ContextDiagnostics.availableReports(context))
        val report=DeviceHealthEnvelope(UUID.randomUUID().toString(),ContextSensingTestFixtures.wall(),true,true,true,false,false,false,null,null,true,false,false,0,0,null)
        val encoded=JSONObject(HttpUrlConnectionBridgeTransport.encodeHealth(report))
        assertFalse(encoded.has("context_diagnostics"))
        assertFalse(encoded.has("context_diagnostics_total"))
        assertFalse(encoded.has("context_diagnostics_truncated"))
        assertTrue(encoded.getBoolean("exact_alarm_capable"))
    }

    @Test fun expiredTestSummarySurvivesRealHealthEncodingWithoutAuthoredContent() {
        ContextSensingTestFixtures.grantActivityPermission()
        com.openai.alarmcompanion.platform.context.ContextSensorRegistry.backendFactory={com.openai.alarmcompanion.platform.context.RecordingSensingBackend()}
        val id=ContextSensingTestFixtures.seedPlan()
        assertTrue(com.openai.alarmcompanion.platform.context.ContextConditionTest.start(context,id))
        ContextSensingTestFixtures.advanceClock(181_000L)
        com.openai.alarmcompanion.platform.context.ContextSensorRegistry.reconcile(context)
        val (rows,total)=ContextDiagnostics.reports(context)
        val report=DeviceHealthEnvelope(UUID.randomUUID().toString(),ContextSensingTestFixtures.wall(),true,true,true,false,false,false,null,null,true,false,false,0,0,null,
            contextDiagnostics=rows,contextDiagnosticsTotal=total)
        val encoded=HttpUrlConnectionBridgeTransport.encodeHealth(report)
        val test=JSONObject(encoded).getJSONArray("context_diagnostics").getJSONObject(0).getJSONObject("condition_test")
        assertEquals("expired",test.getString("state"))
        assertEquals(0,test.getInt("raw_received"))
        assertEquals(17,test.length());assertFalse(test.has("started_elapsed"))
        assertFalse(encoded.contains("private note"));assertFalse(encoded.contains("Walk when safe"))
        assertTrue(encoded.toByteArray().size<32_768)
        test.put("notes","private note body")
        val malicious=JSONObject(rows.first()).put("condition_test",test).toString()
        assertTrue(runCatching{HttpUrlConnectionBridgeTransport.encodeHealth(report.copy(contextDiagnostics=listOf(malicious)))}.isFailure)
    }

    @Test fun normalPipelineRetainsOnlyEightReceivedClassificationsAndEncodesThemWithoutDetails() {
        ContextSensingTestFixtures.grantActivityPermission()
        com.openai.alarmcompanion.platform.context.ContextSensorRegistry.backendFactory={com.openai.alarmcompanion.platform.context.RecordingSensingBackend()}
        val id=ContextSensingTestFixtures.seedPlan()
        com.openai.alarmcompanion.platform.context.ContextSensorRegistry.reconcile(context)
        ContextSensingTestFixtures.advanceClock(200_000L)
        val now=android.os.SystemClock.elapsedRealtime()
        val still=com.openai.alarmcompanion.core.context.ContextActivity.STILL
        val walking=com.openai.alarmcompanion.core.context.ContextActivity.WALKING
        com.openai.alarmcompanion.platform.context.ContextActivityPipeline.accept(context,
            com.openai.alarmcompanion.platform.context.ContextSensorRegistry.registrationGeneration(context),
            (0..11).map{com.openai.alarmcompanion.platform.context.MotionObservation(now-(11-it)*10_000,still,100,
                confidences=mapOf(still to 100,walking to it))})
        val snapshot=ContextDiagnostics.snapshot(context,id,includeMotion=true)
        val motion=snapshot.getJSONArray("recent_motion")
        assertEquals(12,snapshot.getInt("raw_received"));assertEquals(8,motion.length())
        assertEquals(4,motion.getJSONObject(0).getInt("walking"));assertEquals(11,motion.getJSONObject(7).getInt("walking"))
        assertEquals(70_000,motion.getJSONObject(0).getLong("delay_ms"));assertEquals(0,motion.getJSONObject(7).getLong("delay_ms"))
        for(i in 0 until 8)assertEquals(setOf("activity","confidence","observed_at","delay_ms","transition","walking","on_foot","still"),
            motion.getJSONObject(i).keys().asSequence().toSet())
        val(rows,total)=ContextDiagnostics.reports(context)
        val report=DeviceHealthEnvelope(UUID.randomUUID().toString(),ContextSensingTestFixtures.wall(),true,true,true,false,false,false,null,null,true,false,false,0,0,null,
            contextDiagnostics=rows,contextDiagnosticsTotal=total)
        val encoded=HttpUrlConnectionBridgeTransport.encodeHealth(report)
        assertEquals(motion.toString(),JSONObject(encoded).getJSONArray("context_diagnostics").getJSONObject(0).getJSONArray("recent_motion").toString())
        assertFalse(encoded.contains("Walk when safe"));assertFalse(encoded.contains("private note"));assertTrue(encoded.toByteArray().size<32_768)
        motion.getJSONObject(0).put("latitude",41)
        assertTrue(runCatching{HttpUrlConnectionBridgeTransport.encodeHealth(report.copy(contextDiagnostics=listOf(snapshot.toString())))}.isFailure)
        ContextDiagnostics.clearObservation(context,id)
        assertFalse(ContextDiagnostics.snapshot(context,id,includeMotion=true).has("recent_motion"))
    }

    @Test fun boundedReportsPrioritizeLivePlanButUploadOnlyOneMotionRingAndLegacyRemainsOmitted() {
        repeat(24){
            val id=ContextSensingTestFixtures.seedPlan(planId=UUID.randomUUID().toString())
            ContextDiagnostics.observation(context,id,com.openai.alarmcompanion.core.context.ContextActivity.STILL,100,android.os.SystemClock.elapsedRealtime())
        }
        val live=ContextSensingTestFixtures.seedPlan(mode="live",planId="ffffffff-ffff-4fff-bfff-ffffffffffff")
        ContextDiagnostics.observation(context,live,com.openai.alarmcompanion.core.context.ContextActivity.STILL,100,android.os.SystemClock.elapsedRealtime())
        val(rows,total)=ContextDiagnostics.reports(context)
        assertEquals(25,total);assertEquals(20,rows.size)
        val retained=rows.map{JSONObject(it)}.filter{it.has("recent_motion")}
        assertEquals(1,retained.size);assertEquals(live,retained.single().getString("plan_id"))
        val legacy=ContextSensingTestFixtures.seedPlan()
        assertFalse(ContextDiagnostics.snapshot(context,legacy,includeMotion=true).has("recent_motion"))
    }

    @Test fun malformedFutureCallbackCannotPoisonNormalOrExplicitTestHealthDiagnostics() {
        ContextSensingTestFixtures.grantActivityPermission()
        com.openai.alarmcompanion.platform.context.ContextSensorRegistry.backendFactory={com.openai.alarmcompanion.platform.context.RecordingSensingBackend()}
        val id=ContextSensingTestFixtures.seedPlan()
        assertTrue(com.openai.alarmcompanion.platform.context.ContextConditionTest.start(context,id))
        com.openai.alarmcompanion.platform.context.ContextActivityPipeline.accept(context,
            com.openai.alarmcompanion.platform.context.ContextSensorRegistry.registrationGeneration(context),
            listOf(com.openai.alarmcompanion.platform.context.MotionObservation(Long.MAX_VALUE,com.openai.alarmcompanion.core.context.ContextActivity.WALKING,90)))
        val s=ContextDiagnostics.snapshot(context,id,includeMotion=true)
        assertEquals(1,s.getInt("raw_received"));assertEquals("future",s.getString("last_rejection"))
        assertFalse(s.has("recent_motion"));assertEquals(0,s.getJSONObject("condition_test").getJSONArray("observations").length())
        assertFalse(com.openai.alarmcompanion.reconcile.ConditionalRuntime.store(context).get(id)!!.consumed)
        val(rows,total)=ContextDiagnostics.reports(context)
        val report=DeviceHealthEnvelope(UUID.randomUUID().toString(),ContextSensingTestFixtures.wall(),true,true,true,false,false,false,null,null,true,false,false,0,0,null,
            contextDiagnostics=rows,contextDiagnosticsTotal=total)
        val encoded=HttpUrlConnectionBridgeTransport.encodeHealth(report)
        assertFalse(encoded.contains("+292"));assertTrue(encoded.toByteArray().size<32_768)
    }

}
