package com.openai.alarmcompanion.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Cosmetic invalidation only. Callers must never depend on this for alarm delivery. */
object AlarmWidgetUpdater {
    private val pending=AtomicBoolean(false)
    private val executor=Executors.newSingleThreadScheduledExecutor { task -> Thread(task,"alarm-widget-invalidate").apply{isDaemon=true} }

    fun requestUpdate(context: Context) {
        val app = context.applicationContext
        if(!pending.compareAndSet(false,true))return
        executor.schedule({pending.set(false);sendUpdate(app)},150,TimeUnit.MILLISECONDS)
    }

    private fun sendUpdate(app:Context) {
        val provider = ComponentName(app, AlarmDashboardWidgetProvider::class.java)
        val ids = AppWidgetManager.getInstance(app).getAppWidgetIds(provider)
        if (ids.isEmpty()) return
        app.sendBroadcast(Intent(app, AlarmDashboardWidgetProvider::class.java).apply {
            action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
        })
    }
}
