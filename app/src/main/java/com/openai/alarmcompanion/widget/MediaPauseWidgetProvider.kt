package com.openai.alarmcompanion.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.TypedValue
import android.widget.RemoteViews
import com.openai.alarmcompanion.R

class MediaPauseWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { render(context, it) }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        val state = MediaPauseWidgetState(context)
        ids.forEach(state::remove)
    }

    companion object {
        fun render(context: Context, id: Int) {
            val state = MediaPauseWidgetState(context)
            val views = RemoteViews(context.packageName, R.layout.widget_media_pause).apply {
                val configured = state.isConfigured(id)
                val delay = if (configured) MediaPauseWidgetPolicy.delayLabel(state.minutes(id)) else "Set time"
                setTextViewText(R.id.media_pause_minutes, delay)
                setTextViewTextSize(R.id.media_pause_minutes, TypedValue.COMPLEX_UNIT_SP, if (delay.length > 6) 15f else 20f)
                setTextViewText(R.id.media_pause_status, state.status(id))
                val intent = if (configured) PendingIntent.getBroadcast(
                    context, id,
                    Intent(context, MediaPauseWidgetActionReceiver::class.java).apply {
                        action = MediaPauseWidgetActionReceiver.ACTION_SCHEDULE
                        data = Uri.parse("alarm-companion-media-pause://schedule/$id")
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                ) else PendingIntent.getActivity(
                    context, id,
                    Intent(context, MediaPauseWidgetConfigActivity::class.java).apply {
                        action = AppWidgetManager.ACTION_APPWIDGET_CONFIGURE
                        data = Uri.parse("alarm-companion-media-pause://configure/$id")
                        putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                setOnClickPendingIntent(R.id.media_pause_root, intent)
            }
            AppWidgetManager.getInstance(context).updateAppWidget(id, views)
        }
    }
}
