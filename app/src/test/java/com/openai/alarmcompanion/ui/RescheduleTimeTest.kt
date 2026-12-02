package com.openai.alarmcompanion.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class RescheduleTimeTest {
    private val newYork = ZoneId.of("America/New_York")

    @Test fun presetUsesCalendarDaysAcrossSpringDst() {
        val now = Instant.parse("2026-03-07T14:00:00Z") // 9:00 AM EST
        val candidate = RescheduleTime.fromPreset(ReschedulePreset(1, 9, 0), newYork, now)
        assertEquals(LocalDate.parse("2026-03-08"), candidate.localDate)
        assertEquals(LocalTime.of(9, 0), candidate.localTime)
        assertEquals(Instant.parse("2026-03-08T13:00:00Z"), candidate.instant)
    }

    @Test fun presetUsesCalendarDaysAcrossFallDst() {
        val now = Instant.parse("2026-10-31T13:00:00Z") // 9:00 AM EDT
        val candidate = RescheduleTime.fromPreset(ReschedulePreset(1, 9, 0), newYork, now)
        assertEquals(Instant.parse("2026-11-01T14:00:00Z"), candidate.instant)
    }

    @Test fun twelveHourBoundaryRoundTripsThroughStored24HourValue() {
        val midnight = ReschedulePreset(7, 0, 5)
        val noon = ReschedulePreset(1, 12, 45)
        assertEquals(LocalTime.of(0, 5), midnight.time)
        assertEquals(LocalTime.of(12, 45), noon.time)
        assertEquals("In 7 days · 12:05 AM", RescheduleTime.presetLabel(midnight))
        assertEquals("Tomorrow · 12:45 PM", RescheduleTime.presetLabel(noon))
    }
}
