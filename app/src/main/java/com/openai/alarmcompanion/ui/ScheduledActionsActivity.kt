package com.openai.alarmcompanion.ui

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.ScheduledActionState
import com.openai.alarmcompanion.platform.AndroidMediaPauseExecutor
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import com.openai.alarmcompanion.widget.MediaPauseWidgetProvider
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors

class ScheduledActionsActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var content: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(32), dp(22), dp(28))
        }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.rgb(248,250,252)); addView(content) })
    }

    override fun onResume() { super.onResume(); render(); ReconciliationRuntime.requestAsync(this, ReconcileTrigger.MANUAL) { runOnUiThread(::render) } }

    private fun render() {
        content.removeAllViews()
        content.addView(label("MEDIA PAUSE TIMERS", 27, true))
        content.addView(label("At the scheduled time, Alarm Companion pauses every playing app that exposes standard Android media controls. It never sends Play or a toggle command.", 15, false))
        val widgetManager = AppWidgetManager.getInstance(this)
        if (widgetManager.isRequestPinAppWidgetSupported) {
            content.addView(button("Add media pause widget") {
                widgetManager.requestPinAppWidget(ComponentName(this, MediaPauseWidgetProvider::class.java), null, null)
            })
        }
        val access = AndroidMediaPauseExecutor.hasNotificationListenerAccess(this)
        content.addView(label(if (access) "Media control access is ready" else "Media control access is required", 17, true).apply { setPadding(0, dp(22), 0, dp(8)) })
        if (!access) content.addView(button("Open notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) })
        val rows = ServiceLocator.scheduledActionStore(this).list().filter {
            it.state == ScheduledActionState.PENDING || it.state == ScheduledActionState.EXECUTING ||
                (it.state in setOf(ScheduledActionState.FAILED, ScheduledActionState.EXPIRED) && System.currentTimeMillis() - it.updatedAtEpochMs < 7 * 86_400_000L)
        }
        content.addView(label("Scheduled", 20, true).apply { setPadding(0, dp(24), 0, dp(8)) })
        if (rows.isEmpty()) content.addView(label("No pending media pauses.", 16, false))
        rows.forEach { record ->
            val time = FORMAT.format(Instant.ofEpochMilli(record.executeAtEpochMs).atZone(ZoneId.systemDefault()))
            val status = when (record.state) {
                ScheduledActionState.PENDING -> if (record.resultCode == "scheduled") "Scheduled on this phone" else if (record.resultCode != null) "Not scheduled · check exact-alarm access" else "Pending"
                ScheduledActionState.EXECUTING -> "Running"
                ScheduledActionState.FAILED -> "Failed · ${friendly(record.resultCode)}"
                ScheduledActionState.EXPIRED -> "Expired without running"
                else -> record.state.name.lowercase().replaceFirstChar(Char::uppercase)
            }
            content.addView(label("Pause media · $time\n$status", 17, true).apply { setPadding(dp(14), dp(14), dp(14), dp(8)) })
            if (record.state in setOf(ScheduledActionState.PENDING, ScheduledActionState.EXECUTING)) {
                content.addView(button("Cancel media pause") { cancel(record.actionId) })
            }
        }
        content.addView(button("Back", ::finish).apply { setPadding(0, dp(14), 0, 0) })
    }

    private fun cancel(actionId: String) {
        executor.execute {
            val transport = ServiceLocator.bridgeTransport(this)
            val result = runCatching {
                requireNotNull(transport) { "Phone is not paired" }
                val desired = transport.cancelScheduledAction(UUID.randomUUID().toString(), actionId)
                ServiceLocator.scheduledActionCoordinator(this).apply(desired)
            }
            runOnUiThread {
                if (result.isFailure) android.widget.Toast.makeText(this, "Couldn't cancel. Check connection and try again.", android.widget.Toast.LENGTH_LONG).show()
                render()
            }
        }
    }

    private fun friendly(code: String?) = when (code) {
        "media_control_permission_missing" -> "notification access is off"
        "media_pause_partial_failure" -> "some apps could not be paused"
        else -> "media could not be paused"
    }
    private fun label(value: String, size: Int, bold: Boolean) = TextView(this).apply {
        text = value; textSize = size.toFloat(); setTextColor(Color.rgb(15,23,42)); if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }
    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; minHeight = dp(52); gravity = Gravity.CENTER; setOnClickListener { action() }
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    override fun onDestroy() { executor.shutdownNow(); super.onDestroy() }

    companion object {
        const val ACTION_SHOW = "com.openai.alarmcompanion.action.SHOW_SCHEDULED_ACTIONS"
        private val FORMAT = DateTimeFormatter.ofPattern("EEE, MMM d · h:mm a")
    }
}
