package com.openai.alarmcompanion.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconcileWorkScheduler
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.SnoozeEngine
import com.openai.alarmcompanion.core.SystemClock
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater
import java.util.concurrent.Executors

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return
        val appContext = context.applicationContext
        val pending = goAsync()
        EXECUTOR.execute {
            try {
                val key = RecoveryGenerationProvider.key(appContext, action)
                SnoozeEngine(ServiceLocator.store(appContext), ServiceLocator.scheduler(appContext), SystemClock()).recoverPending()
                RearmCoordinator(appContext).recover(action, key)
                ScheduledActionRecovery(appContext).recover()

                // Network work is never required for already-local alarms. Once normal boot/package
                // lifecycle permits WorkManager, request a pass to flush durable reports/fetch newer
                // desired state. Failure here cannot undo local recovery.
                if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
                    runCatching { com.openai.alarmcompanion.reconcile.ConditionalRuntime.recover(appContext) }
                    runCatching { ReconcileWorkScheduler.enqueueImmediate(appContext, ReconcileTrigger.LIFECYCLE_RECOVERY) }
                    runCatching { AlarmWidgetUpdater.requestUpdate(appContext) }
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
        private val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
