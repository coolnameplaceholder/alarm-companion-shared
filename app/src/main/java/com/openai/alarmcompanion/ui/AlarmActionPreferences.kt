package com.openai.alarmcompanion.ui

import android.content.Context
import java.time.LocalTime

data class ReschedulePreset(val dayOffset: Int, val hour24: Int, val minute: Int) {
    init {
        require(dayOffset in 1..365)
        require(hour24 in 0..23)
        require(minute in 0..59)
    }
    val time: LocalTime get() = LocalTime.of(hour24, minute)
}

data class AlarmActionSettings(
    val snoozeOneMinutes: Int = 10,
    val snoozeTwoMinutes: Int = 45,
    val moveOne: ReschedulePreset = ReschedulePreset(1, 9, 0),
    val moveTwo: ReschedulePreset = ReschedulePreset(7, 9, 0)
) {
    fun snoozeMinutes(index: Int): Int = when (index) {
        1 -> snoozeOneMinutes
        2 -> snoozeTwoMinutes
        else -> throw IllegalArgumentException("preset index must be 1 or 2")
    }
}

object AlarmActionSettingsCodec {
    fun read(getInt: (String, Int) -> Int): AlarmActionSettings = AlarmActionSettings(
        snoozeOneMinutes = getInt("snooze_1", 10).coerceIn(1, 1440),
        snoozeTwoMinutes = getInt("snooze_2", 45).coerceIn(1, 1440),
        moveOne = readMove("move_1", ReschedulePreset(1, 9, 0), getInt),
        moveTwo = readMove("move_2", ReschedulePreset(7, 9, 0), getInt)
    )

    fun moveValues(index: Int, preset: ReschedulePreset): Map<String, Int> {
        require(index in 1..2)
        return mapOf("move_${index}_days" to preset.dayOffset, "move_${index}_hour" to preset.hour24, "move_${index}_minute" to preset.minute)
    }

    private fun readMove(key: String, fallback: ReschedulePreset, getInt: (String, Int) -> Int) = runCatching {
        ReschedulePreset(getInt("${key}_days", fallback.dayOffset), getInt("${key}_hour", fallback.hour24), getInt("${key}_minute", fallback.minute))
    }.getOrDefault(fallback)
}

class AlarmActionPreferences(context: Context) {
    private val preferences = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("alarm_action_preferences_v1", Context.MODE_PRIVATE)

    fun load(): AlarmActionSettings = AlarmActionSettingsCodec.read(preferences::getInt)

    fun saveSnooze(index: Int, minutes: Int) {
        require(index in 1..2 && minutes in 1..1440)
        preferences.edit().putInt("snooze_$index", minutes).apply()
    }

    fun saveMove(index: Int, preset: ReschedulePreset) {
        require(index in 1..2)
        val editor=preferences.edit()
        AlarmActionSettingsCodec.moveValues(index,preset).forEach(editor::putInt)
        editor.apply()
    }
}
