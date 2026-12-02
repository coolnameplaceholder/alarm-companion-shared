package com.openai.alarmcompanion.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class WidgetPresentationTest {
    private fun alarm(id: String, at: Long, armed: Boolean = true) = WidgetItem(
        id, at, at + 60_000, "Alarm $id", "loud · armed", WidgetItemKind.ALARM, armed = armed
    )
    private fun calendar(id: String, at: Long, end: Long, busy: Boolean = true) = WidgetItem(
        id, at, end, "Event $id", "Calendar", WidgetItemKind.CALENDAR, busy = busy, calendarEventId = 7
    )

    @Test fun noCalendarPermissionStillShowsLocalAlarm() {
        val snapshot = WidgetPresentation.build(emptyList(), listOf(alarm("one", 10_000)), false, false)
        assertFalse(snapshot.calendarPermissionGranted)
        assertNull(snapshot.nextCalendar)
        assertEquals("Alarm one", snapshot.nextAlarm?.title)
        assertEquals(1, snapshot.armedCount)
        assertEquals(0, snapshot.alarmCalendarConflicts)
    }

    @Test fun emptyCalendarAndEmptyAlarmHaveNoPhantomCounts() {
        val snapshot = WidgetPresentation.build(emptyList(), emptyList(), true, false)
        assertNull(snapshot.nextCalendar)
        assertNull(snapshot.nextAlarm)
        assertTrue(snapshot.timeline.isEmpty())
        assertEquals(0, snapshot.armedCount)
        assertEquals(0, snapshot.alarmCalendarConflicts)
        assertNull(snapshot.next)
    }

    @Test fun unavailableAlarmStoreIsNotMistakenForAnEmptySchedule() {
        val snapshot = WidgetPresentation.build(emptyList(), emptyList(), true, false, alarmReadFailed = true)
        assertTrue(snapshot.alarmReadFailed)
        assertNull(snapshot.nextAlarm)
    }

    @Test fun conflictMeansAnAlarmFallsDuringABusyCalendarEvent() {
        val snapshot = WidgetPresentation.build(
            listOf(calendar("free", 0, 20_000, false), calendar("busy", 5_000, 15_000)),
            listOf(alarm("one", 10_000), alarm("two", 18_000, false)), true, false
        )
        assertEquals("Event busy", snapshot.nextCalendar?.title)
        assertEquals(1, snapshot.alarmCalendarConflicts)
        assertEquals(1, snapshot.armedCount)
        assertEquals(4, snapshot.timeline.size)
    }

    @Test fun longLabelsStayIntactForRemoteViewsEllipsisAndTimelineIsBounded() {
        val long = "Important appointment ".repeat(20)
        val events = (0..8).map { calendar("$it", it * 1_000L, it * 1_000L + 500).copy(title = long) }
        val snapshot = WidgetPresentation.build(events, listOf(alarm("late", 20_000)), true, false)
        assertEquals(long, snapshot.nextCalendar?.title)
        assertEquals(10, snapshot.timeline.size)
        assertEquals(1, snapshot.upcomingAlarms.size)
    }

    @Test fun compactAndExpandedThresholdAndLocalTime() {
        assertFalse(WidgetPresentation.expanded(110))
        assertTrue(WidgetPresentation.expanded(180))
        assertFalse(WidgetPresentation.expanded(290, rowSpan = 2))
        assertTrue(WidgetPresentation.expanded(290, rowSpan = 4))
        assertEquals(WidgetSize.SMALL,WidgetPresentation.size(110))
        assertEquals(WidgetSize.MEDIUM,WidgetPresentation.size(180))
        assertEquals(WidgetSize.LARGE,WidgetPresentation.size(290,4))
        assertEquals(WidgetSize.LARGE,WidgetPresentation.size(418,3))
        val item = alarm("time", 1_781_288_400_000L)
        assertTrue(WidgetPresentation.time(item, item.startEpochMs, ZoneId.of("America/New_York")).contains("AM") ||
            WidgetPresentation.time(item, item.startEpochMs, ZoneId.of("America/New_York")).contains("PM"))
    }

    @Test fun unifiedNextNeverReportsEmptyWhenAnyScheduleItemExists(){
        val snapshot=WidgetPresentation.build(emptyList(),listOf(alarm("future",10_000).copy(priorityLevel=1)),true,false)
        assertEquals("Alarm future",snapshot.next?.title);assertEquals("No urgency",WidgetPresentation.priorityMark(snapshot.next!!))
    }
}
