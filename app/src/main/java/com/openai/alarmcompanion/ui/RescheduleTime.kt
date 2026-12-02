package com.openai.alarmcompanion.ui

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class RescheduleCandidate(
    val localDate: LocalDate,
    val localTime: LocalTime,
    val timezone: ZoneId,
    val instant: Instant
) {
    val localDateText: String get() = localDate.toString()
    val localTimeText: String get() = localTime.format(DateTimeFormatter.ofPattern("HH:mm", Locale.US))
}

object RescheduleTime {
    fun fromPreset(preset: ReschedulePreset, timezone: ZoneId, now: Instant = Instant.now()): RescheduleCandidate {
        val date = now.atZone(timezone).toLocalDate().plusDays(preset.dayOffset.toLong())
        return fromLocal(date, preset.time, timezone)
    }

    fun fromLocal(date: LocalDate, time: LocalTime, timezone: ZoneId): RescheduleCandidate {
        val resolved = ZonedDateTime.ofLocal(LocalDateTime.of(date, time), timezone, null)
        return RescheduleCandidate(resolved.toLocalDate(), resolved.toLocalTime(), timezone, resolved.toInstant())
    }

    fun presetLabel(preset: ReschedulePreset): String {
        val day = if (preset.dayOffset == 1) "Tomorrow" else "In ${preset.dayOffset} days"
        val time = preset.time.format(DateTimeFormatter.ofPattern("h:mm a", Locale.US))
        return "$day · $time"
    }
}
