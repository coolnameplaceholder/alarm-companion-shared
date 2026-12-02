package com.openai.alarmcompanion.platform

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.openai.alarmcompanion.core.AlarmReadinessProvider
import com.openai.alarmcompanion.core.ReadinessSnapshot

class ReadinessChecker(private val context: Context) : AlarmReadinessProvider {
    override fun snapshot(): ReadinessSnapshot {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val powerManager = context.getSystemService(PowerManager::class.java)

        val exact = Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms()
        val notificationPermission = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val notificationsEnabled = notificationPermission && notificationManager.areNotificationsEnabled()
        val fullScreen = Build.VERSION.SDK_INT < 34 || notificationManager.canUseFullScreenIntent()
        val ignoringOptimizations = powerManager.isIgnoringBatteryOptimizations(context.packageName)
        val battery = readBatteryState()

        val detail = buildList {
            if (!exact) add("exact_alarm_unavailable")
            if (!notificationsEnabled) add("notifications_disabled")
            if (!fullScreen) add("full_screen_intent_disabled")
            if (!ignoringOptimizations) add("battery_optimization_active")
        }.joinToString(",").ifBlank { null }

        return ReadinessSnapshot(
            exactAlarmCapable = exact,
            notificationsEnabled = notificationsEnabled,
            fullScreenIntentAllowed = fullScreen,
            ignoringBatteryOptimizations = ignoringOptimizations,
            powerSaveMode = powerManager.isPowerSaveMode,
            deviceIdleMode = Build.VERSION.SDK_INT >= 23 && powerManager.isDeviceIdleMode,
            detail = detail,
            batteryPercent = battery.first,
            charging = battery.second
        )
    }

    private fun readBatteryState(): Pair<Int?, Boolean?> {
        val intent: Intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null to null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) ((level * 100L) / scale).toInt().coerceIn(0, 100) else null
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = if (status < 0) null else status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return percent to charging
    }
}
