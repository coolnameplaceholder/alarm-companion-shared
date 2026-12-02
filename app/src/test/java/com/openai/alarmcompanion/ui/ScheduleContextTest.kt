package com.openai.alarmcompanion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleContextTest {
    private val hour = 3_600_000L
    private val candidate = 10 * hour

    @Test fun mergeKeepsDistinctCalendarAndAlarmEntriesInsteadOfFalseDeduplication() {
        val calendar = ScheduleItem("calendar:1", "Appointment", candidate, candidate + hour, ScheduleSource.CALENDAR)
        val alarm = ScheduleItem("alarm:1:2", "Appointment", candidate, candidate + 60_000, ScheduleSource.ALARM_COMPANION)
        val merged = ScheduleContextLogic.merge(listOf(calendar), listOf(alarm))
        assertEquals(2, merged.size)
        assertEquals(setOf(ScheduleSource.CALENDAR, ScheduleSource.ALARM_COMPANION), merged.map { it.source }.toSet())
    }

    @Test fun proximityIncludesOverlapAndNinetyMinuteWindowButExcludesFarItems() {
        val overlapping = ScheduleItem("c1", "Overlapping", candidate - hour, candidate + hour, ScheduleSource.CALENDAR)
        val close = ScheduleItem("a1", "Close", candidate + 89 * 60_000, candidate + 90 * 60_000, ScheduleSource.ALARM_COMPANION)
        val far = ScheduleItem("c2", "Far", candidate + 91 * 60_000, candidate + 92 * 60_000, ScheduleSource.CALENDAR)
        val nearby = ScheduleContextLogic.nearby(listOf(overlapping, close, far), candidate)
        assertEquals(setOf("c1", "a1"), nearby.map { it.id }.toSet())
    }

    @Test fun failedLookupNeverClaimsCandidateIsFree() {
        val unavailable = ScheduleContextResult(emptyList(), calendarAvailable = false, alarmCompanionAvailable = true, latencyMs = 5, error = "calendar")
        assertEquals("Schedule unavailable", ScheduleContextLogic.warning(unavailable, candidate))
        val available = unavailable.copy(calendarAvailable = true)
        assertTrue(ScheduleContextLogic.warning(available, candidate).startsWith("✓"))
    }

    @Test fun candidateOutsideLoadedRangeIsNeverClaimedFree() {
        val result = ScheduleContextResult(emptyList(), true, true, 5, fromEpochMs = 0, toEpochMs = candidate - 1)
        assertEquals("Schedule outside loaded preview", ScheduleContextLogic.warning(result, candidate))
    }
}
