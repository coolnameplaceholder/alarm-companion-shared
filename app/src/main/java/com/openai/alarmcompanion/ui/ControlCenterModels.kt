package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.AlarmState
import com.openai.alarmcompanion.core.ScheduleEntityKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class ControlItemSource { ALARM_COMPANION, CALENDAR, LINKED }

data class ControlCenterItem(
    val stableId:String,
    val title:String,
    val startEpochMs:Long,
    val endEpochMs:Long,
    val source:ControlItemSource,
    val entityKind:ScheduleEntityKind=if(source==ControlItemSource.CALENDAR)ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER,
    val alarmId:String?=null,
    val revision:Long?=null,
    val mode:AlarmMode?=null,
    val alarmState:AlarmState?=null,
    val calendarEventId:Long?=null,
    val calendarInstanceStartMs:Long?=null,
    val calendarLeadMinutes:Int?=null,
    val calendarRecurring:Boolean=false,
    val seriesId:String?=null,
    val occurrenceLocalDate:String?=null,
    val allDay:Boolean=false,
    val priorityLevel:Int=1,
    val notes:String?=null,
    val location:String?=null,
    val virtualOccurrence:Boolean=false,
    val snoozed:Boolean=false,
    val pending:Boolean=false,
    val error:String?=null,
    val noteTitle:String?=null,
    val notesPreview:String="body"
) {
    val recurring:Boolean get()=!seriesId.isNullOrBlank()||calendarRecurring
}

object ControlCenterLogic {
    fun explicitCalendarIds(items:List<ControlCenterItem>):Set<Long> = items.mapNotNull{it.calendarEventId}.toSet()
    /** Only an explicit Calendar identity link can merge rows. Titles are never identity. */
    fun merge(calendar:List<ControlCenterItem>,alarms:List<ControlCenterItem>):List<ControlCenterItem>{
        val unused=calendar.toMutableList();val result=mutableListOf<ControlCenterItem>()
        alarms.forEach { alarm ->
            val index=unused.indexOfFirst { cal ->
                val event=alarm.calendarEventId
                event!=null&&cal.calendarEventId==event&&
                    (alarm.calendarInstanceStartMs==null||cal.calendarInstanceStartMs==alarm.calendarInstanceStartMs)
            }
            if(index>=0){
                val cal=unused.removeAt(index)
                result+=alarm.copy(
                    stableId="linked:${cal.calendarEventId}:${cal.calendarInstanceStartMs}:${alarm.alarmId}",
                    title=cal.title,source=ControlItemSource.LINKED,entityKind=ScheduleEntityKind.EVENT,startEpochMs=cal.startEpochMs,endEpochMs=cal.endEpochMs,
                    calendarEventId=cal.calendarEventId,calendarInstanceStartMs=cal.calendarInstanceStartMs,
                    calendarRecurring=cal.calendarRecurring,notes=cal.notes
                )
            }else result+=alarm
        }
        result+=unused
        return result.sortedWith(compareBy<ControlCenterItem>{it.startEpochMs}.thenBy{it.source.ordinal}.thenBy{it.title})
    }

    fun dayLabel(epochMs:Long,zone:ZoneId=ZoneId.systemDefault(),nowEpochMs:Long=System.currentTimeMillis()):String{
        val date=Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()
        val today=Instant.ofEpochMilli(nowEpochMs).atZone(zone).toLocalDate()
        return when(date){
            today->"TODAY"
            today.plusDays(1)->"TOMORROW"
            else->"${date.dayOfWeek.name} · ${date.month.name.take(3)} ${date.dayOfMonth}, ${date.year}"
        }
    }

    fun policyLabel(mode:AlarmMode?):String=when(mode){
        AlarmMode.LOUD,AlarmMode.URGENT->"High"
        AlarmMode.GENTLE->"Low"
        AlarmMode.VIBRATE->"No urgency"
        AlarmMode.SILENT->"Silent (legacy)"
        AlarmMode.NONE,null->"Calendar only"
    }
    fun shouldArm(mode:AlarmMode):Boolean=mode!=AlarmMode.NONE
    fun linkedByIdentity(alarm:ControlCenterItem,calendar:ControlCenterItem):Boolean=
        alarm.calendarEventId!=null&&alarm.calendarEventId==calendar.calendarEventId&&
            (alarm.calendarInstanceStartMs==null||alarm.calendarInstanceStartMs==calendar.calendarInstanceStartMs)

    fun visible(item:ControlCenterItem,filters:VisibilityFilters):Boolean {
        val entityVisible=if(item.entityKind==ScheduleEntityKind.EVENT)filters.events else filters.reminders
        if(!entityVisible)return false
        if(item.recurring&&!filters.recurring||!item.recurring&&!filters.oneTime)return false
        val priorityVisible=when(item.mode){AlarmMode.NONE,null->true;else->when(PriorityArtwork.urgency(item.mode)){2->filters.priorityHigh;1->filters.priorityNormal;else->filters.urgencyNone}}
        if(!priorityVisible)return false
        val mode=item.mode?:return filters.none
        return when(mode){
            AlarmMode.NONE->filters.none
            AlarmMode.VIBRATE->filters.vibrate
            AlarmMode.GENTLE->filters.gentle
            AlarmMode.LOUD,AlarmMode.URGENT->filters.urgent
            AlarmMode.SILENT->filters.vibrate
        }
    }
}

object ControlCenterLifecyclePolicy {
    // A dismissed alarm is retained calendar history. Only cancellation removes the item.
    fun suppressCanonical(canonicalRevision:Long,phone:ControlCenterItem?):Boolean=
        phone?.revision==canonicalRevision&&phone.alarmState==AlarmState.CANCELED
    fun pending(canonicalTime:Long,canonicalRevision:Long,phone:ControlCenterItem?,intentionalDeferred:Boolean,now:Long=System.currentTimeMillis()):Boolean=
        !intentionalDeferred&&canonicalTime>now&&(phone==null||phone.revision!=canonicalRevision)
}
