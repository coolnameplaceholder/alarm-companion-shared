package com.openai.alarmcompanion.platform.context

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.google.android.gms.location.*
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONObject
import java.util.concurrent.Executors

data class MotionObservation(val elapsed:Long,val activity:ContextActivity,val confidence:Int,val transition:String?=null,
    val confidences:Map<ContextActivity,Int>?=null)

/** 21.3.0 compatibility adapter: its public extractResult returns only the last
 * item of this SDK batch. Isolate the pinned wire format and retain public fallback. */
object ActivityResultBatch {
    internal const val EXTRA="com.google.android.location.internal.EXTRA_ACTIVITY_RESULT_LIST"
    fun extract(intent:Intent):List<ActivityRecognitionResult> {
        val batch=runCatching {
            @Suppress("DEPRECATION") val encoded=intent.getSerializableExtra(EXTRA) as? ArrayList<*>
            if(encoded==null||encoded.size !in 1..256) null else
                SafeParcelableSerializer.deserializeIterableFromIntentExtra(intent,EXTRA,ActivityRecognitionResult.CREATOR)
        }.getOrNull()
        return batch ?: listOfNotNull(ActivityRecognitionResult.extractResult(intent))
    }
}

/** Shared production/fake seam. Admit the entire Android batch before reducing it. */
object ContextActivityPipeline {
    fun accept(context:Context,registration:Long,observations:List<MotionObservation>) {
        val c=context.applicationContext
        val rows=ConditionalRuntime.store(c).all().filter{ContextSensorRegistry.eligibleMode(it.mode,it.definitionJson)&&!it.canceled&&!it.consumed}
        val received=SystemClock.elapsedRealtime();val now=ContextClock.wall()
        if(registration!=ContextSensorRegistry.registrationGeneration(c)){
            rows.forEach{ContextDiagnostics.evidence(c,it.planId,false,"wrong_generation");if(ContextConditionTest.isWaiting(c,it.planId))ConditionTestDiagnostics.evidence(c,it.planId,false,"wrong_generation")};return
        }
        val p=c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE)
        if(p.getString("registration_boot","")!=ContextSensorRegistry.boot(c)){
            rows.forEach{ContextDiagnostics.evidence(c,it.planId,false,"wrong_boot");if(ContextConditionTest.isWaiting(c,it.planId))ConditionTestDiagnostics.evidence(c,it.planId,false,"wrong_boot")};return
        }
        for(row in rows){
            val testing=ContextConditionTest.isWaiting(c,row.planId)
            val ordinal=if(testing)ContextConditionTest.session(c,row.planId)!!.getInt("stage")else row.cursor.stageOrdinal
            val stage=runCatching{JSONObject(row.definitionJson).getJSONArray("stages").getJSONObject(ordinal).getString("stage_id")}.getOrNull()?:continue
            val evidence=observations.mapNotNull{sample->
                if(sample.confidence !in 0..100||sample.elapsed<0||sample.transition !in setOf(null,"enter","exit")||
                    (sample.transition!=null && sample.activity !in setOf(ContextActivity.WALKING,ContextActivity.STILL,ContextActivity.RUNNING,ContextActivity.IN_VEHICLE))){
                    ContextDiagnostics.evidence(c,row.planId,false,"invalid_sample");if(testing)ConditionTestDiagnostics.evidence(c,row.planId,false,"invalid_sample");return@mapNotNull null
                }
                val transition=sample.transition?.let{"${sample.activity.name}_${it.uppercase()}"}
                ContextDiagnostics.observation(c,row.planId,sample.activity,sample.confidence,sample.elapsed,transition,sample.confidences)
                if(testing)ConditionTestDiagnostics.observation(c,row.planId,sample)
                ContextEvidence(if(sample.transition==null)EvidenceKind.ACTIVITY else EvidenceKind.TRANSITION,
                    if(sample.transition==null)"gms_raw"else "gms_transition",row.cursor.generation,row.cursor.bootId,
                    sample.elapsed,received,now-(received-sample.elapsed),row.hash,stage,activity=sample.activity,confidence=sample.confidence,detail=sample.transition)
            }
            if(testing)ContextConditionTest.acceptBatch(c,row.planId,evidence)else ConditionalRuntime.coordinator(c).acceptBatch(row.planId,evidence)
        }
        val fresh=observations.filter{it.elapsed>=0&&it.confidence in 0..100&&received-it.elapsed in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS}
        if(fresh.any{it.transition==null})ContextSensorRegistry.freshActivity(c,registration,received)
        val activityStart=observations.any{it.transition=="enter"&&it.activity in setOf(ContextActivity.WALKING,ContextActivity.IN_VEHICLE)&&received-it.elapsed in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS}
        val rawCue=fresh.any{it.transition==null&&((it.activity==ContextActivity.WALKING&&it.confidence>=50)||
            (it.activity==ContextActivity.ON_FOOT&&it.confidence>=70)||(it.activity==ContextActivity.IN_VEHICLE&&it.confidence>=80))}
        if((activityStart||rawCue) && ContextSensorRegistry.sensingEnabled(c))ContextSensorRegistry.beginVerification(c)
        else ContextSensorRegistry.reconcile(c)
        if(ContextSensorRegistry.needsLocation(c)&&observations.any{it.activity in setOf(ContextActivity.WALKING,ContextActivity.IN_VEHICLE)&&received-it.elapsed in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS})ContextSensorRegistry.requestBaseline(c)
        ContextReceiptWake.enqueue(c,force=false)
    }
}

class ContextEventReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent){
        if(intent.action !in setOf(ContextSensorRegistry.ACTION_ACTIVITY,ContextSensorRegistry.ACTION_GEOFENCE)||!ContextSensorRegistry.sensingEnabled(context))return
        val registration=intent.data?.pathSegments?.firstOrNull()?.toLongOrNull()?:return
        if(registration!=ContextSensorRegistry.registrationGeneration(context)){ContextActivityPipeline.accept(context,registration,emptyList());ContextDiagnostics.event(context,"old_registration_callback");return}
        val pending=goAsync()
        executor.execute{try{
            if(intent.action==ContextSensorRegistry.ACTION_ACTIVITY){
                val observations=mutableListOf<MotionObservation>()
                val results=ActivityResultBatch.extract(intent)
                for(result in results){
                    val confidence=result.probableActivities.groupBy{kind(it.type)}.mapValues{(_,v)->v.maxOf{it.confidence}}
                    val classification=ActivityClassification.select(confidence)
                    observations.add(MotionObservation(result.elapsedRealtimeMillis,classification.first,classification.second,confidences=confidence))
                }
                ActivityTransitionResult.extractResult(intent)?.transitionEvents?.forEach{t->
                    observations.add(MotionObservation(t.elapsedRealTimeNanos/1_000_000L,kind(t.activityType),100,
                        if(t.transitionType==ActivityTransition.ACTIVITY_TRANSITION_ENTER)"enter"else "exit"))
                }
                if(observations.isNotEmpty())ContextActivityPipeline.accept(context,registration,observations)
                // Only transition callbacks supply the background-start exemption.
                if(ActivityTransitionResult.hasResult(intent)&&ContextSensorRegistry.needsLocation(context))startConfirmation(context)
            }else{
                val event=GeofencingEvent.fromIntent(intent)
                if(event?.hasError()==true)ContextDiagnostics.event(context,"geofence_callback_failed")
                else if(event!=null)startConfirmation(context)
            }
        }catch(_:Exception){ContextDiagnostics.event(context,"activity_callback_failed")}
        finally{pending.finish()}}
    }
    private fun kind(value:Int)=when(value){DetectedActivity.WALKING->ContextActivity.WALKING;DetectedActivity.ON_FOOT->ContextActivity.ON_FOOT;DetectedActivity.STILL->ContextActivity.STILL;DetectedActivity.RUNNING->ContextActivity.RUNNING;DetectedActivity.IN_VEHICLE->ContextActivity.IN_VEHICLE;else->ContextActivity.UNKNOWN}
    private fun startConfirmation(c:Context){
        if(!ContextSensorRegistry.hasLocationPermission(c)||!ContextSensorRegistry.needsLocation(c))return
        runCatching{c.startForegroundService(Intent(c,ContextConfirmationService::class.java))}.onFailure{ContextDiagnostics.event(c,"location_service_restricted")}
    }
    companion object{private val executor=Executors.newSingleThreadExecutor()}
}
