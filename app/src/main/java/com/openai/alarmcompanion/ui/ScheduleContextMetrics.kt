package com.openai.alarmcompanion.ui

import android.content.Context

data class ScheduleContextMetricsSnapshot(
    val lastLatencyMs: Long?,
    val failureCount: Int,
    val lastSuccessAtEpochMs: Long?
)

/** Small device-protected diagnostic record; never participates in alarm execution. */
class ScheduleContextMetrics(context: Context) {
    private val preferences = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("schedule_context_metrics_v1", Context.MODE_PRIVATE)

    fun record(result: ScheduleContextResult, nowEpochMs: Long = System.currentTimeMillis()) {
        val complete = result.calendarAvailable && result.alarmCompanionAvailable
        preferences.edit()
            .putLong("last_latency_ms", result.latencyMs.coerceAtLeast(0))
            .putInt("failure_count", if (complete) preferences.getInt("failure_count", 0) else preferences.getInt("failure_count", 0) + 1)
            .apply { if (complete) putLong("last_success_at", nowEpochMs) }
            .apply()
    }

    fun snapshot() = ScheduleContextMetricsSnapshot(
        lastLatencyMs = preferences.getLong("last_latency_ms", -1).takeIf { it >= 0 },
        failureCount = preferences.getInt("failure_count", 0).coerceAtLeast(0),
        lastSuccessAtEpochMs = preferences.getLong("last_success_at", -1).takeIf { it >= 0 }
    )
}
