package com.openai.alarmcompanion.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AlarmActionSettingsTest {
    @Test fun defaultsDriveTheTwoExactSnoozeDurations() {
        val settings = AlarmActionSettingsCodec.read { _, fallback -> fallback }
        assertEquals(10, settings.snoozeMinutes(1))
        assertEquals(45, settings.snoozeMinutes(2))
    }

    @Test fun persistedSnoozeAndMoveValuesRoundTripThroughStableKeys() {
        val stored = mutableMapOf("snooze_1" to 12, "snooze_2" to 47)
        stored.putAll(AlarmActionSettingsCodec.moveValues(1, ReschedulePreset(30, 23, 55)))
        stored.putAll(AlarmActionSettingsCodec.moveValues(2, ReschedulePreset(2, 0, 5)))
        val settings = AlarmActionSettingsCodec.read { key, fallback -> stored[key] ?: fallback }
        assertEquals(12, settings.snoozeMinutes(1))
        assertEquals(47, settings.snoozeMinutes(2))
        assertEquals(ReschedulePreset(30, 23, 55), settings.moveOne)
        assertEquals(ReschedulePreset(2, 0, 5), settings.moveTwo)
    }

    @Test fun corruptedStoredMoveFallsBackWithoutCrashingFiringUi() {
        val settings = AlarmActionSettingsCodec.read { key, fallback -> if (key == "move_1_hour") 99 else fallback }
        assertEquals(ReschedulePreset(1, 9, 0), settings.moveOne)
    }
}
