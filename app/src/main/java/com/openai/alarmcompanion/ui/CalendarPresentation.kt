package com.openai.alarmcompanion.ui

import android.content.Context
import android.graphics.Color
import com.openai.alarmcompanion.BuildConfig
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ScheduleEntityKind
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt

enum class ControlViewMode { AGENDA, DAILY, WEEK, MONTH }

data class CalendarWindow(val visibleFrom:Long,val visibleTo:Long,val fetchFrom:Long,val fetchTo:Long)

object CalendarWindows {
    const val MAX_FORWARD_YEARS=100L
    const val AGENDA_PAGE_DAYS=30L
    fun forMode(mode:ControlViewMode,selected:LocalDate,zone:ZoneId=ZoneId.systemDefault(),focusedDay:Boolean=false):CalendarWindow {
        val visible=when(mode){
            ControlViewMode.AGENDA->{
                // The selected day is a scroll destination, not the earliest
                // browsable date. Keep both directions available in one bounded page.
                val first=if(focusedDay)selected else selected.minusDays(AGENDA_PAGE_DAYS)
                val end=selected.plusDays(if(focusedDay)1L else AGENDA_PAGE_DAYS)
                first.atStartOfDay(zone).toInstant().toEpochMilli() to end.atStartOfDay(zone).toInstant().toEpochMilli()
            }
            ControlViewMode.DAILY->{
                val start=selected.atStartOfDay(zone).toInstant().toEpochMilli()
                start to selected.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            }
            ControlViewMode.WEEK->{
                val sunday=selected.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
                sunday.atStartOfDay(zone).toInstant().toEpochMilli() to sunday.plusDays(7).atStartOfDay(zone).toInstant().toEpochMilli()
            }
            ControlViewMode.MONTH->{
                val first=YearMonth.from(selected).atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
                first.atStartOfDay(zone).toInstant().toEpochMilli() to first.plusDays(42).atStartOfDay(zone).toInstant().toEpochMilli()
            }
        }
        val bufferDays=when(mode){ControlViewMode.AGENDA->2L;ControlViewMode.DAILY->2L;ControlViewMode.WEEK->7L;ControlViewMode.MONTH->7L}
        return CalendarWindow(visible.first,visible.second,visible.first-bufferDays*86_400_000L,visible.second+bufferDays*86_400_000L)
    }

    fun maximumDate(today:LocalDate=LocalDate.now()):LocalDate=today.plusYears(MAX_FORWARD_YEARS)
    fun monthGrid(month:YearMonth):List<LocalDate>{
        val first=month.atDay(1).with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
        return (0L until 42L).map(first::plusDays)
    }
}

data class VisibilityFilters(
    val events:Boolean=true,val reminders:Boolean=true,val urgent:Boolean=true,
    val gentle:Boolean=true,val vibrate:Boolean=true,val none:Boolean=true,
    val oneTime:Boolean=true,val recurring:Boolean=true,
    val priorityNormal:Boolean=true,val priorityHigh:Boolean=true,val urgencyNone:Boolean=true
){val active:Boolean get()=!events||!reminders||!urgent||!gentle||!vibrate||!none||!oneTime||!recurring||!priorityNormal||!priorityHigh||!urgencyNone}

