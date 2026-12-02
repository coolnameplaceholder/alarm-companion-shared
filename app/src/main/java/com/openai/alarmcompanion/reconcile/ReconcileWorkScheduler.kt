package com.openai.alarmcompanion.reconcile

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object ReconcileWorkScheduler {
    private const val PERIODIC_WORK_NAME = "alarm-reconcile-periodic-v1"
    private const val IMMEDIATE_WORK_NAME = "alarm-reconcile-immediate-v1"
    private const val PERIOD_MINUTES = 30L
    private const val FLEX_MINUTES = 15L

    private fun networkConstraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun ensurePeriodic(context: Context) {
        val request = PeriodicWorkRequest.Builder(
            AlarmReconcileWorker::class.java,
            PERIOD_MINUTES,
            TimeUnit.MINUTES,
            FLEX_MINUTES,
            TimeUnit.MINUTES
        )
            .setConstraints(networkConstraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .addTag(PERIODIC_WORK_NAME)
            .build()

        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }

    fun enqueueImmediate(context: Context, trigger: ReconcileTrigger) {
        val input = Data.Builder()
            .putString(AlarmReconcileWorker.KEY_TRIGGER, trigger.name)
            .build()
        val request = OneTimeWorkRequest.Builder(AlarmReconcileWorker::class.java)
            .setInputData(input)
            .setConstraints(networkConstraints())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.SECONDS)
            .addTag(IMMEDIATE_WORK_NAME)
            .build()

        // A hint that arrives while work is active gets a follow-up pass rather than replacing/cancelling it.
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            IMMEDIATE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }
}
