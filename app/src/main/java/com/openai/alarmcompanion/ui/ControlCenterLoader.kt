package com.openai.alarmcompanion.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.content.ContentUris
import android.os.SystemClock
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmState
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.core.AlarmStore
import com.openai.alarmcompanion.core.ExecutionHorizon
import com.openai.alarmcompanion.core.LifecyclePresentationReducer
import com.openai.alarmcompanion.reconcile.DesiredAlarmSnapshot
import com.openai.alarmcompanion.reconcile.BridgeTransport
import java.util.LinkedHashMap

data class ControlCenterSnapshot(
    val items:List<ControlCenterItem>,
    val calendarAvailable:Boolean,
    val canonicalAvailable:Boolean,
    val updating:Boolean=false,
    val updatedAtEpochMs:Long=System.currentTimeMillis(),
    val error:String?=null
)

class ControlCenterLoader(
    private val context:Context,
    private val store:AlarmStore=ServiceLocator.store(context),
    private val bridge:()->BridgeTransport?={ServiceLocator.bridgeTransport(context)}
){
    private val cache=object:LinkedHashMap<String,ControlCenterSnapshot>(8,0.75f,true){override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,ControlCenterSnapshot>?)=size>8}

    fun cached(from:Long,to:Long):ControlCenterSnapshot?{
        val found=synchronized(this){cache[key(from,to)]}
        CalendarDiagnostics.record(context,if(found==null)CalendarDiagnosticEvent.CACHE_MISS else CalendarDiagnosticEvent.CACHE_HIT,
            if(found==null)CalendarDiagnosticResult.EMPTY else CalendarDiagnosticResult.OK,found?.items?.size?:0)
        return found
    }
    fun invalidate(){synchronized(this){cache.clear()};CalendarDiagnostics.record(context,CalendarDiagnosticEvent.CACHE_INVALIDATED,CalendarDiagnosticResult.OK)}

    /** A mutation response already committed remotely and applied locally. No refetch
     * is needed to give both linked calendar panes the same accepted revision. */
    fun committedItem(value:DesiredAlarmSnapshot):ControlCenterItem {
        return remoteAlarm(value,store.getAlarm(value.alarmId)?.let{localItem(it,store)})
    }

    fun search(query:String):List<ControlCenterItem>{
        val started=SystemClock.elapsedRealtime()
        val desired=try{bridge()?.searchSchedule(query)}catch(error:Exception){
            CalendarDiagnostics.record(context,CalendarDiagnosticEvent.SCHEDULE_SEARCH,CalendarDiagnosticResult.FAILED,elapsedMs=SystemClock.elapsedRealtime()-started)
            throw error
        }?:run{
            CalendarDiagnostics.record(context,CalendarDiagnosticEvent.SCHEDULE_SEARCH,CalendarDiagnosticResult.UNAVAILABLE,elapsedMs=SystemClock.elapsedRealtime()-started)
            return emptyList()
        }
        CalendarDiagnostics.record(context,CalendarDiagnosticEvent.SCHEDULE_SEARCH,if(desired.isEmpty())CalendarDiagnosticResult.EMPTY else CalendarDiagnosticResult.OK,
            desired.size,SystemClock.elapsedRealtime()-started)
        return desired.filter{!it.canceled}.mapNotNull{value->
            val phone=store.getAlarm(value.alarmId)?.let{localItem(it,store)}
            if(ControlCenterLifecyclePolicy.suppressCanonical(value.revision,phone))null else remoteAlarm(value,phone)
        }
    }

    fun localSnapshot(now:Long=System.currentTimeMillis(),from:Long=now,to:Long=now+60L*86_400_000L):ControlCenterSnapshot {
        val started=SystemClock.elapsedRealtime()
        val result=ControlCenterSnapshot(
            items=localAlarms(from,to),calendarAvailable=false,canonicalAvailable=false,updating=true
        )
        CalendarDiagnostics.record(context,CalendarDiagnosticEvent.LOCAL_SNAPSHOT,CalendarDiagnosticResult.OK,result.items.size,SystemClock.elapsedRealtime()-started)
        return result
    }

    fun refreshed(now:Long=System.currentTimeMillis(),from:Long=now,to:Long=now+60L*86_400_000L):ControlCenterSnapshot{
        require(to>=from&&to-from<=93L*86_400_000L)
        val started=SystemClock.elapsedRealtime()
        val remoteResult=runCatching{bridge()?.fetchSchedule(from,to)?:error("bridge_not_configured")}
        CalendarDiagnostics.record(context,CalendarDiagnosticEvent.SCHEDULE_FETCH,
            if(remoteResult.isSuccess)CalendarDiagnosticResult.OK else CalendarDiagnosticResult.UNAVAILABLE,
            remoteResult.getOrNull()?.size?:0,SystemClock.elapsedRealtime()-started)
        val visibleLocal=localAlarms(from,to)
        val local=visibleLocal.associateBy{it.alarmId}.toMutableMap()
        remoteResult.getOrDefault(emptyList()).forEach{desired->if(!local.containsKey(desired.alarmId))store.getAlarm(desired.alarmId)?.let{local[desired.alarmId]=localItem(it,store)}}
        val canonical=remoteResult.getOrDefault(emptyList()).filter{!it.canceled}.mapNotNull{desired->
            val phone=local[desired.alarmId]
            if(ControlCenterLifecyclePolicy.suppressCanonical(desired.revision,phone))null else remoteAlarm(desired,phone)
        }
        val alarms=if(remoteResult.isSuccess)canonical else visibleLocal
        // Calendar Provider is never an ambient schedule feed. It is consulted only
        // for stable event IDs already explicitly linked by canonical Alarm Companion data.
        val linkedIds=ControlCenterLogic.explicitCalendarIds(alarms)
        val calendarStarted=SystemClock.elapsedRealtime()
        val calendarResult=when {
            linkedIds.isEmpty()->Result.success(emptyList())
            context.checkSelfPermission(Manifest.permission.READ_CALENDAR)!=PackageManager.PERMISSION_GRANTED->Result.failure(SecurityException("calendar_permission_for_explicit_links"))
            else->runCatching{linkedCalendar(alarms)}
        }
        if(linkedIds.isNotEmpty())CalendarDiagnostics.record(context,CalendarDiagnosticEvent.LINKED_CALENDAR_QUERY,
            when{calendarResult.isSuccess->CalendarDiagnosticResult.OK;context.checkSelfPermission(Manifest.permission.READ_CALENDAR)!=PackageManager.PERMISSION_GRANTED->CalendarDiagnosticResult.PERMISSION_DENIED;else->CalendarDiagnosticResult.FAILED},
            calendarResult.getOrNull()?.size?:0,SystemClock.elapsedRealtime()-calendarStarted)
        val result=ControlCenterSnapshot(
            items=ControlCenterLogic.merge(calendarResult.getOrDefault(emptyList()),alarms),
            calendarAvailable=calendarResult.isSuccess,canonicalAvailable=remoteResult.isSuccess,
            updating=false,updatedAtEpochMs=System.currentTimeMillis(),
            error=buildList{if(calendarResult.isFailure)add("Linked Calendar item unavailable");if(remoteResult.isFailure)add("Alarm Companion sync unavailable")}.takeIf{it.isNotEmpty()}?.joinToString(" · ")
        )
        synchronized(this){cache[key(from,to)]=result}
        CalendarDiagnostics.record(context,CalendarDiagnosticEvent.RANGE_REFRESH,
            if(remoteResult.isSuccess&&calendarResult.isSuccess)CalendarDiagnosticResult.OK else CalendarDiagnosticResult.UNAVAILABLE,
            result.items.size,SystemClock.elapsedRealtime()-started)
        return result
    }

    private fun localAlarms(from:Long,to:Long):List<ControlCenterItem>{
        return store.listCalendarRange(from,to).map { record -> localItem(record,store) }
    }

    private fun localItem(record:AlarmRecord,store:AlarmStore):ControlCenterItem{
        val lifecycle=runCatching{LifecyclePresentationReducer.reduce(record.state,record.revision,store.listEvents(record.alarmId,30))}
            .getOrElse{com.openai.alarmcompanion.core.LifecyclePresentation(record.state==AlarmState.PERSISTED,false,null)}
        val effectiveState=when(lifecycle.definitive){
            AlarmEventType.DISMISSED->AlarmState.DISMISSED
            AlarmEventType.CANCELED->AlarmState.CANCELED
            AlarmEventType.FIRED,AlarmEventType.ARMED_INFERRED_FROM_FIRE->AlarmState.FIRED
            AlarmEventType.OUTPUT_STARTED->AlarmState.OUTPUT_STARTED
            AlarmEventType.ARMED,AlarmEventType.REARMED_AFTER_BOOT->AlarmState.ARMED
            AlarmEventType.ERROR,AlarmEventType.MISSED_DURING_DEVICE_OFFLINE->AlarmState.ERROR
            else->record.state
        }
        return ControlCenterItem(
                stableId="alarm:${record.alarmId}",title=record.label,startEpochMs=record.fireAtEpochMs,endEpochMs=if(record.entityKind==com.openai.alarmcompanion.core.ScheduleEntityKind.EVENT)record.fireAtEpochMs+record.durationMinutes*60_000L else record.fireAtEpochMs,
                source=ControlItemSource.ALARM_COMPANION,alarmId=record.alarmId,revision=record.revision,mode=record.mode,
                entityKind=record.entityKind,alarmState=effectiveState,snoozed=lifecycle.snoozed,pending=lifecycle.pendingFor(record.mode),
                allDay=record.allDay,priorityLevel=record.priorityLevel,notes=record.notes,noteTitle=record.noteTitle,notesPreview=record.notesPreview,location=record.location,error=record.lastErrorDetail
            )
    }

    private fun remoteAlarm(value:DesiredAlarmSnapshot,local:ControlCenterItem?):ControlCenterItem{
        val currentLocal=local?.takeIf{it.revision==value.revision}
        val metadata=value.metadata
        val intentionalDeferred=local==null&&metadata["virtual_occurrence"]=="true"&&!ExecutionHorizon.shouldArmNow(value.fireAtEpochMs)
        return ControlCenterItem(
            stableId="alarm:${value.alarmId}",title=value.label,startEpochMs=value.fireAtEpochMs,endEpochMs=if(metadata["entity_kind"]=="event")value.fireAtEpochMs+(metadata["duration_minutes"]?.toLongOrNull()?.coerceAtLeast(1L)?:60L)*60_000 else value.fireAtEpochMs,
            source=ControlItemSource.ALARM_COMPANION,alarmId=value.alarmId,revision=value.revision,mode=value.mode,
            entityKind=if(metadata["entity_kind"]=="event")com.openai.alarmcompanion.core.ScheduleEntityKind.EVENT else com.openai.alarmcompanion.core.ScheduleEntityKind.REMINDER,
            alarmState=currentLocal?.alarmState?:AlarmState.DEFERRED.takeIf{intentionalDeferred},snoozed=currentLocal?.snoozed==true,
            pending=ControlCenterLifecyclePolicy.pending(value.fireAtEpochMs,value.revision,local,intentionalDeferred),
            calendarEventId=metadata["calendar_event_id"]?.toLongOrNull(),calendarInstanceStartMs=metadata["calendar_instance_start_ms"]?.toLongOrNull(),
            calendarLeadMinutes=metadata["calendar_lead_minutes"]?.toIntOrNull(),seriesId=metadata["series_id"]?.takeIf{it.isNotBlank()},
            occurrenceLocalDate=metadata["occurrence_local_date"]?.takeIf{it.isNotBlank()},virtualOccurrence=metadata["virtual_occurrence"]=="true",
            allDay=metadata["all_day"]=="true",priorityLevel=com.openai.alarmcompanion.core.PriorityCompatibility.fromRemote(metadata["priority_level"]?.toIntOrNull(),metadata["priority_model"]),
            notes=metadata["notes"].takeUnless{metadata["notes_is_null"]=="true"},noteTitle=metadata["note_title"].takeUnless{metadata["note_title_is_null"]=="true"},notesPreview=metadata["notes_preview"]?:"body",location=metadata["location"]?.takeIf{it.isNotBlank()},error=currentLocal?.error
        )
    }

    private fun linkedCalendar(alarms:List<ControlCenterItem>):List<ControlCenterItem>{
        return alarms.mapNotNull { alarm ->
            val eventId=alarm.calendarEventId?:return@mapNotNull null
            val uri=ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI,eventId)
            context.contentResolver.query(uri,arrayOf(CalendarContract.Events.TITLE,CalendarContract.Events.DTSTART,CalendarContract.Events.DTEND,CalendarContract.Events.RRULE,CalendarContract.Events.ALL_DAY,CalendarContract.Events.CALENDAR_ID,CalendarContract.Events.DESCRIPTION),null,null,null)?.use { c ->
                if(!c.moveToFirst())return@use null
                val calendarId=c.getLong(5)
                val authorized=context.contentResolver.query(ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI,calendarId),arrayOf(CalendarContract.Calendars.ACCOUNT_NAME),null,null,null)?.use{cal->cal.moveToFirst()&&GoogleAccountPolicy.accepts(cal.getString(0))}==true
                if(!authorized)return@use null
                val start=alarm.calendarInstanceStartMs?:c.getLong(1)
                val providerStart=c.getLong(1);val providerEnd=if(c.isNull(2))providerStart+3_600_000 else c.getLong(2)
                val annotation=CalendarNoteAnnotations(context).effective(eventId,start)
                ControlCenterItem(stableId="calendar:$eventId:$start",title=c.getString(0)?.trim().orEmpty().ifBlank{"Linked Calendar event"},
                    startEpochMs=start,endEpochMs=start+(providerEnd-providerStart).coerceAtLeast(60_000),source=ControlItemSource.CALENDAR,
                    entityKind=com.openai.alarmcompanion.core.ScheduleEntityKind.EVENT,calendarEventId=eventId,calendarInstanceStartMs=start,
                    calendarRecurring=!c.getString(3).isNullOrBlank(),allDay=c.getInt(4)!=0,notes=if(c.isNull(6))null else c.getString(6),noteTitle=annotation?.noteTitle,notesPreview=annotation?.notesPreview?:"body")
            }
        }.distinctBy{it.calendarEventId to it.calendarInstanceStartMs}
    }

    private fun key(from:Long,to:Long)="$from:$to"
}
