package com.openai.alarmcompanion.reconcile

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Process-wide trigger coalescing. AlarmReconciler remains the only mutation path. */
object ReconciliationRuntime {
    private data class RuntimeState(
        val gate: ReconciliationGate,
        val executor: ExecutorService
    )

    @Volatile private var state: RuntimeState? = null

    private fun state(context: Context): RuntimeState = state ?: synchronized(this) {
        state ?: createState(context.applicationContext).also { state = it }
    }

    private fun createState(appContext: Context): RuntimeState {
        val gate = ReconciliationGate(ReconcilePass {
            runCatching { ServiceLocator.registerPendingPushToken(appContext) }
            val reconciler = ServiceLocator.reconciler(appContext)
            if (reconciler == null) {
                ReconcileSummary(0, 0, 0, 0, 0, 0, "bridge_not_configured:device credential unavailable")
            } else {
                // Conditional receipts precede lifecycle reports for their reserved activation IDs.
                runCatching { ConditionalRuntime.reconcile(appContext) }
                reconciler.reconcileOnce().also {
                    // Scheduled actions share the authenticated wake/reconciliation pass but cannot
                    // make alarm reconciliation fail.
                    runCatching { ServiceLocator.scheduledActionReconciler(appContext)?.reconcileOnce() }
                }
            }
        })
        return RuntimeState(
            gate = gate,
            executor = Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "alarm-reconcile-trigger").apply { isDaemon = true }
            }
        )
    }

    fun requestBlocking(context: Context, trigger: ReconcileTrigger): GateResult {
        val result = state(context).gate.request(trigger)
        runCatching { AlarmWidgetUpdater.requestUpdate(context) }
        return result
    }

    fun requestAsync(
        context: Context,
        trigger: ReconcileTrigger,
        callback: ((Result<GateResult>) -> Unit)? = null
    ) {
        val runtime = state(context)
        runtime.executor.execute {
            val result = runCatching { runtime.gate.request(trigger) }
            runCatching { AlarmWidgetUpdater.requestUpdate(context) }
            callback?.invoke(result)
        }
    }
}
