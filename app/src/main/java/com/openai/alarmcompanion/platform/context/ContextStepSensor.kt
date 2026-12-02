package com.openai.alarmcompanion.platform.context

import android.content.Context
import android.hardware.*
import android.os.*
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal interface StepSensorBackend {
    val available:Boolean
    val wakeUp:Boolean?
    fun start(observation:(Long,Float)->Unit):Boolean
    fun stop()
}

private class AndroidStepSensorBackend(c:Context):StepSensorBackend {
    private val manager=c.getSystemService(SensorManager::class.java)
    private val sensor=manager?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR,true)?:manager?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
    override val available get()=sensor!=null
    override val wakeUp get()=sensor?.isWakeUpSensor
    private var listener:SensorEventListener?=null
    private var thread:HandlerThread?=null
    override fun start(observation:(Long,Float)->Unit):Boolean {
        val selected=sensor?:return false
        val worker=HandlerThread("condition-step-events").also{it.start()};thread=worker
        val next=object:SensorEventListener {
            override fun onAccuracyChanged(sensor:Sensor?,accuracy:Int){}
            override fun onSensorChanged(event:SensorEvent){observation(event.timestamp/1_000_000L,event.values.firstOrNull()?:Float.NaN)}
        };listener=next
        return manager!!.registerListener(next,selected,SensorManager.SENSOR_DELAY_NORMAL,0,Handler(worker.looper))
    }
    override fun stop(){listener?.let{manager?.unregisterListener(it)};listener=null;thread?.quitSafely();thread=null}
}

/** Shared low-power hardware listener. Never samples accelerometer/GPS or holds a wake lock. */
object ContextStepSensor {
    internal var backendFactory:((Context)->StepSensorBackend)?=null
    internal var serviceReady:()->Boolean={ContextVerificationService.running}
    private var backend:StepSensorBackend?=null
    private var registeredGeneration:Long?=null
    private fun prefs(c:Context)=c.getSharedPreferences("context_steps_v1",Context.MODE_PRIVATE)
    private fun kind(c:Context,row:com.openai.alarmcompanion.data.SqliteConditionalStore.StoredPlan)=runCatching{
        val ordinal=if(ContextConditionTest.isWaiting(c,row.planId))ContextConditionTest.session(c,row.planId)!!.getInt("stage")else row.cursor.stageOrdinal
        JSONObject(row.definitionJson).getJSONArray("stages").getJSONObject(ordinal).getJSONObject("condition").getString("kind")
    }.getOrNull()
    fun wanted(c:Context):Boolean=runCatching{
        ContextSensorRegistry.hasActivityPermission(c)&&ConditionalRuntime.store(c).all().any{r->
            !r.consumed&&!r.canceled&&ContextSensorRegistry.eligibleMode(r.mode,r.definitionJson)&&
                ((kind(c,r)=="walking_start"&&r.cursor.state==ContextState.ELIGIBLE&&!ContextSensorRegistry.isPaused(c,r.planId)&&ContextSensorRegistry.sensingEnabled(c))||
                    (ContextConditionTest.isWaiting(c,r.planId)&&kind(c,r) in setOf("walking_start","sustained_activity")))
        }
    }.getOrDefault(false)
    fun available(c:Context):Boolean {
        val b=backend?: (backendFactory?.invoke(c)?:AndroidStepSensorBackend(c))
        prefs(c).edit().putBoolean("available",b.available).apply()
        b.wakeUp?.let{prefs(c).edit().putBoolean("wake_up",it).apply()}?:prefs(c).edit().remove("wake_up").apply()
        return b.available
    }
    /** Called by the health foreground service, not by a background sensor callback. */
    @Synchronized fun reconcile(c:Context){
        if(!serviceReady()||!wanted(c)){stop(c);return}
        val generation=ContextSensorRegistry.registrationGeneration(c)
        if(registeredGeneration==generation)return
        stop(c)
        val next=backendFactory?.invoke(c)?:AndroidStepSensorBackend(c);backend=next
        val p=prefs(c);p.edit().putBoolean("available",next.available).putString("registration","requested").apply()
        next.wakeUp?.let{p.edit().putBoolean("wake_up",it).apply()}?:p.edit().remove("wake_up").apply()
        if(!next.available){p.edit().putString("registration","off").apply();return}
        val boot=ContextSensorRegistry.boot(c)
        registeredGeneration=generation
        val success=runCatching{next.start{elapsed,value->ContextStepPipeline.accept(c,generation,boot,elapsed,value)}}.getOrDefault(false)
        p.edit().putString("registration",if(success)"registered"else "failed").apply()
        if(!success){next.stop();backend=null;registeredGeneration=null}
        ContextReceiptWake.enqueue(c)
    }
    @Synchronized fun stop(c:Context){backend?.stop();backend=null;registeredGeneration=null;prefs(c).edit().putString("registration","off").apply()}
    fun received(c:Context,elapsed:Long,reason:String?=null){
        val p=prefs(c);val edit=p.edit()
        val key=if(reason==null)"events_received"else "rejected_events"
        edit.putLong(key,(p.getLong(key,0)+1).coerceAtMost(1_000_000))
        if(reason!=null)edit.putString("last_rejection",reason)
        else {val age=SystemClock.elapsedRealtime()-elapsed;val epoch=ContextClock.wall()-age
            if(age in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS&&epoch in 0..253_402_300_799_999L)edit.putString("last_observed_at",Instant.ofEpochMilli(epoch).toString())}
        edit.apply()
    }
    fun snapshot(c:Context):String? {
        if(c.getSystemService(UserManager::class.java)?.isUserUnlocked!=true)return null
        val p=prefs(c);available(c)
        fun value(key:String)=p.getString(key,null)?:JSONObject.NULL
        return JSONObject().put("available",p.getBoolean("available",false)).put("wake_up",if(p.contains("wake_up"))p.getBoolean("wake_up",false)else JSONObject.NULL)
            .put("registration",p.getString("registration","off")).put("service",c.getSharedPreferences(ContextSensorRegistry.PREFS,0).getString("verification_service","off"))
            .put("events_received",p.getLong("events_received",0)).put("rejected_events",p.getLong("rejected_events",0))
            .put("last_observed_at",value("last_observed_at")).put("last_rejection",value("last_rejection")).toString()
    }
    internal fun reset(c:Context){stop(c);prefs(c).edit().clear().commit();backendFactory=null;serviceReady={ContextVerificationService.running}}
}

