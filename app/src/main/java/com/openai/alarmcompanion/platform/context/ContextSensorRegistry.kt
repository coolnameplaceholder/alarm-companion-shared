package com.openai.alarmcompanion.platform.context

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import com.google.android.gms.location.*
import com.google.android.gms.tasks.CancellationTokenSource
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONObject
import org.json.JSONArray

interface ActivitySensingBackend {
    fun transitions(pending:PendingIntent,success:()->Unit,failure:()->Unit)
    fun raw(interval:Long,pending:PendingIntent,success:()->Unit,failure:()->Unit)
    fun removeRaw(pending:PendingIntent,done:()->Unit,failure:()->Unit)
    fun removeTransitions(pending:PendingIntent)
}
private class GoogleActivityBackend(private val c:Context):ActivitySensingBackend {
    private val client=ActivityRecognition.getClient(c)
    override fun transitions(pending:PendingIntent,success:()->Unit,failure:()->Unit){
        val types=listOf(DetectedActivity.WALKING,DetectedActivity.IN_VEHICLE,DetectedActivity.STILL,DetectedActivity.RUNNING)
        val events=types.flatMap{t->listOf(ActivityTransition.ACTIVITY_TRANSITION_ENTER,ActivityTransition.ACTIVITY_TRANSITION_EXIT).map{ActivityTransition.Builder().setActivityType(t).setActivityTransition(it).build()}}
        try{client.requestActivityTransitionUpdates(ActivityTransitionRequest(events),pending).addOnSuccessListener{success()}.addOnFailureListener{failure()}}catch(_:SecurityException){failure()}
    }
    override fun raw(interval:Long,pending:PendingIntent,success:()->Unit,failure:()->Unit){try{client.requestActivityUpdates(interval,pending).addOnSuccessListener{success()}.addOnFailureListener{failure()}}catch(_:SecurityException){failure()}}
    override fun removeRaw(pending:PendingIntent,done:()->Unit,failure:()->Unit){try{client.removeActivityUpdates(pending).addOnSuccessListener{done()}.addOnFailureListener{failure()}}catch(_:SecurityException){failure()}}
    override fun removeTransitions(pending:PendingIntent){try{client.removeActivityTransitionUpdates(pending)}catch(_:SecurityException){ContextDiagnostics.event(c,"transition_removal_denied")}}
}

