package com.openai.alarmcompanion.platform.context

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.*
import com.google.android.gms.location.*
import com.openai.alarmcompanion.core.context.*
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONObject

/** Event-scoped, quiet location confirmation. No output alarm or UI is launched here. */
class ContextConfirmationService:Service() {
    private val handler=Handler(Looper.getMainLooper())
    private val client by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var callback:LocationCallback?=null
    private var startedElapsed=0L
    private var highAccuracy=false
    private var foregroundReady=false
    private var highDurationMs=90_000L
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onCreate(){
        super.onCreate()
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("context_confirmation","Context sensing",NotificationManager.IMPORTANCE_LOW).apply{description="Bounded confirmation for your enabled context reminders";setSound(null,null);enableVibration(false)})
        val notification=androidx.core.app.NotificationCompat.Builder(this,"context_confirmation").setSmallIcon(android.R.drawable.ic_menu_mylocation).setContentTitle("Checking reminder context").setContentText("Temporary location confirmation").setOngoing(true).setSilent(true).build()
        foregroundReady=runCatching{
            if(Build.VERSION.SDK_INT>=29)startForeground(0xC071,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) else startForeground(0xC071,notification)
        }.isSuccess
        if(!foregroundReady)stopSelf()
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        if(!foregroundReady||!ContextSensorRegistry.sensingEnabled(this)||!ContextSensorRegistry.needsLocation(this)||!ContextSensorRegistry.hasLocationPermission(this)) {stopSelf();return START_NOT_STICKY}
        if(callback!=null)return START_NOT_STICKY
        startedElapsed=SystemClock.elapsedRealtime()
        highDurationMs=if(ContextSensorRegistry.hasPlaceCrossingInterest(this))150_000L else 90_000L
        val request=LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY,5_000L).setMinUpdateIntervalMillis(2_000L).setMaxUpdateDelayMillis(0L).setDurationMillis(30_000L).build()
        val cb=object:LocationCallback(){override fun onLocationResult(result:LocationResult){for(location in result.locations)observe(this@ContextConfirmationService,location)}}
        callback=cb
        try {client.requestLocationUpdates(request,cb,Looper.getMainLooper())}catch(_:SecurityException){stopSelf();return START_NOT_STICKY}
        handler.postDelayed({if(!highAccuracy)escalate()},30_000L)
        handler.postDelayed({stopSelf()},30_000L+highDurationMs)
        return START_NOT_STICKY
    }
    private fun escalate(){
        if(callback==null)return
        if(!reserveBudget(this,highDurationMs)) {ContextDiagnostics.event(this,"location_budget_exhausted");stopSelf();return}
        highAccuracy=true
        callback?.let{client.removeLocationUpdates(it)}
        val cb=object:LocationCallback(){override fun onLocationResult(result:LocationResult){for(location in result.locations)observe(this@ContextConfirmationService,location)}}
        callback=cb
        val request=LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY,5_000L).setMinUpdateIntervalMillis(2_000L).setMaxUpdateDelayMillis(0L).setDurationMillis(highDurationMs).build()
        try {client.requestLocationUpdates(request,cb,Looper.getMainLooper())}catch(_:SecurityException){stopSelf()}
    }
    companion object {
    private fun reserveBudget(context:Context,duration:Long):Boolean = synchronized(ContextConfirmationService::class.java) {
        val prefs=context.getSharedPreferences("context_location_budget",Context.MODE_PRIVATE)
        val now=ContextClock.wall();val since=prefs.getLong("since",0L);val used=if(now-since<3_600_000L)prefs.getLong("used",0L)else 0L
        if(used+duration>900_000L)return@synchronized false
        prefs.edit().putLong("since",if(used==0L)now else since).putLong("used",used+duration).apply()
        true
    }
    /** The 45-second bootstrap supplies the reducer's 30-second baseline.
     * OS delivery can be delayed/denied; insufficient evidence never fires. */
    internal fun requestBootstrap(context:Context){
        val c=context.applicationContext
        if(!ContextSensorRegistry.hasLocationPermission(c)||!reserveBudget(c,45_000L))return
        val client=LocationServices.getFusedLocationProviderClient(c)
        val callback=object:LocationCallback(){override fun onLocationResult(result:LocationResult){
            if(!ContextSensorRegistry.hasPlaceCrossingInterest(c)) { client.removeLocationUpdates(this);return }
            result.locations.forEach{observe(c,it)}
        }}
        val request=LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY,5_000L)
            .setMinUpdateIntervalMillis(2_000L).setMaxUpdateDelayMillis(0L).setDurationMillis(45_000L).build()
        try {client.requestLocationUpdates(request,callback,Looper.getMainLooper())
            .addOnFailureListener{ContextDiagnostics.event(c,"location_baseline_failed")}
            Handler(Looper.getMainLooper()).postDelayed({client.removeLocationUpdates(callback)},45_000L)
        }catch(_:SecurityException){ContextDiagnostics.event(c,"location_baseline_permission_lost")}
    }
    fun observe(context:Context,location:Location){
        if(!location.hasAccuracy())return
        val received=SystemClock.elapsedRealtime();val event=location.elapsedRealtimeNanos/1_000_000L
        if(received-event !in 0..120_000L)return
        val fix=GeoPoint(location.latitude,location.longitude)
        for(row in ConditionalRuntime.store(context).all()){
            if(!ContextSensorRegistry.eligibleMode(row.mode,row.definitionJson)||row.canceled||row.consumed||(row.cursor.state in setOf(ContextState.EXHAUSTED,ContextState.CANCELED,ContextState.UNAVAILABLE)&&!ContextConditionTest.isWaiting(context,row.planId)))continue
            val stage=runCatching{JSONObject(row.definitionJson).getJSONArray("stages").getJSONObject(if(ContextConditionTest.isWaiting(context,row.planId))ContextConditionTest.session(context,row.planId)!!.getInt("stage")else row.cursor.stageOrdinal)}.getOrNull()?:continue
            val condition=stage.getJSONObject("condition")
            val refs=when(condition.getString("kind")){
                "property_departure_vehicle" -> buildList {
                    add(condition.getString("property") to condition.optLong("property_revision"))
                    condition.optString("road_exit").takeIf{it.isNotEmpty()}?.let{add(it to condition.optLong("road_exit_revision"))}
                }
                "place_enter","place_exit","place_and_walking" -> listOf(condition.getString("place") to condition.optLong("place_revision"))
                else -> emptyList()
            }
            for((placeId,revision) in refs){
                val place=ConditionalRuntime.store(context).place(placeId,revision)?:continue
                val center=place.getJSONObject("center")
                val polygon=place.optJSONArray("polygon")?.let{a->(0 until a.length()).map{v->a.getJSONObject(v).let{GeoPoint(it.getDouble("latitude"),it.getDouble("longitude"))}}}?:emptyList()
                val shape=PlaceShape(GeoPoint(center.getDouble("latitude"),center.getDouble("longitude")),place.optDouble("confirmation_radius_m",place.getDouble("radius_m")),place.optDouble("outer_margin_m",30.0),place.optString("category")=="nearby",polygon)
                val assessment=PlaceGeometry.assess(shape,fix,location.accuracy.toDouble())
                val prior=ConditionalRuntime.store(context).evidence(ContextConditionTest.evidenceKey(context,row.planId)).lastOrNull{it.placeId==placeId&&it.placeSide==PlaceSide.INSIDE&&it.latitude!=null&&it.longitude!=null}
                val displacement=prior?.let{PlaceGeometry.distance(GeoPoint(it.latitude!!,it.longitude!!),fix)}?.toFloat()
                val evidence=ContextEvidence(EvidenceKind.PLACE,"fused",row.cursor.generation,row.cursor.bootId,event,received,ContextClock.wall()-(received-event),row.hash,stage.getString("stage_id"),placeId,revision,assessment.side,accuracyMeters=location.accuracy,distanceBeyondOuterMeters=assessment.distanceBeyondOuterMeters.toFloat(),displacementFromInsideMeters=displacement,latitude=fix.latitude,longitude=fix.longitude)
                if(ContextConditionTest.isWaiting(context,row.planId))ContextConditionTest.acceptBatch(context,row.planId,listOf(evidence))else ConditionalRuntime.evidence(context,row.planId,evidence)
            }
        }
    }
    }
    override fun onDestroy(){callback?.let{client.removeLocationUpdates(it)};callback=null;handler.removeCallbacksAndMessages(null);super.onDestroy()}
}
