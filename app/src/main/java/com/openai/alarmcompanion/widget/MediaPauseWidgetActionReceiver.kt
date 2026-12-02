package com.openai.alarmcompanion.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager

/** The widget broadcast only persists a fixed request and enqueues work; no network runs here. */
class MediaPauseWidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SCHEDULE) return
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val app = context.applicationContext
        if (!MediaPauseWidgetOwnership.isOwned(app, id)) return
        val state = MediaPauseWidgetState(app)
        val request = try { state.begin(id, System.currentTimeMillis()) }
        catch (_: IllegalStateException) {
            state.setStatus(id, "Storage unavailable")
            runCatching { MediaPauseWidgetProvider.render(app, id) }
            return
        } ?: return
        runCatching { MediaPauseWidgetProvider.render(app, id) }
        try {
            val work = OneTimeWorkRequestBuilder<MediaPauseWidgetCreateWorker>()
                .setInputData(Data.Builder()
                    .putInt(MediaPauseWidgetCreateWorker.KEY_WIDGET_ID, id)
                    .putString(MediaPauseWidgetCreateWorker.KEY_REQUEST_ID, request.requestId)
                    .build())
                .build()
            WorkManager.getInstance(app).enqueueUniqueWork(
                "media-pause-widget-$id-${request.requestId}", ExistingWorkPolicy.KEEP, work
            )
        } catch (_: RuntimeException) {
            state.finish(id, request.requestId, "Could not queue · retry", true)
            runCatching { MediaPauseWidgetProvider.render(app, id) }
        }
    }

    companion object {
        const val ACTION_SCHEDULE = "com.openai.alarmcompanion.widget.SCHEDULE_MEDIA_PAUSE"
    }
}

internal object MediaPauseWidgetOwnership {
    fun isOwned(context: Context, id: Int): Boolean {
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return false
        val manager = AppWidgetManager.getInstance(context)
        return manager.getAppWidgetInfo(id)?.provider ==
            ComponentName(context, MediaPauseWidgetProvider::class.java)
    }
}
