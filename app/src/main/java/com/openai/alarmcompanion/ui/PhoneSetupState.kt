package com.openai.alarmcompanion.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.ReadinessSnapshot
import com.openai.alarmcompanion.platform.AndroidMediaPauseExecutor
import com.openai.alarmcompanion.platform.NotificationFactory
import com.openai.alarmcompanion.platform.context.ContextSensorRegistry
import com.openai.alarmcompanion.reconcile.DeviceProtectedBridgeConfigProvider
import com.openai.alarmcompanion.reconcile.DeviceProtectedPushTokenStore
import com.openai.alarmcompanion.reconcile.ReconcileSummary

internal enum class PhoneSetupStep(val title: String) {
    PAIR("Pair this phone"),
    ALARMS("Alarm permissions"),
    CALENDAR("Google Calendar"),
    OPTIONAL("Optional connections");
}

internal enum class CalendarSetupStatus {
    ACCOUNT_NOT_CONFIGURED, PERMISSION_NEEDED, NO_WRITABLE_CALENDAR, CHECK_FAILED, AVAILABLE
}

internal enum class PhoneVerification {
    CONNECTION_UNCONFIRMED, HEALTH_UNCONFIRMED, CONFIRMED;

    companion object {
        fun from(summary: ReconcileSummary?) = when {
            summary == null || summary.fetchError != null -> CONNECTION_UNCONFIRMED
            summary.healthUploadError != null -> HEALTH_UNCONFIRMED
            else -> CONFIRMED
        }
    }
}

internal data class PhoneSetupChecks(
    val paired: Boolean,
    val alarms: ReadinessSnapshot,
    val alarmChannelEnabled: Boolean,
    val calendar: CalendarSetupStatus,
    val mediaAccess: Boolean,
    val locationAccess: Boolean,
    val pushRegistered: Boolean
) {
    val alarmPermissionsReady: Boolean
        get() = alarms.exactAlarmCapable && alarms.notificationsEnabled &&
            alarmChannelEnabled && alarms.fullScreenIntentAllowed

    fun resumeStep(skippedCalendar: Boolean): PhoneSetupStep = when {
        !paired -> PhoneSetupStep.PAIR
        !alarmPermissionsReady -> PhoneSetupStep.ALARMS
        calendar != CalendarSetupStatus.AVAILABLE && !skippedCalendar -> PhoneSetupStep.CALENDAR
        else -> PhoneSetupStep.OPTIONAL
    }

    companion object {
        fun hasSavedPairing(context: Context): Boolean {
            val saved = DeviceProtectedBridgeConfigProvider(context).load() ?: return false
            saved.secret.fill(0)
            return true
        }

        fun read(context: Context): PhoneSetupChecks {
            val saved = DeviceProtectedBridgeConfigProvider(context).load()
            saved?.secret?.fill(0)
            val manager = context.getSystemService(NotificationManager::class.java)
            val channelEnabled = manager.getNotificationChannel(NotificationFactory.CHANNEL_ID)?.let {
                it.importance >= NotificationManager.IMPORTANCE_HIGH
            } ?: true
            return PhoneSetupChecks(
                paired = saved != null,
                alarms = ServiceLocator.readiness(context).snapshot(),
                alarmChannelEnabled = channelEnabled,
                calendar = calendarStatus(context),
                mediaAccess = AndroidMediaPauseExecutor.hasNotificationListenerAccess(context),
                locationAccess = ContextSensorRegistry.optedIn(context) && ContextSensorRegistry.hasLocationPermission(context),
                pushRegistered = DeviceProtectedPushTokenStore(context).load()?.isRegisteredFor(saved?.keyId) == true
            )
        }

        private fun calendarStatus(context: Context): CalendarSetupStatus {
            if (GoogleAccountPolicy.AUTHORIZED_EMAIL.isBlank()) return CalendarSetupStatus.ACCOUNT_NOT_CONFIGURED
            if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED
            ) return CalendarSetupStatus.PERMISSION_NEEDED
            return runCatching {
                if (CalendarEditor(context).writableCalendars().isEmpty()) CalendarSetupStatus.NO_WRITABLE_CALENDAR
                else CalendarSetupStatus.AVAILABLE
            }.getOrDefault(CalendarSetupStatus.CHECK_FAILED)
        }
    }
}

/** Stores only navigation choices; permission and pairing status are read from their sources. */
internal class PhoneSetupProgress(context: Context) {
    private val prefs = context.getSharedPreferences("phone_setup", Context.MODE_PRIVATE)

    fun shouldOpenOnLaunch(paired: () -> Boolean): Boolean = when (prefs.getString("launch", null)) {
        "closed" -> false
        "started" -> true
        else -> !paired()
    }

    fun begin() = prefs.edit().putString("launch", "started").apply()

    fun close() = prefs.edit().putString("launch", "closed").apply()

    val skippedCalendar: Boolean get() = prefs.getBoolean("calendar_skipped", false)

    fun skipCalendar() = prefs.edit().putBoolean("calendar_skipped", true).apply()
}