class CalendarAppearancePreferences(context:Context){
    private val prefs=context.applicationContext.getSharedPreferences("calendar_appearance_v1",Context.MODE_PRIVATE)
    fun palette()=SemanticPalette(
        event=prefs.getInt(KEY_EVENT,DEFAULT_EVENT),reminder=prefs.getInt(KEY_REMINDER,DEFAULT_REMINDER),
        urgentEvent=prefs.getInt(KEY_URGENT_EVENT,DEFAULT_URGENT_EVENT),urgentReminder=prefs.getInt(KEY_URGENT_REMINDER,DEFAULT_URGENT_REMINDER)
    )
    fun set(kind:ColorKind,color:Int){prefs.edit().putInt(kind.key,color).apply()}
    companion object{
        const val DEFAULT_EVENT=0xff2563eb.toInt();const val DEFAULT_REMINDER=0xff0d9488.toInt()
        const val DEFAULT_URGENT_EVENT=0xffc2410c.toInt();const val DEFAULT_URGENT_REMINDER=0xffbe123c.toInt()
        val CHOICES=intArrayOf(0xff2563eb.toInt(),0xff7c3aed.toInt(),0xff0d9488.toInt(),0xff15803d.toInt(),0xffc2410c.toInt(),0xffbe123c.toInt(),0xff475569.toInt())
        private const val KEY_EVENT="event";private const val KEY_REMINDER="reminder";private const val KEY_URGENT_EVENT="urgent_event";private const val KEY_URGENT_REMINDER="urgent_reminder"
    }
    enum class ColorKind(val key:String){EVENT(KEY_EVENT),REMINDER(KEY_REMINDER),URGENT_EVENT(KEY_URGENT_EVENT),URGENT_REMINDER(KEY_URGENT_REMINDER)}
}

data class SemanticPalette(val event:Int,val reminder:Int,val urgentEvent:Int,val urgentReminder:Int){
    fun color(item:ControlCenterItem):Int=if(item.entityKind==ScheduleEntityKind.EVENT)event else reminder
    fun calendarSurface(item:ControlCenterItem,dark:Boolean):Int {
        val base=if(dark)0xff0f172a.toInt() else Color.WHITE
        val tint=color(item);val amount=if(dark).32f else .12f
        fun channel(a:Int,b:Int)=(a+(b-a)*amount).roundToInt()
        return Color.rgb(channel(Color.red(base),Color.red(tint)),channel(Color.green(base),Color.green(tint)),channel(Color.blue(base),Color.blue(tint)))
    }
    fun priorityAccent(level:Int):Int=when(PriorityArtwork.normalize(level)){PriorityArtwork.HIGH->urgentReminder;PriorityArtwork.NORMAL->0x6678716c;else->Color.TRANSPARENT}
    fun priorityStrokeDp(level:Int):Float=when(PriorityArtwork.normalize(level)){2->1.5f;1->.5f;else->0f}
    fun priorityDescription(level:Int)=PriorityArtwork.description(level)
    fun readableText(background:Int):Int{
        val luminance=(0.2126*Color.red(background)+0.7152*Color.green(background)+0.0722*Color.blue(background))/255.0
        return if(luminance>0.54)Color.rgb(15,23,42) else Color.WHITE
    }
}

class VisibilityFilterPreferences(context:Context){
    private val prefs=context.applicationContext.getSharedPreferences("calendar_visibility_v1",Context.MODE_PRIVATE)
    fun load()=VisibilityFilters(
        prefs.getBoolean("events",true),prefs.getBoolean("reminders",true),prefs.getBoolean("urgent",true),
        prefs.getBoolean("gentle",true),prefs.getBoolean("vibrate",true),prefs.getBoolean("none",true),
        prefs.getBoolean("one_time",true),prefs.getBoolean("recurring",true),
        prefs.getBoolean("urgency_low",prefs.getBoolean("priority_normal",true)),
        prefs.getBoolean("urgency_high",prefs.getBoolean("priority_high",true)),prefs.getBoolean("urgency_none",true)
    )
    fun save(value:VisibilityFilters){prefs.edit().putBoolean("events",value.events).putBoolean("reminders",value.reminders)
        .putBoolean("urgent",value.urgent).putBoolean("gentle",value.gentle).putBoolean("vibrate",value.vibrate).putBoolean("none",value.none)
        .putBoolean("one_time",value.oneTime).putBoolean("recurring",value.recurring)
        .putBoolean("urgency_low",value.priorityNormal).putBoolean("urgency_high",value.priorityHigh).putBoolean("urgency_none",value.urgencyNone).apply()}
    fun showAll(){save(VisibilityFilters())}
}

