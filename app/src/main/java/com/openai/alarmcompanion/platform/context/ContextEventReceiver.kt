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
        // Daily children use only location evidence. Shared activity cues below still guide the location watch.
        val rows=ConditionalRuntime.store(c).all().filter{
            !it.canceled&&!it.consumed&&
                runCatching{!JSONObject(it.definitionJson).has("daily_cycle")}.getOrDefault(true)&&
                ContextSensorRegistry.eligibleMode(it.mode,it.definitionJson)
        }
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
        if(ContextSensorRegistry.needsLocation(c))fresh.maxByOrNull{it.elapsed}?.let{ContextConfirmationService.motion(it)}
        if(fresh.any{it.transition==null})ContextSensorRegistry.freshActivity(c,registration,received)
        val activityStart=observations.any{it.transition=="enter"&&it.activity in setOf(ContextActivity.WALKING,ContextActivity.IN_VEHICLE)&&received-it.elapsed in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS}
        val rawCue=fresh.any{it.transition==null&&((it.activity==ContextActivity.WALKING&&it.confidence>=50)||
            (it.activity==ContextActivity.ON_FOOT&&it.confidence>=70)||(it.activity==ContextActivity.IN_VEHICLE&&it.confidence>=80))}
        if((activityStart||rawCue) && ContextSensorRegistry.sensingEnabled(c))ContextSensorRegistry.beginVerification(c)
        else ContextSensorRegistry.reconcile(c)
        if(ContextSensorRegistry.needsLocation(c)&&observations.any{it.activity in setOf(ContextActivity.WALKING,ContextActivity.IN_VEHICLE)&&received-it.elapsed in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS})ContextSensorRegistry.requestBaseline(c)
        // Routine observations travel with the next sync. State transitions wake it directly.
    }
}

class ContextEventReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent){
        val action=intent.action ?: return
        if(action !in setOf(ContextSensorRegistry.ACTION_ACTIVITY, ContextSensorRegistry.ACTION_GEOFENCE,
                ContextSensorRegistry.ACTION_PASSIVE_LOCATION)||!ContextSensorRegistry.sensingEnabled(context))return
        val token=intent.data?.pathSegments?.firstOrNull() ?: return
        val pending=goAsync()
        executor.execute{try{
            if(action==ContextSensorRegistry.ACTION_ACTIVITY){
                val registration=token.toLongOrNull() ?: return@execute
                if(registration!=ContextSensorRegistry.registrationGeneration(context)){
                    ContextActivityPipeline.accept(context,registration,emptyList());ContextDiagnostics.event(context,"old_registration_callback");return@execute
                }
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
                val transitions=observations.filter{it.transition!=null && SystemClock.elapsedRealtime()-it.elapsed in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS}
                if(transitions.isNotEmpty()) ContextConfirmationService.start(context,"activity_transition",moving=transitions.any{
                    it.transition=="enter" && it.activity in setOf(ContextActivity.WALKING,ContextActivity.RUNNING,ContextActivity.IN_VEHICLE)
                },eventElapsed=transitions.maxOf{it.elapsed})
            }else if(action==ContextSensorRegistry.ACTION_GEOFENCE){
                val registration=token.toLongOrNull() ?: return@execute
                if(intent.data?.authority!="place-registration")return@execute
                val event=GeofencingEvent.fromIntent(intent) ?: return@execute
                if(event.hasError()) ContextGeofences.failureFromCallback(context,registration,event.errorCode)
                else ContextGeofencePipeline.accept(context, registration, event.geofenceTransition,
                    event.triggeringGeofences.orEmpty().map{it.requestId}.toSet(), event.triggeringLocation)
            }else if(ContextLocationFallback.accepts(context,token)){
                ConditionalRuntime.coordinator(context).tick()
                LocationResult.extractResult(intent)?.locations?.forEach{ContextConfirmationService.observe(context,it,"passive")}
            }
        }catch(_:Exception){ContextDiagnostics.event(context,if(action==ContextSensorRegistry.ACTION_ACTIVITY)"activity_callback_failed" else "location_callback_failed")}
        finally{pending.finish()}}
    }
    private fun kind(value:Int)=when(value){DetectedActivity.WALKING->ContextActivity.WALKING;DetectedActivity.ON_FOOT->ContextActivity.ON_FOOT;DetectedActivity.STILL->ContextActivity.STILL;DetectedActivity.RUNNING->ContextActivity.RUNNING;DetectedActivity.IN_VEHICLE->ContextActivity.IN_VEHICLE;else->ContextActivity.UNKNOWN}
    companion object{private val executor=Executors.newSingleThreadExecutor()}
}

internal object ContextGeofencePipeline {
    fun accept(c:Context, registration:Long, transition:Int, ids:Set<String>, fix:android.location.Location?) {
        val fields=JSONObject().put("source","geofence").put("generation",registration)
        if(!ContextGeofences.current(c,registration)) {
            LocationTrace.recordAll(c,"geofence_callback",fields.put("reason","wrong_generation"));return
        }
        val direction=when(transition) {
            Geofence.GEOFENCE_TRANSITION_ENTER->"enter"
            Geofence.GEOFENCE_TRANSITION_EXIT->"exit"
            Geofence.GEOFENCE_TRANSITION_DWELL->"dwell"
            else->null
        }
        if(direction==null) {
            LocationTrace.recordAll(c,"geofence_callback",fields.put("reason","invalid_transition"));return
        }
        val targets=ContextGeofences.matchingTargets(c,ids)
        if(targets.isEmpty()) {
            LocationTrace.recordAll(c,"geofence_callback",fields.put("callback",direction).put("reason","unknown_fence"));return
        }
        if(!ContextSensorRegistry.hasLocationPermission(c))return
        // Android may deliver the transition before the inexact eligibility wake.
        ConditionalRuntime.coordinator(c).tick()
        targets.filter{it.crossing}.forEach{target->
            LocationTrace.record(c,target.row.planId,"geofence_callback",fields.put("callback",direction).put("result","received"))
        }
        ContextConfirmationService.start(c,"geofence",ids,direction,
            eventElapsed=fix?.elapsedRealtimeNanos?.div(1_000_000) ?: SystemClock.elapsedRealtime())
        if(fix!=null) ContextConfirmationService.observe(c,fix,"geofence",ids)
    }
}
