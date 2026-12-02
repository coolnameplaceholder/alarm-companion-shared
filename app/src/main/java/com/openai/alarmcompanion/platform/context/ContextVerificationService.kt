package com.openai.alarmcompanion.platform.context

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*

/** Shared silent health service: bounded AR bursts, or cheap native steps for eligible brief rules. */
class ContextVerificationService:Service() {
    companion object {
        @Volatile internal var running=false;private set
        @Volatile internal var currentDeadline=0L;private set
        @Volatile internal var stepMonitoring=false;private set
    }
    private val handler=Handler(Looper.getMainLooper())
    private var ready=false
    override fun onBind(intent:Intent?):IBinder?=null
    override fun onCreate(){
        super.onCreate()
        val manager=getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("context_motion_verification","Condition checks",NotificationManager.IMPORTANCE_LOW).apply{setSound(null,null);enableVibration(false)})
        val steps=ContextStepSensor.wanted(this)&&ContextStepSensor.available(this)
        val n=androidx.core.app.NotificationCompat.Builder(this,"context_motion_verification").setSmallIcon(android.R.drawable.ic_menu_recent_history).setContentTitle(if(steps)"Waiting for walking"else "Checking a reminder condition").setContentText(if(steps)"Walking reminders active · no sound"else "Temporary motion check · no sound").setOngoing(true).setSilent(true).build()
        ready=runCatching{
            if(Build.VERSION.SDK_INT>=34)startForeground(0xC072,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)else startForeground(0xC072,n)
        }.isSuccess
        running=ready
        ConditionTestDiagnostics.service(this,if(ready)"running"else "failed")
        if(!ready){ContextDiagnostics.event(this,"verification_service_restricted");stopSelf()}
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        // A sticky restart reconciles generations before attaching native sensor events.
        ContextSensorRegistry.reconcile(this)
        val steps=ContextStepSensor.wanted(this)&&ContextStepSensor.available(this)
        if(ready&&steps)ContextStepSensor.reconcile(this)else ContextStepSensor.stop(this)
        val until=getSharedPreferences(ContextSensorRegistry.PREFS,MODE_PRIVATE).getLong("verify_until",0)
        currentDeadline=until;stepMonitoring=steps
        if(!ready||(!steps&&until<=SystemClock.elapsedRealtime())){stopSelf();return START_NOT_STICKY}
        handler.removeCallbacksAndMessages(null)
        if(until>SystemClock.elapsedRealtime())handler.postDelayed({
            ContextSensorRegistry.expireVerification(this,until)
            val current=getSharedPreferences(ContextSensorRegistry.PREFS,MODE_PRIVATE).getLong("verify_until",0)
            if(current>SystemClock.elapsedRealtime()||ContextStepSensor.wanted(this))onStartCommand(null,0,startId)else stopSelf()
        },until-SystemClock.elapsedRealtime())
        return if(steps)START_STICKY else START_NOT_STICKY
    }
    override fun onDestroy(){running=false;currentDeadline=0;stepMonitoring=false;handler.removeCallbacksAndMessages(null);ContextStepSensor.stop(this);if(ready)ConditionTestDiagnostics.service(this,"off");super.onDestroy()}
}
