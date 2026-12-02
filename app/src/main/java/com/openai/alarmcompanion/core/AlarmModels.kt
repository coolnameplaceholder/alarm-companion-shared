package com.openai.alarmcompanion.core

import com.openai.alarmcompanion.time.AlarmTimeException
import com.openai.alarmcompanion.time.OneTimeAlarmTime

enum class AlarmMode {
    LOUD,
    VIBRATE,
    SILENT,
    NONE,
    GENTLE,
    URGENT;

    val userPolicyName: String get() = when (this) {
        LOUD, URGENT -> "Loud"
        VIBRATE -> "Vibrate"
        GENTLE -> "Gentle"
        NONE -> "None"
        SILENT -> "Legacy silent"
    }
}

enum class ScheduleEntityKind { EVENT, REMINDER }

enum class AlarmState {
    RECEIVED,
    VALIDATED,
    PERSISTED,
    DEFERRED,
    ARMED,
    FIRED,
    OUTPUT_STARTED,
    DISMISSED,
    CANCELED,
    ERROR
}

enum class AlarmEventType {
    PERSISTED,
    PERSISTED_RETRY,
    ARMED,
    ERROR,
    CANCELED,
    FIRED,
    STALE_FIRE_SUPPRESSED,
    OUTPUT_STARTED,
    SOUND_STARTED,
    VIBRATION_STARTED,
    SNOOZED,
    DISMISSED,
    REARMED_AFTER_BOOT,
    ARMED_INFERRED_FROM_FIRE,
    MISSED_DURING_DEVICE_OFFLINE,
    SAFETY_TIMEOUT
}

enum class RecoveryOutcome {
    REARMED,
    MISSED
}

/** Authenticated linkage for one pre-armed daily arrival-or-cutoff alarm. */
data class DailyCycleAlarm(
    val routineId: String,
    val cycleDate: String,
    val cutoffAtEpochMs: Long
)

data class DailyAlarmCheckpoint(
    val alarmId: String,
    val revision: Long,
    val cycle: DailyCycleAlarm,
    val qualifiedAtEpochMs: Long? = null,
    val earlyFireAtEpochMs: Long? = null,
    val firstFiredAtEpochMs: Long? = null,
    val suppressed: Boolean = false
) {
    companion object { const val MAX_EARLY_DELIVERY_AGE_MS = 120_000L }
}

data class ScheduleAlarmCommand(
    val alarmId: String,
    val revision: Long,
    val fireAtEpochMs: Long,
    val displayTimezone: String,
    val label: String,
    val mode: AlarmMode,
    val serverCommandId: String?,
    val entityKind: ScheduleEntityKind = ScheduleEntityKind.REMINDER,
    val durationMinutes: Int = 0,
    val allDay: Boolean = false,
    val notes: String? = null,
    val location: String? = null,
    /** 1 = Normal; 2 = High. Alert delivery remains an independent property. */
    val priorityLevel: Int = 1,
    val noteTitle: String? = null,
    val notesPreview: String = "body",
    val dailyCycle: DailyCycleAlarm? = null
) {
    fun validate(nowEpochMs: Long): String? {
        if (alarmId.isBlank()) return "alarm_id_empty"
        if (revision <= 0) return "revision_must_be_positive"
        if (fireAtEpochMs <= nowEpochMs) return "fire_time_not_future"
        if (label.isBlank()) return "label_empty"
        if (label.length > 200) return "label_too_long"
        if (durationMinutes !in 0..10_080) return "invalid_duration"
        if (entityKind == ScheduleEntityKind.EVENT && durationMinutes < 1) return "event_requires_duration"
        if (entityKind == ScheduleEntityKind.REMINDER && durationMinutes != 0) return "reminder_has_duration"
        if (priorityLevel !in 1..2) return "invalid_priority"
        if (notes != null && notes.length > 2000) return "invalid_notes"
        if (noteTitle != null && noteTitle.length > 200) return "invalid_note_title"
        if (notesPreview !in setOf("body", "title")) return "invalid_notes_preview"
        if (dailyCycle != null && (mode != AlarmMode.VIBRATE || entityKind != ScheduleEntityKind.REMINDER ||
                fireAtEpochMs != dailyCycle.cutoffAtEpochMs)) return "invalid_daily_cycle_alarm"
        return try {
            OneTimeAlarmTime.requireDisplayTimezone(displayTimezone)
            null
        } catch (_: AlarmTimeException) {
            "invalid_display_timezone"
        }
    }
}

data class CancelAlarmCommand(
    val alarmId: String,
    val revision: Long,
    val serverCommandId: String?
)

data class AlarmRecord(
    val alarmId: String,
    val revision: Long,
    val fireAtEpochMs: Long,
    val displayTimezone: String,
    val label: String,
    val mode: AlarmMode,
    val state: AlarmState,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val lastErrorCode: String?,
    val lastErrorDetail: String?,
    val serverCommandId: String?,
    val dismissedAtEpochMs: Long?,
    val firedAtEpochMs: Long?,
    val outputStartedAtEpochMs: Long?,
    val entityKind: ScheduleEntityKind = ScheduleEntityKind.REMINDER,
    val durationMinutes: Int = 0,
    val allDay: Boolean = false,
    val notes: String? = null,
    val location: String? = null,
    val priorityLevel: Int = 1,
    val noteTitle: String? = null,
    val notesPreview: String = "body"
)

data class AlarmEvent(
    val sequence: Long,
    val alarmId: String,
    val revision: Long,
    val type: AlarmEventType,
    val atEpochMs: Long,
    val detail: String?
)

/** A durable, pre-scheduling record that lets boot recovery finish an interrupted snooze. */
data class PendingSnooze(
    val alarmId: String,
    val revision: Long,
    val fireAtEpochMs: Long,
    val minutes: Int,
    val createdAtEpochMs: Long
)

enum class SchedulePersistOutcome {
    NEW,
    RETRY,
    ALREADY_ARMED,
    TERMINAL_DUPLICATE,
    STALE,
    CONFLICT
}

data class SchedulePersistResult(
    val outcome: SchedulePersistOutcome,
    val currentRevision: Long?,
    val record: AlarmRecord?
)

enum class CancelPersistOutcome {
    APPLIED,
    ALREADY_CANCELED,
    STALE,
    CONFLICT
}

data class CancelPersistResult(
    val outcome: CancelPersistOutcome,
    val currentRevision: Long?
)

enum class FireDecision {
    ALLOW,
    REJECT_STALE,
    REJECT_STATE,
    MISSING
}

data class ReadinessSnapshot(
    val exactAlarmCapable: Boolean,
    val notificationsEnabled: Boolean,
    val fullScreenIntentAllowed: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val powerSaveMode: Boolean,
    val deviceIdleMode: Boolean,
    val detail: String? = null,
    val batteryPercent: Int? = null,
    val charging: Boolean? = null
)

data class SchedulerResult(
    val success: Boolean,
    val errorCode: String? = null,
    val errorDetail: String? = null
)

enum class DeviceMutationStatus {
    ARMED,
    ALREADY_ARMED,
    CANCELED,
    ALREADY_CANCELED,
    SUPPRESSED,
    DEFERRED,
    STALE_IGNORED,
    TERMINAL_DUPLICATE,
    FAILED,
    CONFLICT
}

data class DeviceMutationResult(
    val status: DeviceMutationStatus,
    val alarmId: String,
    val revision: Long,
    val errorCode: String? = null,
    val errorDetail: String? = null
)
