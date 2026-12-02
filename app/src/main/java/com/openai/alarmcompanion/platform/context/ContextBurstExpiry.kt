package com.openai.alarmcompanion.platform.context

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.Executors

/** Independent process-death cleanup. Android idle quotas can delay this backup;
 * the foreground timer and every callback also check the persisted deadline. */
object ContextBurstExpiry {
    private const val ACTION="com.openai.alarmcompanion.CONTEXT_BURST_EXPIRY"
    fun arm(c:Context,until:Long){
        if(until<=SystemClock.elapsedRealtime())return
        val manager=c.getSystemService(AlarmManager::class.java)?:return
        val pi=PendingIntent.getBroadcast(c,0xC073,Intent(c,ContextBurstExpiryReceiver::class.java).setAction(ACTION),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        runCatching{
            if(Build.VERSION.SDK_INT<31||manager.canScheduleExactAlarms())manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,until,pi)
            else manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,until,pi)
        }.onFailure{ContextDiagnostics.event(c,"verification_cleanup_wake_failed")}
    }
}
class ContextBurstExpiryReceiver:BroadcastReceiver(){
    override fun onReceive(c:Context,intent:Intent){
        if(intent.action!="com.openai.alarmcompanion.CONTEXT_BURST_EXPIRY")return
        val pending=goAsync()
        executor.execute{try{
            ContextSensorRegistry.expireVerification(c)
            val until=c.getSharedPreferences(ContextSensorRegistry.PREFS,Context.MODE_PRIVATE).getLong("verify_until",0)
            if(until>SystemClock.elapsedRealtime())ContextBurstExpiry.arm(c,until)
        }finally{pending.finish()}}
    }
    companion object{private val executor=Executors.newSingleThreadExecutor()}
}
