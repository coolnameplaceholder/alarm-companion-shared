package com.openai.alarmcompanion.platform.context

import android.app.Application
import com.openai.alarmcompanion.core.context.ContextClock
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.reconcile.ConditionalProtocol
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application=Application::class)
class LocationTraceTest {
    private val context get()=ContextSensingTestFixtures.context
    @Before fun setup(){
        ContextSensingTestFixtures.reset()
        context.getSharedPreferences(LocationTrace.PREFS,0).edit().clear().commit()
        context.getSharedPreferences("conditional_location_trace_upload_v1",0).edit().clear().commit()
    }
    @After fun cleanup(){ContextSensingTestFixtures.reset();ContextSensingTestFixtures.restoreClock()}

    @Test fun everyRejectionIsCountedButTimelineIsBoundedAndContainsNoCoordinatesOrFreeText(){
        val id=ContextSensingTestFixtures.seedPlan()
        repeat(100){LocationTrace.record(context,id,"location_rejected",JSONObject()
            .put("reason","stale").put("latitude",40.1).put("longitude",-74.2).put("label","private medication")
            .put("source","secret_source_that_is_not_a_known_enum").put("accuracy_m",7.9))}
        val snapshot=LocationTrace.snapshot(context,id)!!
        assertEquals(100,snapshot.getJSONObject("summary").getInt("rejected"))
        assertEquals(64,snapshot.getJSONArray("records").length()); assertEquals(36,snapshot.getInt("dropped"))
        val json=snapshot.toString();assertFalse(json.contains("latitude"));assertFalse(json.contains("longitude"))
        assertFalse(json.contains("private"));assertFalse(json.contains("secret_source"))
        assertEquals(8,snapshot.getJSONArray("records").getJSONObject(0).getInt("accuracy_m"))
    }

    @Test fun repeatedGoodFixesUpdateLatestCountersWithoutEvictingCrossingEvents(){
        val id=ContextSensingTestFixtures.seedPlan()
        LocationTrace.record(context,id,"geofence_callback",JSONObject().put("callback","enter"))
        repeat(10){
            LocationTrace.record(context,id,"location_observed",JSONObject().put("side","OUTSIDE").put("distance_m",70).put("accuracy_m",5))
            ContextSensingTestFixtures.advanceClock(1_000)
        }
        val snapshot=LocationTrace.snapshot(context,id)!!
        assertEquals(10,snapshot.getJSONObject("summary").getInt("observed"))
        assertEquals(2,snapshot.getJSONArray("records").length())
        assertEquals(1,snapshot.getJSONObject("summary").getInt("callbacks"))
    }

    @Test fun passiveFixDoesNotClaimOngoingProviderAndPolicyResetClearsFreshness(){
        val id=ContextSensingTestFixtures.seedPlan()
        LocationTrace.record(context,id,"location_observed",JSONObject().put("side","INSIDE").put("source","passive"))
        LocationTrace.record(context,id,"location_admitted")
        assertFalse(LocationTrace.snapshot(context,id)!!.getJSONObject("summary").has("provider_state"))
        LocationTrace.record(context,id,"origin_confirmed")
        LocationTrace.record(context,id,"policy_reset",JSONObject().put("reason","recovery_observation_gap"))
        val summary=LocationTrace.snapshot(context,id)!!.getJSONObject("summary")
        assertFalse(summary.getBoolean("origin_confirmed")); assertFalse(summary.has("last_admitted_at"))
    }

    @Test fun snapshotsUseExistingJournalAndOfflineUpdatesNeverRewriteInFlightSequence(){
        val id=ContextSensingTestFixtures.seedPlan();val store=ConditionalRuntime.store(context)
        LocationTrace.record(context,id,"location_rejected",JSONObject().put("reason","stale"))
        LocationTrace.flush(context,store)
        val first=store.pendingReports().single{it.kind=="diagnostic"}
        ContextSensingTestFixtures.advanceClock(10_000)
        LocationTrace.record(context,id,"geofence_callback",JSONObject().put("callback","enter"))
        LocationTrace.flush(context,store)
        val still=store.pendingReports().single{it.kind=="diagnostic"}
        assertEquals(first.sequence,still.sequence); assertEquals(first.payload.toString(),still.payload.toString())
        store.acknowledge(id,first.sequence);LocationTrace.flush(context,store)
        assertFalse(store.pendingReports().any { it.kind == "diagnostic" })
        ContextSensingTestFixtures.advanceClock(15 * 60_000L)
        LocationTrace.flush(context,store)
        val next=store.pendingReports().single{it.kind=="diagnostic"}
        assertTrue(next.sequence>first.sequence);assertEquals(1,next.payload.getJSONObject("summary").getInt("callbacks"))
        assertFalse(store.get(id)!!.consumed);assertNull(store.dispatch(id))
    }

