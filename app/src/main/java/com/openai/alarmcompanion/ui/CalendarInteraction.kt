package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.ScheduleEntityKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.floor

/** UI-only ownership. No scheduler or mutation logic belongs in this state. */
enum class CalendarGestureOwner { IDLE, LONG_PRESS_PENDING, WEEK_LENS, DAILY_SCROLL, DAILY_DAY_SWIPE, DAILY_ZOOM, EVENT_DRAG }

data class CalendarDragPreview(val item:ControlCenterItem,val day:Int,val startMinute:Float,val endMinute:Float,
                               val date:LocalDate?=null)

object CalendarInteractionPolicy {
    /** Grid coordinates use the display zone, while the command retains the item's zone. */
    fun moveCandidate(date:LocalDate,time:java.time.LocalTime,displayZone:ZoneId,alarmZone:ZoneId):RescheduleCandidate {
        val target=date.atTime(time).atZone(displayZone).withZoneSameInstant(alarmZone)
        return RescheduleTime.fromLocal(target.toLocalDate(),target.toLocalTime(),alarmZone)
    }
    fun overviewRange(items:List<ControlCenterItem>,weekStart:LocalDate,zone:ZoneId):Pair<Float,Float> {
        var from=600f;var to=1200f
        items.filter{!it.allDay}.forEach { item ->
            val start=Instant.ofEpochMilli(item.startEpochMs).atZone(zone)
            if(start.toLocalDate()<weekStart||start.toLocalDate()>weekStart.plusDays(6))return@forEach
            val minute=(start.hour*60+start.minute).toFloat()
            val end=if(item.entityKind==ScheduleEntityKind.REMINDER)minute+1 else {
                val ending=Instant.ofEpochMilli(item.endEpochMs).atZone(zone)
                if(ending.toLocalDate()>start.toLocalDate())1440f else (ending.hour*60+ending.minute).toFloat().coerceAtLeast(minute+1)
            }
            from=minOf(from,floor(minute/60f)*60);to=maxOf(to,ceil(end/60f)*60)
        }
        return from.coerceAtLeast(0f) to to.coerceAtMost(1440f)
    }
    fun durationMinutes(item:ControlCenterItem):Float =
        if(item.entityKind==ScheduleEntityKind.REMINDER)1f else ((item.endEpochMs-item.startEpochMs)/60_000f).coerceAtLeast(1f)
}

/** The same one-day renderer and persisted zoom is used for every Daily path. */
class DailyCalendarView(context:android.content.Context):WeekCalendarView(context,"week_lens_v1") {
    init { magnifiedMode=true }
}

/** View projection only, after canonical acceptance and local application. */
object CommittedCalendarMove {
    fun apply(items:List<ControlCenterItem>,previous:ControlCenterItem,updated:ControlCenterItem,following:Boolean):List<ControlCenterItem> =
        (items.filterNot { existing ->
            existing.stableId==previous.stableId ||
                (previous.alarmId!=null&&existing.alarmId==previous.alarmId) ||
                (updated.alarmId!=null&&existing.alarmId==updated.alarmId) ||
                (following&&previous.seriesId!=null&&previous.occurrenceLocalDate!=null&&
                    existing.seriesId==previous.seriesId&&existing.occurrenceLocalDate!=null&&
                    existing.occurrenceLocalDate>=previous.occurrenceLocalDate)
        }+updated).sortedWith(compareBy<ControlCenterItem>{it.startEpochMs}.thenBy{it.stableId})
}
