package com.openai.alarmcompanion.ui

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.openai.alarmcompanion.platform.ActiveAlarmControls
import com.openai.alarmcompanion.platform.AlarmIntentFactory
import com.openai.alarmcompanion.platform.AlarmService

/** Always reachable in the main app, regardless of date, filters, server or notification visibility. */
class RingingAlarmPanel(private val activity: Activity) : LinearLayout(activity) {
    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply { setColor(0xff451a22.toInt()); cornerRadius = dp(18).toFloat() }
        elevation = dp(8).toFloat()
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = GONE
    }

    fun refresh() {
        val records = ActiveAlarmControls.current(activity)
        removeAllViews()
        visibility = if (records.isEmpty()) GONE else VISIBLE
        if (records.isEmpty()) return
        addView(TextView(activity).apply {
            text = if (ActiveAlarmControls.dismissalPending) "Dismissal needs retry" else if (records.size == 1) "Ringing reminder" else "${records.size} ringing reminders"
            textSize = 17f; setTextColor(Color.WHITE)
        })
        val rows = LinearLayout(activity).apply { orientation = VERTICAL }
        for (record in records) rows.addView(Button(activity).apply {
            text = "Open controls · ${record.label}"
            isAllCaps = false; minHeight = dp(48); maxLines = 2; setTextColor(Color.WHITE)
            textSize = 14f; setPadding(dp(12),dp(6),dp(12),dp(6))
            background = GradientDrawable().apply { setColor(0xff64313b.toInt()); cornerRadius = dp(12).toFloat() }
            setOnClickListener { activity.startActivity(AlarmIntentFactory.showIntent(activity, record.alarmId, record.revision)) }
        }, LayoutParams(-1, -2).apply { topMargin=dp(8) })
        addView(ScrollView(activity).apply { addView(rows) }, LayoutParams(-1, if (records.size > 2) dp(112) else -2))
        addView(Button(activity).apply {
            text = "Stop ringing"
            contentDescription = if (records.size == 1) "Stop ringing reminder" else "Stop all ringing reminders"
            isAllCaps = false; minHeight = dp(52); setTextColor(Color.WHITE)
            textSize=16f
            background = GradientDrawable().apply { setColor(0xffb91c1c.toInt()); cornerRadius = dp(12).toFloat() }
            setOnClickListener { AlarmService.dismissAll(activity) }
        }, LayoutParams(-1, -2).apply { topMargin=dp(8) })
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
