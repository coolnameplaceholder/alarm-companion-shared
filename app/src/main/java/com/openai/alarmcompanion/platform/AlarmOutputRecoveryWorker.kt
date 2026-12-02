package com.openai.alarmcompanion.platform

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.BackoffPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.openai.alarmcompanion.ServiceLocator
import java.util.concurrent.TimeUnit

/**
 * Durable watchdog for the FIRED -> foreground output boundary. WorkManager persists this work
 * outside the app process. While an alarm remains active, each pass schedules a successor before
 * asking the service to re-establish the coalesced output session.
 */
class AlarmOutputRecoveryWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val active = runCatching { ServiceLocator.store(applicationContext).listActiveOutputCandidates() }
            .getOrElse { return Result.retry() }
        if (active.isEmpty()) return Result.success()

        active.forEach { record ->
            runCatching { AlarmService.startAlarm(applicationContext, record.alarmId, record.revision) }
        }
        // Retry is intentional: WorkManager persists the chain and applies bounded backoff while
        // any alarm is active. Dismissal makes the next pass complete successfully.
        return Result.retry()
    }

    companion object {
        private const val UNIQUE_NAME = "active-alarm-output-watchdog"
        fun arm(context: Context) {
            val work = OneTimeWorkRequestBuilder<AlarmOutputRecoveryWorker>()
                .setInitialDelay(5L, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 45L, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, work)
        }
    }
}
