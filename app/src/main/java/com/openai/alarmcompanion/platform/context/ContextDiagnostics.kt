package com.openai.alarmcompanion.platform.context

import android.content.Context
import android.os.SystemClock
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.data.SqliteConditionalStore.StoredPlan
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

data class ContextDiagnosticView(val status:String, val ready:Boolean, val lastObservation:String,
    val explanation:String, val progress:String, val testing:Boolean, val testOutcome:String?)

/** Fixed codes/counters and the last eight received classifications; no user text or coordinates. */
object ContextDiagnostics {
    private val rejectionCodes=setOf("duplicate","conflict","stale","future","wrong_generation","wrong_boot","wrong_stage","before_activation","outside_window","inactive","invalid_sample")
    private fun prefs(c:Context)=c.getSharedPreferences("context_diagnostics_v1",Context.MODE_PRIVATE)
    private fun row(c:Context,id:String)=runCatching{JSONObject(prefs(c).getString(id,"{}")!!)}.getOrDefault(JSONObject())
    @Synchronized private fun change(c:Context,id:String,block:(JSONObject)->Unit){
        val o=row(c,id);block(o);o.put("touched",ContextClock.wall())
        val p=prefs(c);val edit=p.edit().putString(id,o.toString())
        val keys=p.all.keys.filter{it!="history"&&it!=id}.sortedByDescending{row(c,it).optLong("touched")}
        keys.drop(63).forEach{edit.remove(it)};edit.apply()
    }
    @Synchronized fun event(c:Context,code:String){
        require(code.matches(Regex("[a-z_]+")))
        val p=prefs(c);val old=runCatching{JSONArray(p.getString("history","[]"))}.getOrDefault(JSONArray())
        val next=JSONArray();for(i in maxOf(0,old.length()-63) until old.length())next.put(old.getJSONObject(i))
        next.put(JSONObject().put("code",code).put("at",ContextClock.wall()))
        p.edit().putString("history",next.toString()).apply()
    }
    fun history(c:Context):JSONArray=JSONArray(prefs(c).getString("history","[]"))
    fun observation(c:Context,id:String,activity:ContextActivity,confidence:Int,elapsed:Long,transition:String?=null,
        confidences:Map<ContextActivity,Int>?=null)=change(c,id){o->
        val field=if(transition==null)"raw_received" else "transitions_received"
        o.put(field,o.optLong(field)+1)
        if(transition!=null)o.put("last_transition",transition)
        motionDiagnosticObservation(MotionObservation(elapsed,activity,confidence,transition?.substringAfterLast('_')?.lowercase(),confidences))?.let{event->
            val old=o.optJSONArray("recent_motion")?:JSONArray();val next=JSONArray()
            for(i in maxOf(0,old.length()-7) until old.length())next.put(old.getJSONObject(i))
            next.put(event);o.put("recent_motion",next)
        }
        val now=SystemClock.elapsedRealtime()
        if(transition==null && now-elapsed in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS &&
            (elapsed>=o.optLong("last_elapsed",-1)||o.optLong("last_elapsed",-1)>now))
            o.put("last_elapsed",elapsed).put("last_observed_at",Instant.ofEpochMilli(ContextClock.wall()-(now-elapsed)).toString()).put("last_activity",activity.name).put("confidence",confidence)
    }
    fun evidence(c:Context,id:String,admitted:Boolean,reason:String?=null)=change(c,id){o->
        val field=if(admitted)"evidence_admitted" else "evidence_rejected";o.put(field,o.optLong(field)+1)
        if(!admitted)o.put("last_rejection",reason?.takeIf{it in rejectionCodes}?:"invalid_sample")
    }
    fun progress(c:Context,id:String,progress:WalkingProgress?)=change(c,id){o->o.put("progress_seconds",progress?.seconds?:0).put("progress_steps",progress?.steps?:0).put("decision",progress?.reason?:"ready")}
    fun placeProgress(c:Context,id:String,progress:ContextPlaceProgress?)=change(c,id){o->
        o.put("progress_seconds",progress?.seconds?:0).put("decision",progress?.reason?:"waiting_for_origin")
    }
    fun clearObservation(c:Context,id:String)=change(c,id){o->listOf("last_elapsed","last_activity","confidence","last_observed_at","progress_seconds","progress_steps","last_transition","decision","recent_motion").forEach{o.remove(it)}}
    fun snapshot(c:Context,id:String,includeTest:Boolean=true,includeMotion:Boolean=false):JSONObject {
        val stored=ConditionalRuntime.store(c).get(id)?:return JSONObject()
        val o=row(c,id);val p=c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE)
        val test=ContextConditionTest.session(c,id)
        val state=stored.cursor.state
        val kind=runCatching{JSONObject(stored.definitionJson).getJSONArray("stages").getJSONObject(stored.cursor.stageOrdinal).getJSONObject("condition").getString("kind")}.getOrNull()
        val needsPlace=kind!=null&&kind !in setOf("sustained_activity","walking_start")
        val plainCrossing=kind=="place_enter"||kind=="place_exit"
        val location=if(needsPlace)LocationTrace.snapshot(c,id)?.optJSONObject("summary")else null
        val reason=when{
            stored.consumed->"completed";stored.canceled->"canceled";ContextSensorRegistry.isPaused(c,id)->"paused"
            stored.mode=="live"&&!ContextOutputRelease.modeAllowed(stored.mode,stored.definitionJson)->"release_disabled"
            stored.mode=="live"&&stored.cursor.gapReason=="output_unavailable"->"alarm_access_missing"
            stored.cursor.gapReason=="place_calibration_required"->"place_calibration_required"
            !ContextSensorRegistry.sensingEnabled(c)->"sensing_off"
            stored.cursor.gapReason in setOf("activity_permission_missing","background_precise_location_missing")->"permission_missing"
            p.getString("transition_status","off")=="failed"||p.getString("raw_status","off")=="failed"||(needsPlace&&p.getString("geofence_status","off")=="failed")->"registration_failed"
            state==ContextState.WAIT_WINDOW->"waiting_window";state==ContextState.EXHAUSTED->"exhausted"
            needsPlace&&location?.optString("provider_state") in setOf("unavailable","degraded")->"provider_unavailable"
            needsPlace&&(location==null||ContextClock.wall()-location.optLong("last_location_at",0) !in 0..120_000L)->"location_stale"
            p.getString("transition_status","off")=="requested"||p.getString("raw_status","off")=="requested"||(needsPlace&&p.getString("geofence_status","off")=="requested")->"registration_pending"
            !plainCrossing&&p.getString("budget_reason","")=="gap"&&p.getLong("verify_until",0)<=SystemClock.elapsedRealtime()&&
                !(kind=="walking_start"&&ContextStepSensor.snapshot(c)?.let{JSONObject(it).optString("registration")=="registered"&&JSONObject(it).optString("service")=="running"}==true)->"gap"
            !needsPlace&&kind!="walking_start"&&o.has("last_elapsed")&&SystemClock.elapsedRealtime()-o.getLong("last_elapsed") !in 0..WalkingEpisode.MAX_DELIVERY_AGE_MS->"no_recent_data"
            else->o.optString("decision",if(needsPlace)"waiting_for_origin"else "no_recent_data").let{if(needsPlace&&it=="ready")"waiting_for_origin"else it}
        }
        fun nullable(key:String)=if(o.has(key))o.get(key)else JSONObject.NULL
        fun deadline(key:String):Any {val value=p.getLong(key,0);return if(value>SystemClock.elapsedRealtime())Instant.ofEpochMilli(ContextClock.wall()+value-SystemClock.elapsedRealtime()).toString()else JSONObject.NULL}
        return JSONObject().put("plan_id",id).put("state",state.name)
            .put("sensing_enabled",ContextSensorRegistry.sensingEnabled(c)).put("activity_permission",ContextSensorRegistry.hasActivityPermission(c)).put("location_permission",ContextSensorRegistry.hasLocationPermission(c))
            .put("geofence_registration",p.getString("geofence_status","off")).put("registration_generation",p.getLong("registration_generation",0)).put("transition_registration",p.getString("transition_status","off")).put("raw_registration",p.getString("raw_status","off"))
            .put("raw_interval_ms",p.getLong("raw_interval",0)).put("last_activity",nullable("last_activity")).put("confidence",nullable("confidence")).put("last_observed_at",nullable("last_observed_at")).put("last_transition",nullable("last_transition"))
            .put("transitions_received",o.optLong("transitions_received")).put("raw_received",o.optLong("raw_received")).put("evidence_admitted",o.optLong("evidence_admitted")).put("evidence_rejected",o.optLong("evidence_rejected")).put("last_rejection",nullable("last_rejection"))
            .put("progress_seconds",if(reason=="no_recent_data")0 else o.optInt("progress_seconds").coerceIn(0,180)).put("decision",reason).put("verification_until",deadline("verify_until")).put("retry_at",deadline("retry_at"))
            .put("watchdog_restarts",p.getLong("watchdog_restarts",0)).put("next_sensing_check_at",deadline("watchdog_at"))
            .apply{if(includeTest)ConditionTestDiagnostics.snapshot(c,id)?.let{put("condition_test",it)}}
            .apply{if(includeMotion)o.optJSONArray("recent_motion")?.takeIf{it.length()>0}?.let{put("recent_motion",it)}}
            .apply{if(kind=="walking_start")put("walking_detection","first_detected").put("progress_steps",o.optInt("progress_steps").coerceIn(0,3))}
    }
    fun availableReports(c:Context):Pair<List<String>,Int>? {
        if(c.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked!=true)return null
        return reports(c)
    }
    fun reports(c:Context):Pair<List<String>,Int>{
        val plans=ConditionalRuntime.store(c).all().filter{!it.canceled&&!it.consumed && it.planId.matches(Regex("[a-fA-F0-9-]{36}"))}
        val now=ContextClock.wall()
        val currentCycles=plans.mapNotNull { plan ->
            val cycle=runCatching{JSONObject(plan.definitionJson).optJSONObject("daily_cycle")}.getOrNull()
            plan.planId.takeIf { cycle!=null && now>=cycle.optLong("window_start_epoch_ms",Long.MAX_VALUE) &&
                now<cycle.optLong("cutoff_epoch_ms",Long.MIN_VALUE) }
        }.toSet()
        val currentFirst=compareBy<StoredPlan>(
            {it.cursor.state!=ContextState.ELIGIBLE || (it.cursor.activeOccurrenceEndsAtMs ?: Long.MAX_VALUE)<=now},
            {it.planId !in currentCycles}, {it.cursor.state==ContextState.EXHAUSTED}
        )
        // Upload one normal motion ring and one explicit-test summary; never twenty rings.
        // This stays below the existing 32 KiB health-body budget alongside ordinary diagnostics.
        val newest=plans.filter{ConditionTestDiagnostics.read(c,it.planId)!=null}.maxByOrNull{ConditionTestDiagnostics.read(c,it.planId)!!.getString("started_at")}?.planId
        val motion=plans.filter{it.cursor.state!=ContextState.EXHAUSTED&&row(c,it.planId).optJSONArray("recent_motion")?.length()?.let{n->n>0}==true}
            .sortedWith(currentFirst.thenBy{it.mode!="live"}.thenBy{it.planId}).firstOrNull()?.planId
        return plans.sortedWith(compareBy<StoredPlan>{it.planId!=newest}.then(currentFirst)
            .thenBy{it.planId!=motion}.thenBy{it.planId}).take(20)
            .map{snapshot(c,it.planId,it.planId==newest,it.planId==motion).toString()} to plans.size
    }
    fun view(c:Context,id:String):ContextDiagnosticView {
        val s=snapshot(c,id);if(s.length()==0)return ContextDiagnosticView("Unavailable",false,"No observations yet","This reminder is no longer available.","",false,null)
        val reason=s.getString("decision");val p=c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE)
        val age=runCatching{(SystemClock.elapsedRealtime()-row(c,id).getLong("last_elapsed")).takeIf{it>=0}?.div(1000)}.getOrNull()
        val activity=s.optString("last_activity").takeUnless{it.isEmpty()||it=="null"}?.lowercase()?.replace('_',' ')?.replaceFirstChar{it.uppercase()}
        val location=LocationTrace.snapshot(c,id)?.optJSONObject("summary")
        val locationAge=location?.optLong("last_location_at")?.takeIf{it>0}?.let{(ContextClock.wall()-it).coerceAtLeast(0)/1000}
        val observation=if(locationAge!=null){
            val side=when(location.optString("side")){"INSIDE"->"Inside";"OUTSIDE"->"Outside";else->"Uncertain"}
            "$side · ${location.optLong("distance_m")} m from place · ±${location.optLong("accuracy_m")} m · ${if(locationAge<120)"$locationAge sec"else "${locationAge/60} min"} ago"
        }else if(activity==null||age==null)"No observations yet" else "$activity · ${s.optInt("confidence")}% · ${if(age<120)"$age sec" else "${age/60} min"} ago"
        val seconds=s.getInt("progress_seconds")
        val kind=runCatching{val r=ConditionalRuntime.store(c).get(id)!!;JSONObject(r.definitionJson).getJSONArray("stages").getJSONObject(r.cursor.stageOrdinal).getJSONObject("condition").getString("kind")}.getOrDefault("sustained_activity")
        val stored = ConditionalRuntime.store(c).get(id)!!
        val dispatch = if (stored.mode == "live" && stored.consumed) ConditionalRuntime.store(c).dispatch(id) else null
        val explanation=when(reason){
            "completed"->if(ConditionalRuntime.store(c).get(id)?.mode=="dry_run")
                "${if(kind in setOf("sustained_activity","walking_start"))"Walking"else "The condition"} was detected in silent simulation. No alarm was scheduled. This reminder cannot activate again."
                else when(dispatch?.status) {
                    "ARMED" -> "Condition detected. The alarm is scheduled; Snooze and Dismiss are available when it fires."
                    "MISSED" -> "Condition detected, but the alarm could not be scheduled within the delivery deadline. No late alarm is being created."
                    "CANCELED" -> "Condition detected; its alarm was canceled."
                    "SKIPPED" -> "Condition detected. Calendar-only delivery does not make an alarm."
                    else -> "Condition detected. Alarm delivery is still pending."
                }
            "release_disabled"->"This app version is not enabled to deliver this location or activity reminder. The reminder is saved; no alarm output can start."
            "place_calibration_required"->"This saved place needs an accepted calibration before a live arrival or departure can be detected."
            "alarm_access_missing"->"Exact alarm access is unavailable. Check Diagnostics / Setup. This reminder is waiting and has not been consumed."
            "canceled"->"This reminder was canceled."
            "paused"->"Paused on this phone. Resume when you want to observe this condition again."
            "sensing_off"->"Motion sensing is off. Enable sensing in Saved places and sensing to observe this condition."
            "permission_missing"->"The required activity or precise background-location permission is missing. Open Places to check access."
            "registration_failed"->"${if(kind in setOf("sustained_activity","walking_start"))"Motion"else "Condition"} sensing registration failed. Tap Retry sensing."
            "registration_pending"->"Waiting for Android to confirm motion sensing registration."
            "provider_unavailable"->"Location observation is degraded. Android may have denied or stopped background location checks. Open the app or Retry sensing; a registered fence alone does not prove arrival detection works."
            "location_stale"->"No recent valid location fix. Registration and motion activity do not prove where the phone is. Waiting for fresh precise location observations."
            "waiting_for_origin"->"Waiting for a confirmed starting position. An existing inside position does not count as a new arrival."
            "waiting_for_destination"->"Starting position confirmed. Watching for a fresh crossing into the destination area."
            "confirming_destination"->"Confirming the crossing with multiple fresh location fixes: $seconds seconds so far."
            "qualified"->"The condition has qualified. Alarm scheduling and delivery are verified separately."
            "waiting_window"->"This reminder is waiting for its next time window."
            "exhausted"->"All the allowed time windows ended without a qualifying observation."
            "negative_evidence"->if(kind=="walking_start")"Recent motion indicates running or vehicle travel. Waiting for fresh steps after that observation, or Android recognizing walking." else if(age==null||age>90)"No recent motion data has reached Alarm Companion. The last classification is too old to describe your current movement." else "Recent motion observations do not show sustained walking."
            "walking_longer"->"Walking was detected across $seconds seconds. Need a little longer and several consistent observations."
            "steps_more"->"${s.optInt("progress_steps")} recent step${if(s.optInt("progress_steps")==1)""else "s"} detected. Three close-together steps are enough; no minute of walking is needed."
            "test_active"->"Testing this condition now. Success gives one brief vibration; the reminder stays unconsumed."
            "gap"->"Observation coverage is incomplete. No activity is being inferred during the gap."
            "no_recent_data"->if(kind in setOf("place_enter","place_exit")){
                if(kind=="place_enter")"Waiting for a confirmed outside position followed by arrival inside the saved area. Location accuracy and Android background delivery can delay detection."
                else "Waiting for a confirmed inside position followed by departure beyond the saved area. Walking counts; location accuracy and Android background delivery can delay detection."
            }else if(kind=="walking_start"){
                val step=runCatching{JSONObject(ContextStepSensor.snapshot(c)?:"{}")}.getOrDefault(JSONObject())
                when{
                    step.optString("registration")=="registered"&&step.optString("service")=="running"->"Waiting for three fresh steps or Android's first walking detection. No sustained episode is required.${if(step.has("wake_up")&&!step.optBoolean("wake_up"))" This phone may delay step observations while its screen is off."else ""}"
                    step.optString("registration")=="failed"->"Step monitoring registration failed. Android motion sensing can still detect walking. Open the app and tap Retry sensing."
                    step.optString("service")=="failed"->"Android did not allow walking monitoring to start. Open the app and tap Retry sensing."
                    !step.optBoolean("available")->"This phone has no step detector available. Waiting for Android to recognize walking; Unknown alone does not count."
                    else->"Waiting for walking monitoring to register. Open the app and tap Retry sensing if this persists."
                }
            }else "No fresh motion data has reached Alarm Companion. ${if(age!=null)"The last observation was ${age/60} minutes ago. "else ""}${if(s.optString("raw_registration")=="registered")"Android accepted the motion listener, but registration alone does not prove observations are arriving. "else ""}Automatic checks will retry a stalled listener."
            else->if(kind=="place_enter")"Waiting for your next arrival, confirmed inside the saved area. An old inside position does not count as a new arrival." else if(kind=="place_exit")"Waiting for a confirmed departure beyond the saved area. Walking counts; an old outside position does not count as a new departure." else if(kind=="property_departure_vehicle")"Waiting for a confirmed departure followed by vehicle travel beyond the saved area. Brief boundary crossings do not count." else if(age==null||age>90)"No recent motion data has reached Alarm Companion. ${if(s.getBoolean("activity_permission"))"Physical activity permission is enabled." else "Physical activity permission is needed."} ${if(p.getString("raw_status","off")=="registered")"A bounded verification is registered; waiting for Android observations." else "Listening for motion changes; tap Test this condition to check now."}" else "Observations are arriving. Waiting for enough fresh evidence of this condition."
        }
        val test=ContextConditionTest.session(c,id)
        val archived=ConditionTestDiagnostics.snapshot(c,id)
        val details=archived?.let{d->
            when {
                d.optString("decision")=="permission_missing"->"Required sensing permission was lost during the test."
                d.optString("decision")=="gap"->"Not enough observation budget for a complete test. Try after the hourly budget resets."
                d.optString("raw_registration")=="failed"||d.optString("transition_registration")=="failed"->"Motion sensing registration failed."
                d.optString("service")=="failed"->"Android did not allow the temporary background check."
                d.optString("walking_detection")=="first_detected"->"${d.optInt("progress_steps")} of 3 close-together steps; ${d.optLong("raw_received")} activity observations. Unknown alone does not count as walking."
                d.optLong("raw_received")==0L->"Android supplied no activity observations during this test."
                else->"${d.optLong("raw_received")} activity observations; walking evidence reached ${d.optInt("progress_seconds")} seconds."
            }
        }.orEmpty()
        val outcome=when(test?.optString("state")){"succeeded"->"Condition detected · ${test.optString("detected_at")}";"expired"->"${if(reason=="completed")"Earlier condition test" else "Condition test"} ended without a qualifying observation. $details";"canceled"->"Condition test canceled. $details";else->null}
        val ready=reason !in setOf("release_disabled","alarm_access_missing","sensing_off","permission_missing","registration_failed","registration_pending","gap","paused","canceled","exhausted","completed","no_recent_data","provider_unavailable","location_stale","waiting_for_origin","waiting_for_destination","confirming_destination")
        val completedStatus = when(dispatch?.status) { "ARMED" -> "Alarm scheduled"; "MISSED" -> "Alarm delivery missed"; "PENDING" -> "Delivery pending"; "CANCELED" -> "Canceled"; else -> "Detected" }
        return ContextDiagnosticView(if(ContextConditionTest.isWaiting(c,id))"Testing" else if(reason=="completed")completedStatus else if(reason=="location_stale")"Waiting for location" else if(reason=="provider_unavailable")"Location needs attention" else if(reason in setOf("waiting_for_origin","waiting_for_destination","confirming_destination"))"Observing crossing" else if(reason=="no_recent_data"&&kind=="walking_start")"Waiting for steps or walking" else if(reason=="no_recent_data")"Waiting for motion data" else if(ready)"Ready ✓" else "Not ready",ready,observation,explanation,
            if(kind=="walking_start")"Recent steps: ${s.optInt("progress_steps")} of 3"else if(seconds>0)"${if(kind in setOf("place_enter","place_exit"))"Crossing"else "Walking"} evidence: $seconds seconds" else "",test?.optString("state")=="waiting",outcome)
    }
}
