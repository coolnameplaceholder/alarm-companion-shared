package com.openai.alarmcompanion.platform.context

import android.app.Application
import android.location.Location
import android.os.SystemClock
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.core.context.*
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
import java.util.UUID

/** Synthetic fused fixes + the actual durable coordinator; no platform alarm/audio. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application=Application::class)
class PlaceCrossingDeliveryTest {
    private val context get()=ContextSensingTestFixtures.context
    private val placeId="11111111-1111-4111-8111-111111111111"
    private val commands=mutableListOf<ScheduleAlarmCommand>()
    private val sink=object:ContextAlarmSink {
        override fun current(alarmId:String):AlarmRecord?=null
        override fun exactReady()=true
        override fun schedule(command:ScheduleAlarmCommand):DeviceMutationResult {
            commands+=command
            return DeviceMutationResult(DeviceMutationStatus.ARMED,command.alarmId,command.revision)
        }
        override fun cancel(command:CancelAlarmCommand)=DeviceMutationResult(DeviceMutationStatus.CANCELED,command.alarmId,command.revision)
    }
    @Before fun setup(){
        ContextSensingTestFixtures.reset();commands.clear()
        ContextOutputRelease.testGate=ContextReleaseGate(false,true,setOf(placeId))
        ConditionalRuntime.alarmSinkFactory={sink}
    }
    @After fun cleanup(){ContextSensingTestFixtures.reset();ContextSensingTestFixtures.restoreClock()}
    private fun create(kind:String,calibrated:Boolean=true,windows:JSONObject=JSONObject().put("kind","always")):String {
        val place=JSONObject().put("place_id",placeId).put("revision",1).put("alias","fixture")
            .put("category","property").put("calibration_status",if(calibrated)"calibrated" else "uncalibrated")
            .put("center",JSONObject().put("latitude",0).put("longitude",0))
            .put("radius_m",100).put("confirmation_radius_m",20).put("outer_margin_m",30)
        val id=ContextSensingTestFixtures.seedPlan(mode="live",delivery="no_urgency",place=place,windows=windows,
            condition=JSONObject().put("kind",kind).put("place",placeId).put("place_revision",1))
        ConditionalRuntime.coordinator(context).tick()
        return id
    }
    private fun fix(inside:Boolean,advance:Long=0,accuracy:Float=5f){
        if(advance>0)ContextSensingTestFixtures.advanceClock(advance)
        val location=Location("fixture").apply{
            latitude=0.0;longitude=if(inside)0.0 else .001
            this.accuracy=accuracy;elapsedRealtimeNanos=SystemClock.elapsedRealtime()*1_000_000L
        }
        ContextConfirmationService.observe(context,location)
    }
    @Test fun arrivalCommitsOnceAndReloadAndRecoveryCannotReplay(){
        val id=create("place_enter")
        fix(false);fix(false,30_000);fix(true,15_000,100f);fix(true,15_000);fix(true,5_000);fix(true,10_000)
        assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
        assertEquals(AlarmMode.VIBRATE,commands.single().mode)
        ConditionalRuntime.coordinator(context).recoverGeneration()
        fix(true,30_000);ConditionalRuntime.coordinator(context).drainDispatch()
        assertEquals(1,commands.size)
    }
    @Test fun walkingDepartureUsesSameOnceOnlyDurableDispatch(){
        val id=create("place_exit")
        fix(true);fix(true,30_000);fix(true,15_000,100f);fix(false,15_000);fix(false,30_000)
        assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
        assertEquals(ContextIdentity.activationId(id),commands.single().alarmId)
        fix(false,1);assertEquals(1,commands.size)
    }
    @Test fun startingOnDestinationSideAndInaccurateFixesNeverFire(){
        create("place_enter")
        fix(true);fix(true,5_000);fix(true,10_000);assertTrue(commands.isEmpty())
        fix(false,30_000);fix(false,30_000);fix(true,30_000,100f);fix(true,5_000,100f);fix(true,10_000,100f)
        assertTrue(commands.isEmpty())
    }
    @Test fun poorAccuracyInterruptsArrivalDwellUntilThreeNewFixes(){
        val id=create("place_enter")
        fix(false);fix(false,30_000)
        fix(true,15_000);fix(true,5_000);fix(true,5_000,100f);fix(true,5_000)
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
        fix(true,5_000);fix(true,10_000)
        assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
        assertEquals(1,commands.size)
    }
    @Test fun planCreatedMidCrossingDoesNotBorrowAnotherPlansOutsideDwell(){
        val observed=create("place_enter")
        fix(false);fix(false,30_000)
        val new=create("place_enter")
        fix(true,15_000);fix(true,5_000);fix(true,10_000)
        assertTrue(ConditionalRuntime.store(context).get(observed)!!.consumed)
        assertFalse(ConditionalRuntime.store(context).get(new)!!.consumed)
        assertEquals(ContextIdentity.activationId(observed),commands.single().alarmId)
    }
    @Test fun fifteenSecondDepartureCommitsOnceAndRetainsFiveSecondAlarmHandoff(){
        val id=create("place_exit")
        fix(true);fix(true,30_000);fix(false,15_000);fix(false,14_999)
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
        assertTrue(commands.isEmpty())
        fix(false,1)
        assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
        val dispatch=ConditionalRuntime.store(context).dispatch(id)!!
        assertEquals(5_000L,dispatch.fireAt-dispatch.qualifiedAt)
        assertEquals(AlarmMode.VIBRATE,commands.single().mode)
        ConditionalRuntime.coordinator(context).recoverGeneration()
        fix(false,15_000);ConditionalRuntime.coordinator(context).drainDispatch()
        assertEquals(1,commands.size)
    }
    @Test fun recoveryRequiresNewBaselineAndCannotInventDeparture(){
        val id=create("place_exit")
        fix(true);fix(true,30_000)
        ConditionalRuntime.coordinator(context).recoverGeneration()
        fix(false,30_000);fix(false,30_000)
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed);assertTrue(commands.isEmpty())
    }
    @Test fun canceledCrossingNeverSchedules(){
        val id=create("place_exit");fix(true);fix(true,30_000)
        val old=ConditionalRuntime.store(context).get(id)!!
        val row=JSONObject().put("plan_id",id).put("desired_revision",2).put("definition_hash",old.hash)
            .put("grant_id",old.grantId).put("device_id",old.deviceId).put("definition_json",old.definitionJson).put("canceled",true)
        val desired=ConditionalProtocol.desired(JSONObject().put("version","1").put("plans",JSONArray().put(row)).toString()).plans.single()
        ConditionalRuntime.coordinator(context).apply(desired)
        fix(false,30_000);fix(false,30_000)
        assertTrue(commands.isEmpty());assertTrue(ConditionalRuntime.store(context).get(id)!!.canceled)
    }
    @Test fun uncalibratedPlaceCannotEmitEvenIfDesiredArrivesAsLive(){
        create("place_exit",calibrated=false)
        fix(true);fix(true,30_000);fix(true,15_000,100f);fix(false,15_000);fix(false,30_000)
        assertTrue(commands.isEmpty())
    }
    private fun window(startDelta:Long,endDelta:Long,recurring:Boolean=false):JSONObject {
        val start=java.time.Instant.ofEpochMilli(ContextClock.wall()+startDelta).atZone(java.time.ZoneOffset.UTC)
        val end=java.time.Instant.ofEpochMilli(ContextClock.wall()+endDelta).atZone(java.time.ZoneOffset.UTC)
        val w=JSONObject().put("kind",if(recurring)"recurring" else "once")
            .put("start",start.toLocalTime().withSecond(0).withNano(0).toString()).put("end",end.toLocalTime().withSecond(0).withNano(0).toString())
        if(recurring)w.put("start_date",start.toLocalDate().toString()).put("recurrence",JSONObject().put("kind","daily")).put("dst",JSONObject().put("gap","skip_occurrence").put("overlap","earlier_offset"))
        else w.put("date",start.toLocalDate().toString())
        return w
    }
    @Test fun timedArrivalAndRecurringWindowCommitOnlyOnceAfterRealCrossing(){
        for(recurring in listOf(false,true)) {
            val id=create("place_enter",windows=window(-60_000,600_000,recurring))
            fix(false);fix(false,30_000);fix(true,15_000);fix(true,5_000);fix(true,10_000)
            assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
            val count=commands.size
            ContextSensingTestFixtures.advanceClock(86_400_000)
            ConditionalRuntime.coordinator(context).recoverGeneration()
            fix(false);fix(false,30_000);fix(true,15_000);fix(true,5_000);fix(true,10_000)
            assertEquals(count,commands.size)
        }
    }
    @Test fun arrivingBeforeWindowDoesNotBecomeArrivalAtWindowOpen(){
        val id=create("place_enter",windows=window(180_000,600_000))
        fix(false);fix(false,30_000);fix(true,15_000);fix(true,5_000);fix(true,10_000)
        assertTrue(commands.isEmpty())
        ContextSensingTestFixtures.advanceClock(180_000)
        ConditionalRuntime.coordinator(context).tick()
        fix(true);fix(true,5_000);fix(true,10_000)
        assertFalse(ConditionalRuntime.store(context).get(id)!!.consumed)
        fix(false,15_000);fix(false,30_000);fix(true,15_000);fix(true,5_000);fix(true,10_000)
        assertTrue(ConditionalRuntime.store(context).get(id)!!.consumed)
        assertEquals(1,commands.size)
    }
    @Test fun windowExpiryCannotFireOrRearmAfterRestart(){
        val id=create("place_exit",windows=window(-60_000,120_000))
        fix(true);fix(true,30_000)
        ContextSensingTestFixtures.advanceClock(180_000)
        fix(false);fix(false,30_000)
        ConditionalRuntime.coordinator(context).tick()
        assertEquals(ContextState.EXHAUSTED,ConditionalRuntime.store(context).get(id)!!.cursor.state)
        ConditionalRuntime.coordinator(context).recoverGeneration()
        fix(true,30_000);fix(true,30_000);fix(false,15_000);fix(false,15_000)
        assertTrue(commands.isEmpty())
    }

}
