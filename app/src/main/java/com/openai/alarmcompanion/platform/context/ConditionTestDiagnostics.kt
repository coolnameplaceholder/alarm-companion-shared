package com.openai.alarmcompanion.platform.context

import android.content.Context
import android.os.SystemClock
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** A received classification, not qualifying evidence or a location history. */
internal fun motionDiagnosticObservation(sample:MotionObservation):JSONObject? {
    val age=SystemClock.elapsedRealtime()-sample.elapsed
    // Invalid/future or older-than-a-day callbacks retain counters/rejections, not a fabricated time.
    if(sample.elapsed<0||age !in 0..86_400_000L)return null
    val observed=ContextClock.wall()-age
    if(observed !in 0..253_402_300_799_999L)return null
    return JSONObject().put("activity",sample.activity.name).put("confidence",sample.confidence)
        .put("observed_at",Instant.ofEpochMilli(observed).toString())
        .put("delay_ms",age.coerceIn(0,86_400_000L)).put("transition",sample.transition?:JSONObject.NULL)
        .apply{for((key,type)in listOf("walking" to ContextActivity.WALKING,"on_foot" to ContextActivity.ON_FOOT,"still" to ContextActivity.STILL))
            put(key,sample.confidences?.get(type)?.takeIf{it in 0..100}?:JSONObject.NULL)}
}

/** Last explicit test per plan, at most twenty plans and eight coarse motion observations.
 * Separate from the evidence journal so normal rearming cannot erase a failed test.
 * No locations, user text, exception messages, credentials or sensor identifiers. */
object ConditionTestDiagnostics {
    private fun prefs(c:Context)=c.getSharedPreferences("context_test_diagnostics_v1",Context.MODE_PRIVATE)
    fun read(c:Context,id:String):JSONObject?=prefs(c).getString(id,null)?.let{runCatching{JSONObject(it)}.getOrNull()}
    @Synchronized private fun change(c:Context,id:String,block:(JSONObject)->Unit){
        val o=read(c,id)?:return
        val session=ContextConditionTest.session(c,id)?:return
        if(o.optLong("started_elapsed")!=session.optLong("started")||session.optString("state")!="waiting")return
        block(o);prefs(c).edit().putString(id,o.toString()).commit()
    }
    @Synchronized fun begin(c:Context,id:String,s:JSONObject){
        val o=JSONObject().put("started_elapsed",s.getLong("started")).put("started_at",Instant.ofEpochMilli(s.getLong("started_at")).toString())
            .put("state","waiting").put("ended_at",JSONObject.NULL).put("raw_received",0).put("transitions_received",0)
            .put("evidence_admitted",0).put("evidence_rejected",0).put("last_rejection",JSONObject.NULL)
            .put("progress_seconds",0).put("decision","no_recent_data").put("observations",JSONArray())
        registration(c,o)
        val stored=ConditionalRuntime.store(c).get(id)
        if(stored!=null&&runCatching{JSONObject(stored.definitionJson).getJSONArray("stages").getJSONObject(s.getInt("stage")).getJSONObject("condition").getString("kind")=="walking_start"}.getOrDefault(false))
            o.put("walking_detection","first_detected").put("progress_steps",0)
        val p=prefs(c);val edit=p.edit().putString(id,o.toString())
        p.all.keys.filter{it!=id}.sortedByDescending{read(c,it)?.optString("started_at")}.drop(19).forEach{edit.remove(it)}
        edit.commit()
    }
    private fun registration(c:Context,o:JSONObject){
        val p=c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE)
        o.put("raw_registration",p.getString("raw_status","off")).put("transition_registration",p.getString("transition_status","off"))
            .put("registration_generation",p.getLong("registration_generation",0)).put("service",p.getString("verification_service","off"))
            .put("activity_permission",ContextSensorRegistry.hasActivityPermission(c))
        val until=p.getLong("verify_until",0)
        o.put("verification_until",if(until>SystemClock.elapsedRealtime())Instant.ofEpochMilli(ContextClock.wall()+until-SystemClock.elapsedRealtime()).toString()else JSONObject.NULL)
    }
    fun registrations(c:Context){
        ConditionalRuntime.store(c).tests().filter{it.second.optString("state")=="waiting"}.forEach{(id,_)->change(c,id){registration(c,it)}}
    }
    fun observation(c:Context,id:String,sample:MotionObservation)=change(c,id){o->
        val field=if(sample.transition==null)"raw_received" else "transitions_received";o.put(field,o.optLong(field)+1)
        val event=motionDiagnosticObservation(sample)?:return@change
        val old=o.getJSONArray("observations");val next=JSONArray()
        for(i in maxOf(0,old.length()-7) until old.length())next.put(old.getJSONObject(i))
        next.put(event);o.put("observations",next)
    }
    fun evidence(c:Context,id:String,admitted:Boolean,reason:String?=null)=change(c,id){o->
        val key=if(admitted)"evidence_admitted" else "evidence_rejected";o.put(key,o.optLong(key)+1)
        if(!admitted)o.put("last_rejection",reason?:"invalid_sample")
    }
    fun progress(c:Context,id:String,p:WalkingProgress?)=change(c,id){o->
        o.put("progress_seconds",maxOf(o.optInt("progress_seconds"),p?.seconds?:0)).put("decision",p?.reason?:"ready")
        if(o.optString("walking_detection")=="first_detected")o.put("progress_steps",maxOf(o.optInt("progress_steps"),p?.steps?:0).coerceIn(0,3))
    }
    /** Called before clearing evidence or changing the ordinary plan generation. */
    @Synchronized fun finish(c:Context,id:String,state:String,reason:String?=null){
        val o=read(c,id)?:return
        registration(c,o);o.put("state",state).put("ended_at",Instant.ofEpochMilli(ContextClock.wall()).toString())
        if(reason!=null)o.put("decision",reason)
        prefs(c).edit().putString(id,o.toString()).commit()
    }
    fun snapshot(c:Context,id:String):JSONObject?=read(c,id)?.apply{
        remove("started_elapsed")
        ContextConditionTest.session(c,id)?.let{put("state",it.optString("state"))}
    }
    fun service(c:Context,state:String){
        require(state in setOf("off","requested","running","failed"))
        c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE).edit().putString("verification_service",state).apply()
        registrations(c)
    }
}