data class TimedLane(val item:ControlCenterItem,val lane:Int,val laneCount:Int)

object CalendarLayoutLogic{
    fun overlapping(items:List<ControlCenterItem>,minimumPointMinutes:Int=1,pointMinutes:((ControlCenterItem)->Int)?=null):List<TimedLane>{
        if(items.isEmpty())return emptyList()
        fun effectiveEnd(item:ControlCenterItem):Long = if(item.entityKind==ScheduleEntityKind.REMINDER)
            item.startEpochMs+(pointMinutes?.invoke(item)?:minimumPointMinutes).coerceAtLeast(1)*60_000L
            else maxOf(item.endEpochMs,item.startEpochMs+60_000L)
        val sorted=items.sortedWith(compareBy<ControlCenterItem>{it.startEpochMs}.thenBy{it.endEpochMs})
        val result=mutableListOf<TimedLane>();var cluster=mutableListOf<ControlCenterItem>();var clusterEnd=Long.MIN_VALUE
        fun flush(){
            if(cluster.isEmpty())return
            val laneEnds=mutableListOf<Long>();val assigned=cluster.map{item->
                val end=effectiveEnd(item);val lane=laneEnds.indexOfFirst{it<=item.startEpochMs}.let{if(it<0){laneEnds.add(end);laneEnds.lastIndex}else{laneEnds[it]=end;it}}
                item to lane
            };val count=laneEnds.size;assigned.forEach{result+=TimedLane(it.first,it.second,count)};cluster=mutableListOf()
        }
        sorted.forEach{item->if(cluster.isNotEmpty()&&item.startEpochMs>=clusterEnd)flush();cluster+=item;clusterEnd=maxOf(clusterEnd,effectiveEnd(item))};flush();return result
    }

    fun monthVisible(items:List<ControlCenterItem>,date:LocalDate,zone:ZoneId=ZoneId.systemDefault(),limit:Int=3):Pair<List<ControlCenterItem>,Int>{
        val day=items.filter{Instant.ofEpochMilli(it.startEpochMs).atZone(zone).toLocalDate()==date}.sortedBy{it.startEpochMs}
        return day.take(limit) to (day.size-limit).coerceAtLeast(0)
    }
}

/** Pure adaptive/gesture policy shared by the real view and deterministic tests. */
object WeekLayoutPolicy {
    const val MIN_HOUR_DP=36f
    const val DEFAULT_HOUR_DP=80f
    const val MAX_HOUR_DP=480f
    fun visibleDays(widthDp:Float)=when{widthDp>=600f->7;widthDp>=430f->4;else->3}
    fun clampZoom(value:Float)=value.coerceIn(MIN_HOUR_DP,MAX_HOUR_DP)
    fun snapMinutes(minute:Int,hourDp:Float):Int{val step=if(hourDp>=200f)5 else 15;return ((minute.toFloat()/step).roundToInt()*step).coerceIn(0,1435)}
    fun visibleRangeLabel(weekStart:LocalDate,dayOffset:Int,visibleDays:Int):String {
        val first=weekStart.plusDays(dayOffset.toLong()).dayOfWeek.name.take(3).lowercase().replaceFirstChar(Char::uppercase)
        val last=weekStart.plusDays((dayOffset+visibleDays-1).toLong()).dayOfWeek.name.take(3).lowercase().replaceFirstChar(Char::uppercase)
        return "$first–$last"
    }
}

/** Debug/test tooling policy only. User-created reminders never pass through this object. */
object QuietTestPolicy{
    fun mode(requested:AlarmMode,enabled:Boolean=BuildConfig.QUIET_TEST_MODE,explicitAudibleOverride:Boolean=false):AlarmMode=
        if(enabled&&!explicitAudibleOverride&&requested in setOf(AlarmMode.LOUD,AlarmMode.GENTLE,AlarmMode.URGENT))AlarmMode.SILENT else requested
}
