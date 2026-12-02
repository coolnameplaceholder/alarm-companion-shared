package com.openai.alarmcompanion.platform.context

import android.app.Application
import android.location.Location
import android.os.SystemClock
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import com.openai.alarmcompanion.reconcile.ConditionalProtocol
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class)
class DailyArrivalDeliveryTest {
    private val context get()=ContextSensingTestFixtures.context
    private val place="11111111-1111-4111-8111-111111111111"
    private val native get()=SqliteAlarmStore(AlarmDatabase.get(context))

    @Before fun setup() {
        ContextSensingTestFixtures.reset()
        ContextOutputRelease.testGate=ContextReleaseGate(false,true,setOf(place))
        ConditionalRuntime.alarmSinkFactory={
            object:ContextAlarmSink {
                override fun current(alarmId:String)=native.getAlarm(alarmId)
                override fun exactReady()=true
                override fun schedule(command:ScheduleAlarmCommand):DeviceMutationResult=error("Daily arrival must not create an alarm")
                override fun cancel(command:CancelAlarmCommand):DeviceMutationResult=error("No synthetic canonical cancel")
                override fun dailyAlarm(cycle:ContextDailyCycle)=native.dailyAlarm(cycle.alarmId,cycle.alarmRevision)
                override fun queueDailyArrival(cycle:ContextDailyCycle,qualifiedAt:Long)=native.qualifyDailyArrival(
                    cycle.alarmId,cycle.alarmRevision,cycle.alarm,qualifiedAt,qualifiedAt+5_000L)!=null
                override fun suppressDaily(cycle:ContextDailyCycle) =
                    native.suppressDailyAlarm(cycle.alarmId,cycle.alarmRevision,cycle.alarm)
            }
        }
    }

    @After fun cleanup() {
        ContextSensingTestFixtures.reset()
        ContextSensingTestFixtures.restoreClock()
    }

    private fun create(): ConditionalProtocol.Desired {
        val planId=UUID.randomUUID().toString()
        val alarmId=ContextIdentity.activationId(planId)
        val wall=ContextClock.wall()
        val start=Instant.ofEpochMilli(wall-60_000L).atZone(ZoneOffset.UTC).withSecond(0).withNano(0)
        val cutoff=start.plusMinutes(10)
        val windows=JSONObject().put("kind","once").put("date",start.toLocalDate().toString())
            .put("start",start.toLocalTime().toString()).put("end",cutoff.toLocalTime().toString())
        val daily=JSONObject().put("routine_id",UUID.randomUUID().toString()).put("cycle_date",start.toLocalDate().toString())
            .put("window_start_epoch_ms",start.toInstant().toEpochMilli()).put("cutoff_epoch_ms",cutoff.toInstant().toEpochMilli())
            .put("alarm_id",alarmId).put("alarm_revision",1)
        val condition=JSONObject().put("kind","place_enter").put("place",place).put("place_revision",1)
        val definition=JSONObject().put("schema","conditional_plan.v1").put("mode","live").put("timezone","UTC").put("label","Fixture")
            .put("delivery",JSONObject().put("alert_policy","vibrate"))
            .put("daily_cycle",daily).put("stages",JSONArray().put(JSONObject().put("stage_id","daily").put("condition",condition).put("windows",windows)))
        val row=JSONObject().put("plan_id",planId).put("desired_revision",1).put("definition_hash","a".repeat(64))
            .put("grant_id",UUID.randomUUID().toString()).put("device_id",UUID.randomUUID().toString()).put("definition_json",definition.toString())
        val saved=JSONObject().put("place_id",place).put("revision",1).put("alias","Fixture").put("category","property")
            .put("calibration_status","calibrated").put("center",JSONObject().put("longitude",0).put("latitude",0))
            .put("radius_m",100).put("confirmation_radius_m",20).put("outer_margin_m",30)
        ConditionalRuntime.store(context).putPlaces(listOf(saved))
        val snapshot=JSONObject().put("version","1").put("plans",JSONArray().put(row))
        val desired=ConditionalProtocol.desired(snapshot.toString()).plans.single()
        val cycle=desired.plan.dailyCycle!!
        native.persistSchedule(ScheduleAlarmCommand(alarmId,1,cycle.alarm.cutoffAtEpochMs,"UTC",
            "Fixture",AlarmMode.VIBRATE,null,dailyCycle=cycle.alarm),wall)
        native.markArmed(alarmId,1,wall)
        ConditionalRuntime.coordinator(context).apply(desired)
        ConditionalRuntime.coordinator(context).tick()
        return desired
    }

    private fun fix(inside:Boolean,advance:Long=0) {
        if (advance>0) ContextSensingTestFixtures.advanceClock(advance)
        ContextConfirmationService.observe(context,Location("fixture").apply {
            latitude=0.0;longitude=if(inside)0.0 else .001;accuracy=5f
            elapsedRealtimeNanos=SystemClock.elapsedRealtimeNanos()
        })
    }

    @Test fun earlyQualificationDoesNotConsumeUntilNativeWinsAndReconciliationBackfillsOnce() {
        val plan=create().plan
        val cycle=plan.dailyCycle!!
        fix(false); fix(false,30_000); fix(true,15_000); fix(true,5_000); fix(true,10_000)
        val control=ConditionalRuntime.store(context)
        assertFalse(control.get(plan.id)!!.consumed)
        val before=native.dailyAlarm(cycle.alarmId,1)!!
        assertNotNull(before.earlyFireAtEpochMs)
        assertTrue(control.pendingReports().none { it.kind in setOf("trigger","delivery","daily_completion") })
        val early=before.earlyFireAtEpochMs!!
        assertEquals(FireDecision.ALLOW,native.markDailyArrivalFiredIfCurrent(cycle.alarmId,1,early,early))
        ConditionalRuntime.coordinator(context).recoverGeneration()
        ConditionalRuntime.coordinator(context).dailyAlarmFired(cycle.alarmId)
        assertTrue(control.get(plan.id)!!.consumed)
        assertNull(control.dispatch(plan.id))
        val report=control.pendingReports().single { it.kind=="daily_completion" }.payload
        assertEquals("arrival",report.getString("outcome"))
        assertEquals(Instant.ofEpochMilli(before.qualifiedAtEpochMs!!).toString(),report.getString("qualified_at"))
    }

    @Test fun offlineCutoffWinnerSurvivesWindowExpiryAndHasNoArrivalEvidence() {
        val plan=create().plan
        val cycle=plan.dailyCycle!!
        val cutoff=cycle.alarm.cutoffAtEpochMs
        ContextSensingTestFixtures.advanceClock(cutoff-ContextClock.wall())
        ConditionalRuntime.coordinator(context).tick()
        assertEquals(ContextState.EXHAUSTED,ConditionalRuntime.store(context).get(plan.id)!!.cursor.state)
        assertEquals(FireDecision.ALLOW,native.markScheduledFireIfCurrent(cycle.alarmId,1,cutoff,cutoff))
        ConditionalRuntime.coordinator(context).recoverGeneration()
        val report=ConditionalRuntime.store(context).pendingReports().single { it.kind=="daily_completion" }.payload
        assertEquals("cutoff",report.getString("outcome"))
        assertFalse(report.has("qualified_at"))
    }
}
