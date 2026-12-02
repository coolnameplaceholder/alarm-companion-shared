package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ScheduleEntityKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CommittedCalendarMoveTest {
    private fun event(
        id: String,
        start: Long,
        duration: Long = 60_000L,
        alarmId: String? = null,
        seriesId: String? = null,
        occurrenceDate: String? = null,
        mode: AlarmMode? = null
    ) = ControlCenterItem(
        stableId = id,
        title = id,
        startEpochMs = start,
        endEpochMs = start + duration,
        source = ControlItemSource.CALENDAR,
        entityKind = ScheduleEntityKind.EVENT,
        alarmId = alarmId,
        seriesId = seriesId,
        occurrenceLocalDate = occurrenceDate,
        mode = mode
    )

    @Test fun sameStableIdCanonicalUpdateReplacesEveryOldCopyAndKeepsUnrelatedItem() {
        val previous = event("linked:old", 10_000, alarmId = "alarm-old")
        val firstOldCopy = previous.copy(title = "stale first copy")
        val secondOldCopy = previous.copy(startEpochMs = 12_000, endEpochMs = 72_000)
        val unrelated = event("unrelated", 5_000)
        val updated = previous.copy(title = "canonical", startEpochMs = 20_000, endEpochMs = 80_000)

        val result = CommittedCalendarMove.apply(
            listOf(firstOldCopy, unrelated, previous, secondOldCopy), previous, updated, following = false
        )

        assertEquals(listOf(unrelated, updated), result)
        assertEquals(1, result.count { it.stableId == updated.stableId })
        assertSame(unrelated, result.first())
    }

    @Test fun followingSplitRemovesOnlyCurrentAndLaterOccurrencesInThatSeries() {
        val earlier = event("series:2026-09-27", 100, seriesId = "series", occurrenceDate = "2026-09-27")
        val previous = event("series:2026-10-04", 200, seriesId = "series", occurrenceDate = "2026-10-04")
        val later = event("series:2026-10-11", 300, seriesId = "series", occurrenceDate = "2026-10-11")
        val otherSeries = event("other:2026-10-11", 400, seriesId = "other", occurrenceDate = "2026-10-11")
        val updated = previous.copy(startEpochMs = 250, endEpochMs = 250 + 60_000)

        val result = CommittedCalendarMove.apply(
            listOf(later, otherSeries, previous, earlier), previous, updated, following = true
        )

        assertEquals(listOf(earlier, updated, otherSeries), result)
        assertSame(earlier, result[0])
        assertSame(otherSeries, result[2])
        assertTrue(result.none { it === later || it === previous })
    }

    @Test fun newAlarmIdentityDoesNotLeaveASecondProjection() {
        val previous = event("calendar-event", 100, alarmId = "alarm-old")
        val oldDuplicate = previous.copy(title = "old duplicate")
        val staleNewIdentity = event("stale-new-identity", 150, alarmId = "alarm-new")
        val unrelated = event("other-event", 80, alarmId = "other-alarm")
        val updated = event("committed-event", 200, alarmId = "alarm-new")

        val result = CommittedCalendarMove.apply(
            listOf(previous, oldDuplicate, staleNewIdentity, unrelated), previous, updated, following = false
        )

        assertEquals(listOf(unrelated, updated), result)
        assertEquals(1, result.count { it.alarmId == "alarm-new" })
        assertSame(updated, result.single { it.alarmId == "alarm-new" })
    }

    @Test fun calendarOnlyEventRetainsCanonicalDuration() {
        val previous = event("calendar-only", 1_000_000, duration = 95 * 60_000L, mode = AlarmMode.NONE)
        val updated = previous.copy(startEpochMs = 2_000_000, endEpochMs = 2_000_000 + 95 * 60_000L)

        val result = CommittedCalendarMove.apply(listOf(previous), previous, updated, following = false)

        assertEquals(listOf(updated), result)
        assertEquals(ScheduleEntityKind.EVENT, result.single().entityKind)
        assertEquals(AlarmMode.NONE, result.single().mode)
        assertEquals(95 * 60_000L, result.single().endEpochMs - result.single().startEpochMs)
    }
}
