package com.openai.alarmcompanion.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconcileWorkScheduler
import java.util.concurrent.Executors

class ScheduledActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EXECUTE) return
        val id = intent.getStringExtra(ScheduledActionIntentFactory.EXTRA_ACTION_ID) ?: return
        val revision = intent.getLongExtra(ScheduledActionIntentFactory.EXTRA_REVISION, -1L)
        if (revision <= 0) return
        val pending = goAsync()
        EXECUTOR.execute {
            try {
                ServiceLocator.scheduledActionDispatcher(context.applicationContext).dispatch(id, revision)
                runCatching { ReconcileWorkScheduler.enqueueImmediate(context.applicationContext, ReconcileTrigger.LIFECYCLE_RECOVERY) }
            } finally { pending.finish() }
        }
    }

    companion object {
        const val ACTION_EXECUTE = "com.openai.alarmcompanion.action.EXECUTE_SCHEDULED_ACTION"
        private val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
