package com.openai.alarmcompanion.widget

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class WidgetItemKind { CALENDAR, ALARM }

internal data class WidgetItem(
    val id: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val title: String,
    val detail: String,
    val kind: WidgetItemKind,
    val busy: Boolean = false,
    val armed: Boolean = false,
    val allDay: Boolean = false,
    val priorityLevel: Int = 1,
    val urgencyLevel: Int = 0,
    val calendarEventId: Long? = null
)

internal data class WidgetSnapshot(
    val calendarPermissionGranted: Boolean,
    val calendarReadFailed: Boolean,
    val alarmReadFailed: Boolean,
    val nextCalendar: WidgetItem?,
    val nextAlarm: WidgetItem?,
    val upcomingAlarms: List<WidgetItem>,
    val timeline: List<WidgetItem>,
    val armedCount: Int,
    val alarmCalendarConflicts: Int
) {
    val next:WidgetItem? get()=timeline.firstOrNull()
    val actionableProblemCount:Int get()=timeline.count{it.detail.contains("attention",true)||it.detail.contains("pending",true)}
}

internal enum class WidgetSize { SMALL, MEDIUM, LARGE }

/** Pure presentation logic. Neither this model nor the widget mutates alarm state. */
internal object WidgetPresentation {
    fun build(
        calendar: List<WidgetItem>, alarms: List<WidgetItem>, permission: Boolean,
        readFailed: Boolean, alarmReadFailed: Boolean = false
    ): WidgetSnapshot {
        val orderedCalendar = calendar.sortedWith(compareBy<WidgetItem> { it.startEpochMs }.thenBy { it.title })
        val orderedAlarms = alarms.sortedWith(compareBy<WidgetItem> { it.startEpochMs }.thenBy { it.title })
        return WidgetSnapshot(
            calendarPermissionGranted = permission,
            calendarReadFailed = readFailed,
            alarmReadFailed = alarmReadFailed,
            nextCalendar = orderedCalendar.firstOrNull { it.busy } ?: orderedCalendar.firstOrNull(),
            nextAlarm = orderedAlarms.firstOrNull(),
            upcomingAlarms = orderedAlarms.take(10),
            timeline = (orderedCalendar + orderedAlarms)
                .sortedWith(compareBy<WidgetItem> { it.startEpochMs }.thenBy { it.kind.ordinal }.thenBy { it.title })
                .take(10),
            armedCount = orderedAlarms.count { it.armed },
            alarmCalendarConflicts = orderedAlarms.count { alarm ->
                orderedCalendar.any { event -> event.busy && alarm.startEpochMs >= event.startEpochMs && alarm.startEpochMs < event.endEpochMs }
            }
        )
    }

    fun expanded(minHeightDp: Int, rowSpan: Int = 0): Boolean =
        if (rowSpan > 0) rowSpan >= 4 else minHeightDp >= 180

    fun size(minHeightDp:Int,rowSpan:Int=0):WidgetSize=when{
        rowSpan>=4->WidgetSize.LARGE
        rowSpan==3&&minHeightDp>=300->WidgetSize.LARGE
        rowSpan==3->WidgetSize.MEDIUM
        rowSpan in 1..2->WidgetSize.SMALL
        minHeightDp>=260->WidgetSize.LARGE
        minHeightDp>=165->WidgetSize.MEDIUM
        else->WidgetSize.SMALL
    }

    fun time(item: WidgetItem, nowEpochMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
        if (item.allDay) return "All day"
        val at = Instant.ofEpochMilli(item.startEpochMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        val pattern = if (at.toLocalDate() == today) "h:mm a" else "EEE h:mm a"
        return DateTimeFormatter.ofPattern(pattern, Locale.US).format(at)
    }

    fun priorityMark(item:WidgetItem):String=when(item.urgencyLevel){2->"High urgency";1->"Low urgency";else->"No urgency"}
}
