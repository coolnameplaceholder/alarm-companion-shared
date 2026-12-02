package com.openai.alarmcompanion.reconcile

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

class AlarmReconcileWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val trigger = inputData.getString(KEY_TRIGGER)
            ?.let { runCatching { ReconcileTrigger.valueOf(it) }.getOrNull() }
            ?: ReconcileTrigger.PERIODIC_FALLBACK

        val gateResult = try {
            ReconciliationRuntime.requestBlocking(applicationContext, trigger)
        } catch (_: RuntimeException) {
            return Result.retry()
        }

        return if (FallbackRetryPolicy.shouldRetry(gateResult.summary)) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        const val KEY_TRIGGER = "reconcile_trigger"
    }
}
