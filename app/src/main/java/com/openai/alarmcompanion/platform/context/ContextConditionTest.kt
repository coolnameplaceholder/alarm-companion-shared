package com.openai.alarmcompanion.platform.context

import android.content.Context
import android.os.*
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalProtocol
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

fun interface ConditionTestHaptic { fun pulse(context:Context) }

/** Local, explicit test sessions. Never invoke an alarm coordinator/output driver. */
object ContextConditionTest {
    const val DURATION_MS=180_000L
    internal var haptic:ConditionTestHaptic=ConditionTestHaptic { c ->
        val vibrator=if(Build.VERSION.SDK_INT>=31)c.getSystemService(VibratorManager::class.java)?.defaultVibrator else c.getSystemService(Vibrator::class.java)
        vibrator?.vibrate(VibrationEffect.createOneShot(120,VibrationEffect.DEFAULT_AMPLITUDE))
    }
    fun session(c:Context,id:String)=ConditionalRuntime.store(c).test(id)
    fun evidenceKey(c:Context,id:String)=if(isWaiting(c,id))"test:${session(c,id)!!.getString("session_id")}"else id
    fun active(c:Context)=ConditionalRuntime.store(c).tests().any{it.second.optString("state")=="waiting" && it.second.optLong("until")>SystemClock.elapsedRealtime() && it.second.optString("boot")==ContextSensorRegistry.boot(c)}
    fun isWaiting(c:Context,id:String)=session(c,id)?.let{it.optString("state")=="waiting" && it.optLong("until")>SystemClock.elapsedRealtime() && it.optString("boot")==ContextSensorRegistry.boot(c)}?:false
    private fun plan(row:com.openai.alarmcompanion.data.SqliteConditionalStore.StoredPlan):ContextPlan = ConditionalProtocol.desired(JSONObject().put("version","1").put("plans",JSONArray().put(JSONObject().put("plan_id",row.planId).put("desired_revision",row.revision).put("definition_hash",row.hash).put("grant_id",row.grantId).put("device_id",row.deviceId).put("definition_json",row.definitionJson))).put("places",JSONArray()).toString()).plans.single().plan
    fun start(c:Context,id:String):Boolean {
        val prepared=synchronized(this) {
        val store=ConditionalRuntime.store(c);val row=store.get(id)?:return false
        if(row.consumed||row.canceled||!ContextSensorRegistry.eligibleMode(row.mode,row.definitionJson))return false
        val tested=runCatching{plan(row)}.getOrNull()?:return false
        if(tested.dailyCycle!=null)return false
        val stage=tested.stages.getOrNull(row.cursor.stageOrdinal)?:return false
        if(stage.condition.kind !in setOf(ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT) && !ContextSensorRegistry.hasActivityPermission(c))return false
        if(stage.condition.kind !in setOf(ContextKind.SUSTAINED_ACTIVITY,ContextKind.WALKING_START) && !ContextSensorRegistry.hasLocationPermission(c))return false
        store.tests().filter{it.second.optString("state")=="waiting"}.forEach{finish(c,it.first,"canceled")}
        val elapsed=SystemClock.elapsedRealtime();val now=ContextClock.wall();val sessionId=UUID.randomUUID().toString()
        val test=JSONObject().put("session_id",sessionId).put("state","waiting").put("revision",row.revision).put("hash",row.hash)
            .put("boot",ContextSensorRegistry.boot(c)).put("started",elapsed).put("started_at",now).put("until",elapsed+DURATION_MS)
            .put("stage",row.cursor.stageOrdinal).put("generation",row.cursor.generation+1)
        store.putTest(id,test)
        ConditionTestDiagnostics.begin(c,id,test)
        ContextDiagnostics.clearObservation(c,id)
        ContextDiagnostics.event(c,"condition_test_started")
        // Disables ordinary plan evaluation before any test evidence can arrive.
        ConditionalRuntime.coordinator(c).sensingReadiness(id,"condition_test_active",row.revision)
        ContextControlWake.schedule(c,now+DURATION_MS)
        true
        }
        if(!prepared)return false
        // Never acquire the registry lock while holding this session lock.
        ContextSensorRegistry.reconcile(c)
        val row=ConditionalRuntime.store(c).get(id)?:return false
        val condition=plan(row).stages[session(c,id)!!.getInt("stage")].condition
        if(condition.kind !in setOf(ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT) && !ContextSensorRegistry.beginVerification(c,manual=true)){
            finish(c,id,"expired","gap");ContextSensorRegistry.reconcile(c);return false
        }
        if(condition.kind !in setOf(ContextKind.SUSTAINED_ACTIVITY,ContextKind.WALKING_START) && ContextSensorRegistry.backendFactory==null)runCatching{
            c.startForegroundService(android.content.Intent(c,ContextConfirmationService::class.java))
        }.onFailure{ContextDiagnostics.event(c,"location_service_restricted")}
        return true
    }
    @Synchronized fun acceptBatch(c:Context,id:String,evidence:List<ContextEvidence>) {
        val store=ConditionalRuntime.store(c);val s=session(c,id)?:return
        if(!isWaiting(c,id)) { expire(c);return }
        val row=store.get(id)?:return
        if(row.canceled||row.consumed||row.revision!=s.getLong("revision")||row.hash!=s.getString("hash")){finish(c,id,"canceled");return}
        val base=plan(row);val stage=base.stages.getOrNull(s.getInt("stage"))?:return
        val now=ContextClock.wall();val elapsed=SystemClock.elapsedRealtime()
        val testPlan=base.copy(id=s.getString("session_id"),label="Condition test",notes=null,noteTitle=null,delivery="no_urgency",stages=listOf(stage.copy(ordinal=0,windows=ContextWindows.Always())))
        val cursor=ContextCursor(activationEpochMs=s.getLong("started_at"),activationElapsedMs=s.getLong("started"),generation=s.getLong("generation"),bootId=s.getString("boot"),state=ContextState.ELIGIBLE)
        val key="test:${s.getString("session_id")}";val admitted=mutableListOf<ContextEvidence>()
        for(e in evidence){
            val rejection=when{
                e.bootId!=cursor.bootId->"wrong_boot";e.generation!=row.cursor.generation->"wrong_generation"
                e.definitionHash!=row.hash||e.stageId!=stage.id->"wrong_stage"
                e.elapsedMs<cursor.activationElapsedMs->"before_activation";e.elapsedMs>elapsed->"future"
                elapsed-e.elapsedMs>WalkingEpisode.MAX_DELIVERY_AGE_MS->"stale";else->null
            }
            if(rejection!=null){ContextDiagnostics.evidence(c,id,false,rejection);ConditionTestDiagnostics.evidence(c,id,false,rejection);continue}
            val rewritten=e.copy(generation=cursor.generation)
            if(store.addEvidence(key,rewritten)){admitted.add(rewritten);ContextDiagnostics.evidence(c,id,true);ConditionTestDiagnostics.evidence(c,id,true)}else {ContextDiagnostics.evidence(c,id,false,"duplicate");ConditionTestDiagnostics.evidence(c,id,false,"duplicate")}
        }
        if(admitted.isEmpty())return
        val result=ConditionalReducer().reduce(testPlan,cursor,store.evidence(key),now,elapsed)
        ContextDiagnostics.progress(c,id,result.walking)
        ConditionTestDiagnostics.progress(c,id,result.walking)
        if(result.qualification!=null && store.claimTest(id,s.getString("session_id"),Instant.ofEpochMilli(now).toString())){
            // Claim precedes output: crash can miss a pulse; retries cannot produce a second.
            ConditionTestDiagnostics.finish(c,id,"succeeded")
            c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE).edit().putBoolean("test_finished",true).apply()
            runCatching{haptic.pulse(c)}.onFailure{ContextDiagnostics.event(c,"condition_test_haptic_failed")}
            store.clearEvidence(key)
            ContextDiagnostics.event(c,"condition_test_succeeded")
            ConditionalRuntime.coordinator(c).sensingReadiness(id,if(ContextSensorRegistry.optedIn(c))null else "sensing_opt_in_required",row.revision)
            ContextReceiptWake.enqueue(c)
        }
    }
    @Synchronized private fun finish(c:Context,id:String,state:String,reason:String?=null){
        val s=session(c,id)?:return;if(s.optString("state")!="waiting")return
        ConditionTestDiagnostics.finish(c,id,state,reason)
        c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE).edit().putBoolean("test_finished",true).apply()
        s.put("state",state);ConditionalRuntime.store(c).putTest(id,s)
        ConditionalRuntime.store(c).clearEvidence("test:${s.getString("session_id")}")
        ContextDiagnostics.event(c,"condition_test_$state")
        ContextReceiptWake.enqueue(c)
    }
    fun cancel(c:Context,id:String){finish(c,id,"canceled");ContextSensorRegistry.reconcile(c)}
    @Synchronized fun expire(c:Context):Boolean{
        var changed=false
        val now=SystemClock.elapsedRealtime()
        for((id,s)in ConditionalRuntime.store(c).tests())if(s.optString("state")=="waiting"){
            val row=ConditionalRuntime.store(c).get(id)
            val condition=runCatching{row?.let{plan(it).stages[s.getInt("stage")].condition}}.getOrNull()
            if(row==null||row.canceled||row.consumed||row.revision!=s.optLong("revision")){finish(c,id,"canceled");changed=true}
            else if(s.optString("boot")!=ContextSensorRegistry.boot(c)||now>=s.optLong("until")||
                (condition?.kind !in setOf(ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT)&&!ContextSensorRegistry.hasActivityPermission(c))||
                (condition?.kind !in setOf(ContextKind.SUSTAINED_ACTIVITY,ContextKind.WALKING_START)&&!ContextSensorRegistry.hasLocationPermission(c))){
                val permissionLost=(condition?.kind !in setOf(ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT)&&!ContextSensorRegistry.hasActivityPermission(c))||
                    (condition?.kind !in setOf(ContextKind.SUSTAINED_ACTIVITY,ContextKind.WALKING_START)&&!ContextSensorRegistry.hasLocationPermission(c))
                finish(c,id,"expired",if(permissionLost)"permission_missing"else if(s.optString("boot")!=ContextSensorRegistry.boot(c))"gap"else null);changed=true
            }
        }
        return changed
    }
}