/** Transitions and a low-frequency watch stay available; fast verification is budgeted. */
object ContextSensorRegistry {
    const val ACTION_ACTIVITY="com.openai.alarmcompanion.CONTEXT_ACTIVITY"
    const val ACTION_GEOFENCE="com.openai.alarmcompanion.CONTEXT_GEOFENCE"
    const val PREFS="context_sensing"
    const val OPT_IN="dry_run_opt_in"
    @Volatile internal var backendFactory:((Context)->ActivitySensingBackend)?=null
    private val processToken=java.util.UUID.randomUUID().toString()
    private fun backend(c:Context)=backendFactory?.invoke(c)?:GoogleActivityBackend(c)
    fun boot(c:Context)=Settings.Global.getInt(c.contentResolver,Settings.Global.BOOT_COUNT,0).toString()
    fun eligibleMode(mode:String,definition:String)=ContextOutputRelease.modeAllowed(mode,definition)
    fun optedIn(c:Context)=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getBoolean(OPT_IN,false)
    fun sensingEnabled(c:Context)=optedIn(c)||ContextConditionTest.active(c)||ConditionalRuntime.store(c).all().any{
        it.mode=="live"&&!it.consumed&&!it.canceled&&!isPaused(c,it.planId)&&
            it.cursor.state!=ContextState.EXHAUSTED&&eligibleMode(it.mode,it.definitionJson)
    }
    fun setOptIn(c:Context,enabled:Boolean){c.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putBoolean(OPT_IN,enabled).apply();reconcile(c)}
    fun isPaused(c:Context,id:String)=c.getSharedPreferences("context_paused",Context.MODE_PRIVATE).getBoolean(id,false)
    fun setPaused(c:Context,id:String,paused:Boolean){c.getSharedPreferences("context_paused",Context.MODE_PRIVATE).edit().putBoolean(id,paused).apply();if(paused)ContextConditionTest.cancel(c,id);reconcile(c)}
    fun hasActivityPermission(c:Context)=Build.VERSION.SDK_INT<29||c.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)==PackageManager.PERMISSION_GRANTED
    fun hasLocationPermission(c:Context)=c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED&&(Build.VERSION.SDK_INT<29||c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)==PackageManager.PERMISSION_GRANTED)
    fun registrationGeneration(c:Context)=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getLong("registration_generation",0)
    private fun pi(c:Context,request:Int,action:String,generation:Long)=PendingIntent.getBroadcast(c,request,Intent(c,ContextEventReceiver::class.java).setAction(action).setData(Uri.parse("context://registration/$generation/$request")),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
    private fun policy(c:Context):ActivitySensingState {val p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);return ActivitySensingState(p.getString("budget_boot","")!!,p.getLong("verify_until",0),p.getLong("budget_start",0),p.getLong("budget_used",0),p.getLong("burst_start",Long.MIN_VALUE))}
    private fun save(c:Context,s:ActivitySensingState){c.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putString("budget_boot",s.boot).putLong("verify_until",s.until).putLong("budget_start",s.budgetStarted).putLong("budget_used",s.usedMs).putLong("burst_start",s.lastStarted).putString("budget_reason",s.reason).apply()}
    @Synchronized fun beginVerification(c:Context,manual:Boolean=false):Boolean {
        reconcile(c)
        if(!hasMotionInterest(c))return false
        val elapsed=SystemClock.elapsedRealtime();val before=policy(c)
        val state=if(manual)ActivitySensingPolicy.requestManual(before,boot(c),elapsed)else ActivitySensingPolicy.request(before,boot(c),elapsed);save(c,state)
        scheduleBurstRetry(c,state)
        ContextDiagnostics.event(c,if(state.until>SystemClock.elapsedRealtime())"verification_requested" else "verification_budget_or_cooldown")
        reconcile(c);return if(manual)state.until>=elapsed+ActivitySensingPolicy.BURST_MS else state.until>elapsed
    }
    @Synchronized fun stopVerification(c:Context){save(c,policy(c).copy(until=0));reconcile(c)}
    /** Deadline check and mutation share the same lock as admitting a new burst. */
    @Synchronized fun expireVerification(c:Context,expectedUntil:Long?=null):Boolean {
        val current=policy(c)
        if(current.until>SystemClock.elapsedRealtime() || (expectedUntil!=null && current.until!=expectedUntil))return false
        save(c,current.copy(until=0));reconcile(c);return true
    }
    private fun scheduleBurstRetry(c:Context,state:ActivitySensingState){
        val retry=ActivitySensingPolicy.retryAt(state,SystemClock.elapsedRealtime())
        val p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
        p.edit().putLong("bootstrap_retry",retry?:0).apply()
        if(retry!=null)ContextControlWake.schedule(c,ContextClock.wall()+maxOf(1,retry-SystemClock.elapsedRealtime()))
    }
    fun retry(c:Context){c.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putLong("retry_at",0).remove("fingerprint").remove("bootstrap").apply();reconcile(c)}
    @Synchronized fun freshActivity(c:Context,registration:Long,receivedElapsed:Long){
        val p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
        if(registration!=registrationGeneration(c)||p.getString("registration_boot","")!=boot(c)||receivedElapsed !in 0..SystemClock.elapsedRealtime())return
        p.edit().putLong("last_fresh_raw_received",maxOf(p.getLong("last_fresh_raw_received",0),receivedElapsed)).apply()
    }
    @Synchronized private fun failure(c:Context,field:String,generation:Long){
        if(generation!=registrationGeneration(c))return
        val p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);val attempts=p.getInt("attempts",0)+1
        val delay=when(attempts){1->60_000L;2->300_000L;else->900_000L}
        p.edit().putString(field,"failed").putInt("attempts",attempts).putLong("retry_at",SystemClock.elapsedRealtime()+delay).apply()
        ContextDiagnostics.event(c,"registration_failed");ContextReceiptWake.enqueue(c);ContextControlWake.schedule(c,ContextClock.wall()+delay)
        ConditionTestDiagnostics.registrations(c)
    }
    fun requestBaseline(c:Context){
        if(!sensingEnabled(c)||!hasLocationPermission(c)||!needsLocation(c))return
        val p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);val e=SystemClock.elapsedRealtime()
        if(e-p.getLong("baseline_elapsed",-60_000)<60_000)return
        p.edit().putLong("baseline_elapsed",e).apply()
        // Crossing rules need a stable baseline, not one cached point. This
        // bounded request does not assume background FGS admission and never
        // synthesizes a crossing from Android's coarse geofence callback.
        if(hasPlaceCrossingInterest(c)){ContextConfirmationService.requestBootstrap(c);return}
        val request=CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_BALANCED_POWER_ACCURACY).setMaxUpdateAgeMillis(20_000).setDurationMillis(30_000).build()
        try{LocationServices.getFusedLocationProviderClient(c).getCurrentLocation(request,CancellationTokenSource().token).addOnSuccessListener{if(it!=null)ContextConfirmationService.observe(c,it)}.addOnFailureListener{ContextDiagnostics.event(c,"location_baseline_failed")}}catch(_:SecurityException){ContextDiagnostics.event(c,"location_baseline_permission_lost")}
    }
    private fun needsMotion(c:Context,row:com.openai.alarmcompanion.data.SqliteConditionalStore.StoredPlan):Boolean=runCatching{
        val condition=JSONObject(row.definitionJson).getJSONArray("stages").getJSONObject(if(ContextConditionTest.isWaiting(c,row.planId))ContextConditionTest.session(c,row.planId)!!.getInt("stage")else row.cursor.stageOrdinal).getJSONObject("condition")
        condition.getString("kind")!="place_enter"||ContextOutputRelease.gate().allowsDefinition(row.definitionJson)||ConditionalRuntime.store(c).place(condition.optString("place"),condition.optLong("place_revision"))?.optString("category")=="nearby"
    }.getOrDefault(false)
    fun hasPlaceCrossingInterest(c:Context)=ConditionalRuntime.store(c).all().any{r->
        !r.canceled&&!r.consumed&&!isPaused(c,r.planId)&&r.cursor.state==ContextState.ELIGIBLE&&
            ContextOutputRelease.gate().allowsDefinition(r.definitionJson)&&runCatching{
                JSONObject(r.definitionJson).getJSONArray("stages").getJSONObject(r.cursor.stageOrdinal)
                    .getJSONObject("condition").getString("kind") in setOf("place_enter","place_exit")
            }.getOrDefault(false)
    }
    fun hasMotionInterest(c:Context)=ConditionalRuntime.store(c).all().any{r->!r.canceled&&!r.consumed&&eligibleMode(r.mode,r.definitionJson)&&(r.cursor.state==ContextState.ELIGIBLE||ContextConditionTest.isWaiting(c,r.planId))&&needsMotion(c,r)}
    fun needsLocation(c:Context)=ConditionalRuntime.store(c).all().any{r->(!r.consumed&&!r.canceled&&r.cursor.state==ContextState.ELIGIBLE||ContextConditionTest.isWaiting(c,r.planId))&&runCatching{JSONObject(r.definitionJson).getJSONArray("stages").getJSONObject(if(ContextConditionTest.isWaiting(c,r.planId))ContextConditionTest.session(c,r.planId)!!.getInt("stage")else r.cursor.stageOrdinal).getJSONObject("condition").getString("kind") !in setOf("sustained_activity","walking_start")}.getOrDefault(false)}
    private fun retired(c:Context):List<Long> {val a=JSONArray(c.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("retired_raw","[]"));return (0 until a.length()).map{a.getLong(it)}}
    @Synchronized private fun retiredDone(c:Context,generation:Long){
        val p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
        p.edit().putString("retired_raw",JSONArray(retired(c).filter{it!=generation}).toString()).apply()
        if(backendFactory==null)android.os.Handler(android.os.Looper.getMainLooper()).post{reconcile(c)}
    }
    @Synchronized fun reconcile(context:Context) {
        val c=context.applicationContext
        if(c.getSystemService(UserManager::class.java)?.isUserUnlocked!=true)return
        ContextConditionTest.expire(c)
        val db=ConditionalRuntime.store(c);val coordinator=ConditionalRuntime.coordinator(c)
        if(db.all().any{!it.consumed&&!it.canceled&&it.cursor.state!=ContextState.EXHAUSTED&&it.cursor.bootId!=boot(c)})coordinator.recoverGeneration()
        for(r in db.all().filter{!it.consumed&&!it.canceled&&it.cursor.state!=ContextState.EXHAUSTED&&eligibleMode(it.mode,it.definitionJson)}){
            val condition=runCatching{JSONObject(r.definitionJson).getJSONArray("stages").getJSONObject(if(ContextConditionTest.isWaiting(c,r.planId))ContextConditionTest.session(c,r.planId)!!.getInt("stage")else r.cursor.stageOrdinal).getJSONObject("condition")}.getOrNull()?:continue
            val kind=condition.getString("kind");val place=condition.optString(if(kind=="property_departure_vehicle")"property" else "place");val rev=condition.optLong(if(kind=="property_departure_vehicle")"property_revision" else "place_revision")
            val nearby=db.place(place,rev)?.optString("category")=="nearby"
            val reason=when{
                ContextConditionTest.isWaiting(c,r.planId)->"condition_test_active";isPaused(c,r.planId)->"paused";!optedIn(c)&&r.mode!="live"->"dry_run_not_opted_in"
                !hasActivityPermission(c)&&(kind !in setOf("place_enter","place_exit")||nearby)->"activity_permission_missing"
                r.mode=="live"&&kind in setOf("place_enter","place_exit")&&db.place(place,rev)?.optString("calibration_status")!="calibrated"->"place_calibration_required"
                kind !in setOf("sustained_activity","walking_start")&&!hasLocationPermission(c)->"background_precise_location_missing";else->null
            }
            coordinator.sensingReadiness(r.planId,reason,r.revision)
        }
        // Eligibility advances without any sensor event, including opt-in recovery.
        coordinator.tick()
        val rows=db.all().filter{!it.consumed&&!it.canceled&&eligibleMode(it.mode,it.definitionJson)&&it.cursor.state !in setOf(ContextState.EXHAUSTED,ContextState.CANCELED)&&(!isPaused(c,it.planId)||ContextConditionTest.isWaiting(c,it.planId))&&(it.cursor.state!=ContextState.UNAVAILABLE||ContextConditionTest.isWaiting(c,it.planId))}
        val p=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE);val boot=boot(c);val previous=p.getLong("registration_generation",0)
        if(p.getString("service_process",null)!=processToken||p.getString("registration_boot",boot)!=boot){
            p.edit().putString("service_process",processToken).putString("verification_service",if(ContextVerificationService.running)"running"else "off").apply()
        }
        val fingerprint=boot+processToken+rows.sortedBy{it.planId}.joinToString{"${it.planId}:${it.revision}:${it.cursor.stageOrdinal}:${it.cursor.generation}"}
        val motionInterest=rows.any{(it.cursor.state==ContextState.ELIGIBLE||ContextConditionTest.isWaiting(c,it.planId))&&needsMotion(c,it)}&&sensingEnabled(c)&&hasActivityPermission(c)
        val checkAt=p.getLong("watchdog_at",0)
        val stalled=motionInterest&&checkAt>0&&checkAt<=SystemClock.elapsedRealtime()&&
            SystemClock.elapsedRealtime()-p.getLong("last_fresh_raw_received",-ActivitySensingPolicy.WATCHDOG_MS)>=ActivitySensingPolicy.WATCHDOG_MS&&
            p.getString("raw_status","off")=="registered"&&p.getLong("retry_at",0)<=SystemClock.elapsedRealtime()
        val changed=p.getString("fingerprint",null)!=fingerprint||stalled;val generation=if(changed)previous+1 else previous;val client=backend(c)
        if(stalled){
            p.edit().putLong("watchdog_restarts",(p.getLong("watchdog_restarts",0)+1).coerceIn(0,1_000_000)).apply()
            ContextDiagnostics.event(c,"stalled_sensing_restart")
        }
        if(changed){
            if(p.getLong("raw_requested_generation",-1)==previous){
                val pending=(retired(c)+previous).distinct().take(64)
                p.edit().putString("retired_raw",JSONArray(pending).toString()).apply()
            }
            p.edit().putString("fingerprint",fingerprint).putLong("registration_generation",generation).putString("registration_boot",boot).putString("transition_status","off").putString("raw_status","off").putString("geofence_status","off").putLong("raw_interval",0).putLong("retry_at",0).remove("watchdog_at").remove("last_fresh_raw_received").apply()
            runCatching{client.removeTransitions(pi(c,101,ACTION_ACTIVITY,previous))}
            runCatching{LocationServices.getGeofencingClient(c).removeGeofences(pi(c,200,ACTION_GEOFENCE,previous))}
        }
        if(p.getLong("retry_at",0)<=SystemClock.elapsedRealtime())for(old in retired(c))runCatching{
            client.removeRaw(pi(c,100,ACTION_ACTIVITY,old),{retiredDone(c,old)},{failure(c,"raw_status",generation)})
        }.onFailure{failure(c,"raw_status",generation)}
        val motionRows=rows.filter{needsMotion(c,it)}
        val interested=motionRows.filter{it.cursor.state==ContextState.ELIGIBLE||ContextConditionTest.isWaiting(c,it.planId)}
        val signature=interested.joinToString{"${it.planId}:${it.revision}:${it.cursor.generation}:${it.cursor.stageOrdinal}:${it.cursor.closedOccurrenceIds.sorted()}"}
        // A finished explicit test must not manufacture a fresh ordinary bootstrap burst.
        if(p.getBoolean("test_finished",false)){
            p.edit().remove("test_finished").apply()
            if(!ContextConditionTest.active(c)){
                // Keep any already-paid shared coverage for other waiting rules. Only
                // suppress a NEW bootstrap caused by restoring the tested plan.
                p.edit().putString("bootstrap",signature).apply()
            }
        }
        val retryBurst=p.getLong("bootstrap_retry",0)
        if(signature.isNotEmpty()&&(p.getString("bootstrap",null)!=signature || (retryBurst>0 && retryBurst<=SystemClock.elapsedRealtime()))){
            p.edit().putString("bootstrap",signature).apply()
            val state=ActivitySensingPolicy.request(policy(c),boot,SystemClock.elapsedRealtime());save(c,state);scheduleBurstRetry(c,state)
        }
        if(interested.isEmpty())p.edit().remove("bootstrap_retry").apply()
        if(motionRows.isEmpty()||!sensingEnabled(c)||!hasActivityPermission(c)){
            if(p.getLong("raw_interval",0)>0)runCatching{client.removeRaw(pi(c,100,ACTION_ACTIVITY,generation),{p.edit().putString("raw_status","off").apply()},{failure(c,"raw_status",generation)})}
            runCatching{client.removeTransitions(pi(c,101,ACTION_ACTIVITY,generation))}
            p.edit().putLong("raw_interval",0).putString("raw_status",if(retired(c).isEmpty())"off" else "failed").putString("transition_status","off").apply()
        }else{
            for(field in listOf("transition_status","raw_status"))if(p.getString(field,"off")=="requested"&&SystemClock.elapsedRealtime()-p.getLong(field+"_requested_at",0)>30_000L)failure(c,field,generation)
            val retry=p.getLong("retry_at",0)<=SystemClock.elapsedRealtime()
            if(p.getString("transition_status","off") in setOf("off","failed")&&retry){
                val requestEpoch=p.getLong("transition_request_epoch",0)+1
                p.edit().putLong("transition_request_epoch",requestEpoch).apply()
                fun currentTransition()=generation==registrationGeneration(c)&&p.getLong("transition_request_epoch",0)==requestEpoch
                p.edit().putString("transition_status","requested").putLong("transition_status_requested_at",SystemClock.elapsedRealtime()).apply();ContextDiagnostics.event(c,"transition_registration_requested");ContextControlWake.schedule(c,ContextClock.wall()+31_000L)
                runCatching{client.transitions(pi(c,101,ACTION_ACTIVITY,generation),{synchronized(this){
                    if(currentTransition()){p.edit().putString("transition_status","registered").putInt("attempts",0).apply();ConditionTestDiagnostics.registrations(c);ContextDiagnostics.event(c,"transition_registered");ContextReceiptWake.enqueue(c)}else if(generation!=registrationGeneration(c))runCatching{client.removeTransitions(pi(c,101,ACTION_ACTIVITY,generation))}
                }},{synchronized(this){if(currentTransition())failure(c,"transition_status",generation)}})}.onFailure{synchronized(this){if(currentTransition())failure(c,"transition_status",generation)}}
            }
            val interval=ActivitySensingPolicy.interval(policy(c),boot,SystemClock.elapsedRealtime(),interested.isNotEmpty()&&retired(c).isEmpty())
            if(interval!=p.getLong("raw_interval",0)||(p.getString("raw_status","off")=="failed"&&retry)){
                val requestEpoch=p.getLong("raw_request_epoch",0)+1
                p.edit().putLong("raw_request_epoch",requestEpoch).apply()
                fun currentRequest()=generation==registrationGeneration(c)&&p.getLong("raw_request_epoch",0)==requestEpoch&&p.getLong("raw_interval",0)==interval
                p.edit().putLong("raw_interval",interval).putString("raw_status",if(interval>0)"requested" else "off").putLong("raw_status_requested_at",SystemClock.elapsedRealtime()).apply()
                if(interval>0)runCatching{p.edit().putLong("raw_requested_generation",generation).apply();ContextControlWake.schedule(c,ContextClock.wall()+31_000L);client.raw(interval,pi(c,100,ACTION_ACTIVITY,generation),{synchronized(this){
                    if(currentRequest()){
                        val check=SystemClock.elapsedRealtime()+ActivitySensingPolicy.WATCHDOG_MS
                        p.edit().putString("raw_status","registered").putLong("watchdog_at",check).apply()
                        ContextControlWake.schedule(c,ContextClock.wall()+ActivitySensingPolicy.WATCHDOG_MS)
                        ConditionTestDiagnostics.registrations(c);ContextDiagnostics.event(c,"raw_registered");ContextReceiptWake.enqueue(c)
                    }else if(generation!=registrationGeneration(c))runCatching{client.removeRaw(pi(c,100,ACTION_ACTIVITY,generation),{},{})}
                }},{synchronized(this){if(currentRequest())failure(c,"raw_status",generation)}})}.onFailure{synchronized(this){if(currentRequest())failure(c,"raw_status",generation)}}
                else runCatching{client.removeRaw(pi(c,100,ACTION_ACTIVITY,generation),{synchronized(this){if(currentRequest())p.edit().putString("raw_status","off").apply();ContextDiagnostics.event(c,"raw_stopped")}},{synchronized(this){if(currentRequest())failure(c,"raw_status",generation)}})}
            }
            if(interval==ActivitySensingPolicy.INTERVAL_MS){ContextBurstExpiry.arm(c,policy(c).until);ContextControlWake.schedule(c,ContextClock.wall()+maxOf(1,policy(c).until-SystemClock.elapsedRealtime()))}
        }
        if(motionInterest&&p.getString("raw_status","off")=="registered"){
            val received=p.getLong("last_fresh_raw_received",-1)
            val check=if(received>=0)maxOf(p.getLong("watchdog_at",0),received+ActivitySensingPolicy.WATCHDOG_MS)else p.getLong("watchdog_at",0)
            p.edit().putLong("watchdog_at",check).apply()
            if(check>SystemClock.elapsedRealtime())ContextControlWake.schedule(c,ContextClock.wall()+check-SystemClock.elapsedRealtime())
        }else if(!motionInterest)p.edit().remove("watchdog_at").remove("last_fresh_raw_received").apply()
        ConditionTestDiagnostics.registrations(c)
        val places=linkedSetOf<Pair<String,Long>>()
        rows.forEach{r->val stage=runCatching{JSONObject(r.definitionJson).getJSONArray("stages").getJSONObject(if(ContextConditionTest.isWaiting(c,r.planId))ContextConditionTest.session(c,r.planId)!!.getInt("stage")else r.cursor.stageOrdinal).getJSONObject("condition")}.getOrNull()?:return@forEach
            for(name in listOf("place","property","road_exit")){val id=stage.optString(name);val rev=stage.optLong(name+"_revision");if(id.isNotEmpty()&&rev>0)places.add(id to rev)}}
        if(p.getString("geofence_status","off")=="requested"&&SystemClock.elapsedRealtime()-p.getLong("geofence_requested_at",0)>30_000L)failure(c,"geofence_status",generation)
        if(places.isNotEmpty()&&hasLocationPermission(c)&&sensingEnabled(c)&&p.getString("geofence_status","off") in setOf("off","failed")&&p.getLong("retry_at",0)<=SystemClock.elapsedRealtime()){
            val fences=places.take(100).mapNotNull{(id,rev)->val place=db.place(id,rev)?:return@mapNotNull null;val center=place.getJSONObject("center")
                Geofence.Builder().setRequestId("$id:$rev").setCircularRegion(center.getDouble("latitude"),center.getDouble("longitude"),place.getDouble("radius_m").toFloat()).setExpirationDuration(Geofence.NEVER_EXPIRE).setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT).build()}
            p.edit().putString("geofence_status","requested").putLong("geofence_requested_at",SystemClock.elapsedRealtime()).apply()
            ContextControlWake.schedule(c,ContextClock.wall()+31_000L)
            try{LocationServices.getGeofencingClient(c).addGeofences(GeofencingRequest.Builder().setInitialTrigger(0).addGeofences(fences).build(),pi(c,200,ACTION_GEOFENCE,generation))
                .addOnSuccessListener{if(generation==registrationGeneration(c)){p.edit().putString("geofence_status","registered").apply();ContextDiagnostics.event(c,"geofence_registered")}}
                .addOnFailureListener{failure(c,"geofence_status",generation)}
            }catch(_:SecurityException){failure(c,"geofence_status",generation)}
            requestBaseline(c)
        }
        val retry=p.getLong("retry_at",0);if(retry>SystemClock.elapsedRealtime())ContextControlWake.schedule(c,ContextClock.wall()+retry-SystemClock.elapsedRealtime())
        val steps=ContextStepSensor.wanted(c)&&ContextStepSensor.available(c)
        if(!steps)ContextStepSensor.stop(c)
        val serviceNeeded=steps||p.getLong("raw_interval",0)==ActivitySensingPolicy.INTERVAL_MS
        if(backendFactory==null){
            if(serviceNeeded){
                if(!ContextVerificationService.running||ContextVerificationService.currentDeadline!=p.getLong("verify_until",0)||ContextVerificationService.stepMonitoring!=steps)runCatching{
                    ConditionTestDiagnostics.service(c,"requested");c.startForegroundService(Intent(c,ContextVerificationService::class.java))
                }.onFailure{ConditionTestDiagnostics.service(c,"failed");ContextDiagnostics.event(c,"verification_service_restricted")}
                else if(steps)ContextStepSensor.reconcile(c)else ContextStepSensor.stop(c)
            }else {ContextStepSensor.stop(c);c.stopService(Intent(c,ContextVerificationService::class.java))}
        }
    }
}
