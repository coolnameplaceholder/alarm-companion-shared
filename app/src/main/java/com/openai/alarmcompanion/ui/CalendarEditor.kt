package com.openai.alarmcompanion.ui

import android.content.ContentUris
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import com.openai.alarmcompanion.reconcile.MutationScope
import com.openai.alarmcompanion.reconcile.CalendarSeriesAlertRequest
import com.openai.alarmcompanion.core.AlarmMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.ZoneId

data class CalendarEditResult(val success:Boolean,val newEventId:Long?=null,val error:String?=null)
data class WritableCalendar(val id:Long,val name:String,val accountName:String)
data class CalendarCreationRequest(
    val calendarId:Long,val title:String,val startEpochMs:Long,val endEpochMs:Long,val timezone:String,
    val allDay:Boolean=false,val rrule:String?=null,val notes:String?=null,val location:String?=null
)

class CalendarEditor(private val context:Context){
    private data class Event(
        val id:Long,val syncId:String?,val calendarId:Long,val title:String,val start:Long,val end:Long,
        val timezone:String,val rrule:String?,val duration:String?,val allDay:Boolean,
        val description:String?,val location:String?
    )

    fun writableCalendars():List<WritableCalendar>{
        val projection=arrayOf(CalendarContract.Calendars._ID,CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,CalendarContract.Calendars.ACCOUNT_NAME,CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,CalendarContract.Calendars.VISIBLE)
        return context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI,projection,"${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=? AND ${CalendarContract.Calendars.VISIBLE}=1 AND ${CalendarContract.Calendars.ACCOUNT_NAME}=?",arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString(),GoogleAccountPolicy.AUTHORIZED_EMAIL),CalendarContract.Calendars.IS_PRIMARY+" DESC")?.use{cursor->buildList{while(cursor.moveToNext()){val account=cursor.getString(2);if(GoogleAccountPolicy.accepts(account))add(WritableCalendar(cursor.getLong(0),cursor.getString(1).orEmpty().ifBlank{"Calendar"},account))}}}.orEmpty()
    }

    fun create(request:CalendarCreationRequest):CalendarEditResult=runCatching{
        require(request.title.isNotBlank()&&request.title.length<=200){"invalid_event_title"};require(request.endEpochMs>request.startEpochMs){"invalid_event_duration"}
        require(calendarOwnedByAuthorizedAccount(request.calendarId)){"unauthorized_calendar_account"}
        val values=ContentValues().apply{
            put(CalendarContract.Events.CALENDAR_ID,request.calendarId);put(CalendarContract.Events.TITLE,request.title.trim());put(CalendarContract.Events.DTSTART,request.startEpochMs)
            put(CalendarContract.Events.EVENT_TIMEZONE,if(request.allDay)"UTC" else request.timezone);put(CalendarContract.Events.ALL_DAY,if(request.allDay)1 else 0)
            put(CalendarContract.Events.HAS_ALARM,0)
            request.notes?.let{put(CalendarContract.Events.DESCRIPTION,it)};request.location?.trim()?.takeIf{it.isNotBlank()}?.let{put(CalendarContract.Events.EVENT_LOCATION,it)}
            if(request.rrule.isNullOrBlank())put(CalendarContract.Events.DTEND,request.endEpochMs) else {put(CalendarContract.Events.DURATION,"PT${(request.endEpochMs-request.startEpochMs)/1_000}S");put(CalendarContract.Events.RRULE,request.rrule)}
        }
        // Some providers add the calendar's default reminders during insertion.
        // Remove only defaults on this newly created event in the same transaction;
        // Alarm Companion delivery is independent of Calendar notifications.
        val operations=arrayListOf(
            ContentProviderOperation.newInsert(CalendarContract.Events.CONTENT_URI).withValues(values).build(),
            ContentProviderOperation.newDelete(CalendarContract.Reminders.CONTENT_URI)
                .withSelection("${CalendarContract.Reminders.EVENT_ID}=?",arrayOf("0"))
                .withSelectionBackReference(0,0).build()
        )
        val results=context.contentResolver.applyBatch(CalendarContract.AUTHORITY,operations)
        val id=results.firstOrNull()?.uri?.lastPathSegment?.toLongOrNull()?:error("calendar_event_create_failed")
        CalendarEditResult(true,id)
    }.getOrElse{CalendarEditResult(false,error=it.message?:it.javaClass.simpleName)}

    fun reschedule(item:ControlCenterItem,newStart:Long,scope:MutationScope):CalendarEditResult{
        val event=load(item.calendarEventId?:return CalendarEditResult(false,error="calendar_identity_missing"))?:return CalendarEditResult(false,error="calendar_event_missing")
        val duration=(event.end-event.start).coerceAtLeast(60_000);return runCatching{
            if(event.rrule.isNullOrBlank()){
                val changed=context.contentResolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,event.id),ContentValues().apply{put(CalendarContract.Events.DTSTART,newStart);put(CalendarContract.Events.DTEND,newStart+duration)},null,null)
                if(changed!=1)error("calendar_update_not_applied");CalendarEditResult(true,event.id)
            }else if(scope==MutationScope.THIS_OCCURRENCE){
                val id=insertException(event,item.calendarInstanceStartMs?:item.startEpochMs,newStart,newStart+duration,false);CalendarEditResult(true,id)
            }else{
                truncate(event,item.calendarInstanceStartMs?:item.startEpochMs)
                val id=context.contentResolver.insert(CalendarContract.Events.CONTENT_URI,baseValues(event).apply{
                    put(CalendarContract.Events.DTSTART,newStart);put(CalendarContract.Events.DURATION,event.duration?:"PT${duration/1_000}S")
                    put(CalendarContract.Events.RRULE,shiftRule(withoutBoundary(event.rrule),event.start,newStart,event.timezone))
                })?.lastPathSegment?.toLongOrNull()?:error("calendar_following_insert_failed")
                CalendarEditResult(true,id)
            }
        }.getOrElse{CalendarEditResult(false,error=it.message?:it.javaClass.simpleName)}
    }

    fun editDescription(item:ControlCenterItem,body:String?,scope:MutationScope):CalendarEditResult{
        if(context.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
            return CalendarEditResult(false,error="Calendar write permission is required to edit notes")
        if(body!=null&&body.length>2000)return CalendarEditResult(false,error="Notes must be at most 2000 characters")
        val event=load(item.calendarEventId?:return CalendarEditResult(false,error="calendar_identity_missing"))?:return CalendarEditResult(false,error="calendar_event_missing")
        if(!calendarWritable(event.calendarId))return CalendarEditResult(false,error="Calendar is read-only")
        return runCatching{
            val values=ContentValues().apply{if(body==null)putNull(CalendarContract.Events.DESCRIPTION) else put(CalendarContract.Events.DESCRIPTION,body)}
            if(event.rrule.isNullOrBlank()){
                if(context.contentResolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,event.id),values,null,null)!=1)error("calendar_description_update_failed")
                CalendarEditResult(true,event.id)
            }else if(scope==MutationScope.THIS_OCCURRENCE){
                val boundary=item.calendarInstanceStartMs?:item.startEpochMs
                val id=insertException(event,boundary,item.startEpochMs,item.endEpochMs,false)
                if(context.contentResolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,id),values,null,null)!=1)error("calendar_exception_description_update_failed")
                CalendarEditResult(true,id)
            }else{
                val boundary=item.calendarInstanceStartMs?:item.startEpochMs
                truncate(event,boundary)
                val id=context.contentResolver.insert(CalendarContract.Events.CONTENT_URI,baseValues(event).apply{
                    if(body==null)putNull(CalendarContract.Events.DESCRIPTION) else put(CalendarContract.Events.DESCRIPTION,body)
                    put(CalendarContract.Events.DTSTART,item.startEpochMs)
                    put(CalendarContract.Events.DURATION,event.duration?:"PT${(item.endEpochMs-item.startEpochMs).coerceAtLeast(60_000)/1_000}S")
                    put(CalendarContract.Events.RRULE,withoutBoundary(event.rrule!!))
                })?.lastPathSegment?.toLongOrNull()?:error("calendar_following_insert_failed")
                CalendarEditResult(true,id)
            }
        }.getOrElse{CalendarEditResult(false,error=it.message?:it.javaClass.simpleName)}
    }

    fun cancel(item:ControlCenterItem,scope:MutationScope):CalendarEditResult{
        val event=load(item.calendarEventId?:return CalendarEditResult(false,error="calendar_identity_missing"))?:return CalendarEditResult(false,error="calendar_event_missing")
        return runCatching{
            if(event.rrule.isNullOrBlank()){
                if(context.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,event.id),null,null)!=1)error("calendar_delete_not_applied")
            }else if(scope==MutationScope.THIS_OCCURRENCE)insertException(event,item.calendarInstanceStartMs?:item.startEpochMs,item.startEpochMs,item.endEpochMs,true)
            else{
                val boundary=item.calendarInstanceStartMs?:item.startEpochMs
                // There is no history before the first occurrence to preserve. Deleting
                // the master is both the correct Calendar operation and avoids provider
                // implementations that retain expanded instances for an RRULE whose
                // UNTIL precedes DTSTART.
                if(boundary<=event.start){
                    if(context.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,event.id),null,null)!=1)error("calendar_delete_not_applied")
                }else truncate(event,boundary)
            }
            CalendarEditResult(true)
        }.getOrElse{CalendarEditResult(false,error=it.message?:it.javaClass.simpleName)}
    }

    fun seriesAlertRequest(item:ControlCenterItem,policy:AlarmMode,leadMinutes:Int,requestId:String):CalendarSeriesAlertRequest{
        val event=load(item.calendarEventId?:error("calendar_identity_missing"))?:error("calendar_event_missing")
        val rule=event.rrule?.takeIf{it.isNotBlank()}?:error("calendar_event_not_recurring")
        val values=rule.split(';').mapNotNull{part->part.split('=',limit=2).takeIf{it.size==2}?.let{it[0] to it[1]}}.toMap()
        if(values.containsKey("COUNT"))error("count_bounded_calendar_recurrence_not_supported")
        val zone=runCatching{ZoneId.of(event.timezone)}.getOrDefault(ZoneId.systemDefault())
        val eventStart=Instant.ofEpochMilli(item.calendarInstanceStartMs?:item.startEpochMs).atZone(zone)
        val alertStart=eventStart.minusMinutes(leadMinutes.toLong())
        val names=listOf("MO","TU","WE","TH","FR","SA","SU");val delta=alertStart.dayOfWeek.value-eventStart.dayOfWeek.value
        val rawDays=(values["BYDAY"]?.split(',')?.mapNotNull{token->names.indexOf(token.takeLast(2)).takeIf{it>=0}?.plus(1)}?:listOf(eventStart.dayOfWeek.value))
        val days=rawDays.map{((it-1+delta+14)%7)+1}.distinct().sorted()
        val interval=values["INTERVAL"]?.toIntOrNull()?.coerceAtLeast(1)?:1
        val frequency=values["FREQ"]?:error("calendar_recurrence_frequency_missing")
        val kind=when(frequency){"DAILY"->if(interval==1)"daily" else error("every_n_days_not_supported");"WEEKLY"->if(interval==1)"weekly" else "every_n_weeks";"MONTHLY"->if(interval==1)"monthly" else "every_n_months";"YEARLY"->"yearly";else->error("calendar_recurrence_not_supported")}
        val until=values["UNTIL"]?.let{value->runCatching{
            if(value.length==8)LocalDate.parse(value,DateTimeFormatter.BASIC_ISO_DATE).toString()
            else Instant.from(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssX").parse(value)).atZone(zone).minusMinutes(leadMinutes.toLong()).toLocalDate().toString()
        }.getOrNull()}
        return CalendarSeriesAlertRequest(
            requestId,item.calendarEventId.toString(),item.calendarInstanceStartMs?:item.startEpochMs,leadMinutes,item.title,policy,
            alertStart.toLocalTime().withSecond(0).withNano(0).format(DateTimeFormatter.ofPattern("HH:mm")),zone.id,alertStart.toLocalDate().toString(),until,
            kind,interval,if(frequency=="WEEKLY")days else emptyList(),if(frequency in setOf("MONTHLY","YEARLY"))alertStart.dayOfMonth else null,if(frequency=="YEARLY")alertStart.monthValue else null
        )
    }

    private fun load(id:Long):Event?{
        val p=arrayOf(CalendarContract.Events._ID,CalendarContract.Events._SYNC_ID,CalendarContract.Events.CALENDAR_ID,CalendarContract.Events.TITLE,CalendarContract.Events.DTSTART,CalendarContract.Events.DTEND,CalendarContract.Events.EVENT_TIMEZONE,CalendarContract.Events.RRULE,CalendarContract.Events.DURATION,CalendarContract.Events.ALL_DAY,CalendarContract.Events.DESCRIPTION,CalendarContract.Events.EVENT_LOCATION)
        return context.contentResolver.query(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,id),p,null,null,null)?.use{c->if(!c.moveToFirst()||!calendarOwnedByAuthorizedAccount(c.getLong(2)))null else Event(c.getLong(0),c.getString(1),c.getLong(2),c.getString(3).orEmpty(),c.getLong(4),c.getLong(5),c.getString(6)?:java.time.ZoneId.systemDefault().id,c.getString(7),c.getString(8),c.getInt(9)!=0,c.getString(10),c.getString(11))}
    }

    private fun calendarWritable(calendarId:Long):Boolean = context.contentResolver.query(
        ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI,calendarId),
        arrayOf(CalendarContract.Calendars.ACCOUNT_NAME,CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),null,null,null
    )?.use{c->c.moveToFirst()&&GoogleAccountPolicy.accepts(c.getString(0))&&c.getInt(1)>=CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}==true

    private fun calendarOwnedByAuthorizedAccount(calendarId:Long):Boolean{
        val projection=arrayOf(CalendarContract.Calendars.ACCOUNT_NAME)
        return context.contentResolver.query(ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI,calendarId),projection,null,null,null)?.use{c->c.moveToFirst()&&GoogleAccountPolicy.accepts(c.getString(0))}==true
    }

    private fun baseValues(event:Event)=ContentValues().apply{
        put(CalendarContract.Events.CALENDAR_ID,event.calendarId);put(CalendarContract.Events.TITLE,event.title);put(CalendarContract.Events.EVENT_TIMEZONE,event.timezone);put(CalendarContract.Events.ALL_DAY,if(event.allDay)1 else 0)
        if(event.description==null)putNull(CalendarContract.Events.DESCRIPTION) else put(CalendarContract.Events.DESCRIPTION,event.description)
        if(event.location==null)putNull(CalendarContract.Events.EVENT_LOCATION) else put(CalendarContract.Events.EVENT_LOCATION,event.location)
    }

    private fun insertException(event:Event,originalStart:Long,start:Long,end:Long,canceled:Boolean):Long{
        // CalendarProvider owns the linkage and clones the master event when the
        // documented exception URI is used. Inserting a hand-built row into
        // Events.CONTENT_URI is not equivalent (and Samsung's provider rejects it).
        val uri=ContentUris.withAppendedId(CalendarContract.Events.CONTENT_EXCEPTION_URI,event.id)
        val values=ContentValues().apply{
            put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME,originalStart)
            put(CalendarContract.Events.STATUS,if(canceled)CalendarContract.Events.STATUS_CANCELED else CalendarContract.Events.STATUS_CONFIRMED)
            if(!canceled){
                put(CalendarContract.Events.DTSTART,start)
                put(CalendarContract.Events.DURATION,event.duration?:"PT${((end-start).coerceAtLeast(60_000))/1_000}S")
            }
        }
        return context.contentResolver.insert(uri,values)?.lastPathSegment?.toLongOrNull()?:error("calendar_exception_insert_failed")
    }

    private fun truncate(event:Event,boundaryStart:Long){
        val until=DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(boundaryStart-1_000))
        val next="${withoutBoundary(event.rrule!!)};UNTIL=$until"
        if(context.contentResolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,event.id),ContentValues().apply{put(CalendarContract.Events.RRULE,next)},null,null)!=1)error("calendar_series_truncate_failed")
    }

    private fun withoutBoundary(rrule:String)=rrule.split(';').filterNot{it.startsWith("UNTIL=")||it.startsWith("COUNT=")}.joinToString(";")

    /** Shift common provider RRULE anchors without changing interval/frequency semantics. */
    private fun shiftRule(rrule:String,oldStart:Long,newStart:Long,timezone:String):String{
        val zone=runCatching{ZoneId.of(timezone)}.getOrDefault(ZoneId.systemDefault())
        val old=Instant.ofEpochMilli(oldStart).atZone(zone).toLocalDate();val next=Instant.ofEpochMilli(newStart).atZone(zone).toLocalDate()
        val names=listOf("MO","TU","WE","TH","FR","SA","SU")
        val delta=next.dayOfWeek.value-old.dayOfWeek.value
        return rrule.split(';').joinToString(";"){part->when{
            part.startsWith("BYDAY=")->"BYDAY="+part.removePrefix("BYDAY=").split(',').joinToString(","){token->
                val suffix=token.takeLast(2);val prefix=token.dropLast(2);val index=names.indexOf(suffix)
                if(index<0)token else prefix+names[(index+delta+14)%7]
            }
            part.startsWith("BYMONTHDAY=")->"BYMONTHDAY=${next.dayOfMonth}"
            else->part
        }}
    }
}

/** Small durable repair queue for a Calendar edit that succeeded before its linked alarm mutation. */
class CalendarLinkRepairStore(context:Context){
    private val prefs=context.applicationContext.getSharedPreferences("calendar_link_repairs_v1",Context.MODE_PRIVATE)
    fun enqueue(value:String){prefs.edit().putStringSet("pending",pending()+value).apply()}
    fun pending():Set<String> = prefs.getStringSet("pending",emptySet())?.toSet().orEmpty()
    fun remove(value:String){prefs.edit().putStringSet("pending",pending()-value).apply()}
}
