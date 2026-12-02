package com.openai.alarmcompanion.widget

import android.app.AlarmManager
import android.content.Context
import android.os.Build
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.ScheduledActionApplyOutcome
import com.openai.alarmcompanion.core.ScheduledActionState
import com.openai.alarmcompanion.platform.AndroidMediaPauseExecutor
import com.openai.alarmcompanion.reconcile.BridgeTransportException
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconcileWorkScheduler
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Sends a tapped, fixed-time command once. WorkManager never times or executes the media pause. */
class MediaPauseWidgetCreateWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val app = applicationContext
        val id = inputData.getInt(KEY_WIDGET_ID, -1)
        val requestId = inputData.getString(KEY_REQUEST_ID) ?: return Result.success()
        if (!MediaPauseWidgetOwnership.isOwned(app, id)) return Result.success()
        val state = MediaPauseWidgetState(app)
        val request = state.pendingRequest(id)?.takeIf { it.requestId == requestId } ?: return Result.success()
        try {
            if (request.executeAtEpochMs <= System.currentTimeMillis()) {
                state.finish(id, requestId, "Time passed · tap again", false)
                return Result.success()
            }
            if (!AndroidMediaPauseExecutor.hasNotificationListenerAccess(app)) {
                state.finish(id, requestId, "Enable media access", true)
                return Result.success()
            }
            val alarmManager = app.getSystemService(AlarmManager::class.java)
            if (Build.VERSION.SDK_INT >= 31 && !alarmManager.canScheduleExactAlarms()) {
                state.finish(id, requestId, "Exact alarms unavailable", true)
                return Result.success()
            }
            val transport = ServiceLocator.bridgeTransport(app)
            if (transport == null) {
                state.finish(id, requestId, "Pair phone to schedule", true)
                return Result.success()
            }
            val desired = transport.createMediaPause(requestId, request.executeAtEpochMs)
            if (desired.cancelled) {
                state.finish(id, requestId, "Timer cancelled · tap again", false)
            } else if (desired.executeAtEpochMs <= System.currentTimeMillis()) {
                state.finish(id, requestId, "Time passed · tap again", false)
            } else {
                val result = ServiceLocator.scheduledActionCoordinator(app).apply(desired)
                runCatching { ReconcileWorkScheduler.enqueueImmediate(app, ReconcileTrigger.MANUAL) }
                val local = ServiceLocator.scheduledActionStore(app).get(desired.actionId)
                val armed = result.outcome !in setOf(ScheduledActionApplyOutcome.CONFLICT, ScheduledActionApplyOutcome.STALE) &&
                    local?.state == ScheduledActionState.PENDING && local?.resultCode == "scheduled"
                val label = if (armed) "Last set · ${TIME.format(Instant.ofEpochMilli(desired.executeAtEpochMs).atZone(ZoneId.systemDefault()))}"
                    else "Accepted; phone not armed"
                state.finish(id, requestId, label, !armed)
            }
        } catch (error: BridgeTransportException) {
            val status = when (error.code) {
                "http_404" -> "Server update needed"
                "http_401" -> "Pairing expired"
                "network_failure", "connection_open_failed" -> "Connection failed · retry"
                else -> "Could not schedule · retry"
            }
            state.finish(id, requestId, status, error.code !in setOf("http_400", "http_401", "http_404"))
        } catch (_: Exception) {
            state.finish(id, requestId, "Could not schedule · retry", true)
        } finally {
            runCatching { MediaPauseWidgetProvider.render(app, id) }
        }
        return Result.success() // A later tap deliberately retries the same canonical request ID.
    }

    companion object {
        const val KEY_WIDGET_ID = "widget_id"
        const val KEY_REQUEST_ID = "request_id"
        private val TIME = DateTimeFormatter.ofPattern("h:mm a")
    }
}