/** Deterministic hardware/fake seam. Actual native1.0 event only; no step-counter deltas. */
object ContextStepPipeline {
    fun accept(c:Context,registration:Long,boot:String,elapsed:Long,value:Float=1f){
        val received=SystemClock.elapsedRealtime()
        // Revocation can race a queued hardware event. Reconcile first; never consume on lost permission.
        if(!ContextSensorRegistry.hasActivityPermission(c)){
            ContextStepSensor.received(c,elapsed,"invalid_sample");ContextSensorRegistry.reconcile(c);return
        }
        val reject=when{
            registration!=ContextSensorRegistry.registrationGeneration(c)->"wrong_generation"
            boot!=ContextSensorRegistry.boot(c)->"wrong_boot"
            value!=1f||elapsed<0->"invalid_sample"
            elapsed>received->"future"
            received-elapsed>WalkingEpisode.MAX_DELIVERY_AGE_MS->"stale"
            else->null
        }
        if(reject!=null){ContextStepSensor.received(c,elapsed,reject);return}
        ContextStepSensor.received(c,elapsed)
        val rows=ConditionalRuntime.store(c).all().filter{!it.consumed&&!it.canceled&&ContextSensorRegistry.eligibleMode(it.mode,it.definitionJson)}
        for(row in rows){
            val testing=ContextConditionTest.isWaiting(c,row.planId)
            if(ContextSensorRegistry.isPaused(c,row.planId)&&!testing)continue
            val ordinal=if(testing)ContextConditionTest.session(c,row.planId)!!.getInt("stage")else row.cursor.stageOrdinal
            val stage=runCatching{JSONObject(row.definitionJson).getJSONArray("stages").getJSONObject(ordinal)}.getOrNull()?:continue
            if(stage.getJSONObject("condition").getString("kind")!="walking_start"&&!testing)continue
            val evidence=ContextEvidence(EvidenceKind.STEP,"android_step_detector",row.cursor.generation,row.cursor.bootId,elapsed,received,
                ContextClock.wall()-(received-elapsed),row.hash,stage.getString("stage_id"))
            if(testing)ContextConditionTest.acceptBatch(c,row.planId,listOf(evidence))else ConditionalRuntime.coordinator(c).acceptBatch(row.planId,listOf(evidence))
        }
        ContextSensorRegistry.reconcile(c)
        // Routine observations travel with the next sync. State transitions wake it directly.
    }
}
