package com.openai.alarmcompanion.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.res.ColorStateList
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.openai.alarmcompanion.platform.AndroidMediaPauseExecutor
import com.openai.alarmcompanion.ui.ScheduledActionsActivity

class MediaPauseWidgetConfigActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (!MediaPauseWidgetOwnership.isOwned(this, id)) { finish(); return }
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        val state = MediaPauseWidgetState(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(Color.rgb(248, 250, 252))
        }
        val title = TextView(this).apply {
            text = "Pause media after"
            textSize = 23f
            setTextColor(Color.rgb(15, 23, 42))
        }
        val minutes = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setText(state.minutes(id).toString())
            selectAll()
            hint = "Minutes"
            contentDescription = "Minutes until media pause"
            setTextColor(Color.rgb(15, 23, 42))
            setHintTextColor(Color.rgb(100, 116, 139))
            backgroundTintList = ColorStateList.valueOf(Color.rgb(71, 85, 105))
        }
        val helper = TextView(this).apply {
            text = "Enter 1 to ${MediaPauseWidgetPolicy.MAX_MINUTES} minutes. Tapping the widget schedules the pause immediately." +
                if (state.pendingRequest(id) != null) " An earlier request remains pending; this preset applies after it finishes." else ""
            textSize = 14f
            setTextColor(Color.rgb(71, 85, 105))
        }
        val save = Button(this).apply {
            text = "Save widget"
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(37, 99, 235))
            setOnClickListener {
                val value = MediaPauseWidgetPolicy.minutes(minutes.text.toString())
                if (value == null) {
                    minutes.error = "Enter 1 to ${MediaPauseWidgetPolicy.MAX_MINUTES} minutes"
                    return@setOnClickListener
                }
                state.saveMinutes(id, value)
                MediaPauseWidgetProvider.render(this@MediaPauseWidgetConfigActivity, id)
                setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                finish()
            }
        }
        val timers = Button(this).apply {
            text = if (AndroidMediaPauseExecutor.hasNotificationListenerAccess(this@MediaPauseWidgetConfigActivity))
                "Media pause timers" else "Enable media access · timers"
            isAllCaps = false
            setTextColor(Color.rgb(15, 23, 42))
            setOnClickListener { startActivity(Intent(this@MediaPauseWidgetConfigActivity, ScheduledActionsActivity::class.java)) }
        }
        root.addView(title)
        root.addView(minutes)
        root.addView(helper)
        root.addView(save)
        root.addView(timers)
        root.gravity = Gravity.CENTER_VERTICAL
        setContentView(root)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