    @Test fun clockRollbackStartsNewDiagnosticCoverageAndDoesNotSuppressUpload(){
        val id=ContextSensingTestFixtures.seedPlan();val store=ConditionalRuntime.store(context)
        LocationTrace.record(context,id,"origin_confirmed");LocationTrace.flush(context,store)
        val first=store.pendingReports().single{it.kind=="diagnostic"};store.acknowledge(id,first.sequence)
        val earlier=ContextClock.wall()-3_600_000;ContextClock.wallSource={earlier}
        LocationTrace.record(context,id,"location_rejected",JSONObject().put("reason","future"));LocationTrace.flush(context,store)
        val next=store.pendingReports().single{it.kind=="diagnostic"}
        assertEquals(earlier,next.payload.getLong("started_at"));assertEquals(earlier,next.payload.getLong("updated_at"))
        assertEquals(1,next.payload.getJSONArray("records").length())
    }

    @Test fun transportCapsLargeSnapshotsWithoutSkippingCausalSequence(){
        val rows=(1..5).map{SqliteConditionalStore.Report("plan",it.toLong(),"grant","diagnostic",1,"hash",
            JSONObject().put("fixture","a".repeat(10_000)),"2026-11-30T00:00:00Z")}
        val batch=ConditionalProtocol.boundedReportBatch(rows)
        assertEquals(listOf(1L,2L),batch.map{it.sequence})
        assertTrue(ConditionalProtocol.reportBody(batch).toByteArray().size<=24_576)
        assertEquals(listOf(3L,4L),ConditionalProtocol.boundedReportBatch(rows.drop(batch.size)).map{it.sequence})
    }

    @Test fun corruptedDiagnosticNeverConsumesSequenceOrBlocksNextValidReport(){
        val id=ContextSensingTestFixtures.seedPlan();val store=ConditionalRuntime.store(context)
        LocationTrace.record(context,id,"origin_confirmed")
        val poisoned=LocationTrace.snapshot(context,id)!!
        poisoned.getJSONObject("summary").put("latitude",40.0)
        assertFalse(LocationTrace.validSnapshot(poisoned))
        context.getSharedPreferences(LocationTrace.PREFS,0).edit().putString(id,poisoned.toString()).commit()
        LocationTrace.flush(context,store)
        assertEquals(listOf("applied"),store.pendingReports().map{it.kind})
        LocationTrace.record(context,id,"geofence_callback",JSONObject().put("callback","enter"))
        val recovered=LocationTrace.snapshot(context,id)!!
        assertTrue(LocationTrace.validSnapshot(recovered));LocationTrace.flush(context,store)
        assertEquals(listOf(1L,2L),store.pendingReports().map{it.sequence})
    }

    @Test fun malformedPreferencesCannotBreakLocationAdmission(){
        val id=ContextSensingTestFixtures.seedPlan()
        context.getSharedPreferences(LocationTrace.PREFS,0).edit().putString(id,"{\"summary\":7,\"records\":null}").commit()
        LocationTrace.record(context,id,"location_rejected",JSONObject().put("reason","missing_accuracy"))
        assertTrue(LocationTrace.validSnapshot(LocationTrace.snapshot(context,id)!!))
    }

    @Test fun schemaCannotBeCoercedAndFixFreshnessUsesSamplingTime(){
        val id=ContextSensingTestFixtures.seedPlan();val sampled=ContextClock.wall()-80_000L
        LocationTrace.record(context,id,"location_admitted",JSONObject().put("fix_at",sampled).put("delay_ms",80_000))
        val snapshot=LocationTrace.snapshot(context,id)!!
        assertEquals(sampled,snapshot.getJSONObject("summary").getLong("last_admitted_at"))
        assertTrue(LocationTrace.validSnapshot(snapshot))
        // Optional cross-runtime contract evidence; contains only synthetic diagnostic fields.
        System.getenv("ALARM_TRACE_FIXTURE_DIR")?.let{dir->
            java.io.File(dir,"android-location-trace.json").writeText(snapshot.toString())
        }
        snapshot.put("schema","1");assertFalse(LocationTrace.validSnapshot(snapshot))
        snapshot.put("schema",1.5);assertFalse(LocationTrace.validSnapshot(snapshot))
    }
}
