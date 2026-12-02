package com.openai.alarmcompanion.platform.context

import com.openai.alarmcompanion.core.context.ContextClock
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import java.util.concurrent.Executors

/** Silent eligibility wake. Actual time is checked on each reduction. */
object ContextControlWake {
    private const val ACTION="com.openai.alarmcompanion.CONTEXT_CONTROL_WAKE"
    @Synchronized fun schedule(context:Context,atEpochMs:Long) {
        if(atEpochMs==Long.MAX_VALUE || atEpochMs <= ContextClock.wall())return
        val prefs=context.getSharedPreferences("context_control_wake",Context.MODE_PRIVATE)
        val existing=prefs.getLong("scheduled_at",0L)
        if(existing>ContextClock.wall() && existing<=atEpochMs)return
        val alarm=context.getSystemService(AlarmManager::class.java)?:return
        val intent=Intent(context,ContextControlReceiver::class.java).setAction(ACTION)
        val pending=PendingIntent.getBroadcast(context,0xC071,intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,atEpochMs,pending)
        prefs.edit().putLong("scheduled_at",atEpochMs).apply()
    }
    @Synchronized fun clear(context:Context){context.getSharedPreferences("context_control_wake",Context.MODE_PRIVATE).edit().remove("scheduled_at").apply()}
}

class ContextControlReceiver:BroadcastReceiver(){
    override fun onReceive(context:Context,intent:Intent){
        if(intent.action!="com.openai.alarmcompanion.CONTEXT_CONTROL_WAKE")return
        val pending=goAsync()
        executor.execute{try{ContextControlWake.clear(context);ConditionalRuntime.tick(context.applicationContext)}finally{pending.finish()}}
    }
    companion object{private val executor=Executors.newSingleThreadExecutor()}
}
