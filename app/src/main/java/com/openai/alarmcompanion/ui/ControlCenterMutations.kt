package com.openai.alarmcompanion.ui

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.CancelAlarmCommand
import com.openai.alarmcompanion.core.DeviceMutationStatus
import com.openai.alarmcompanion.core.ScheduleAlarmCommand
import com.openai.alarmcompanion.core.ExecutionHorizon
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.reconcile.AlertPolicyRequest
import com.openai.alarmcompanion.reconcile.ControlCancelRequest
import com.openai.alarmcompanion.reconcile.CalendarAlertRequest
import com.openai.alarmcompanion.reconcile.DesiredAlarmSnapshot
import com.openai.alarmcompanion.reconcile.DetailsPatchRequest
import com.openai.alarmcompanion.reconcile.MutationScope
import com.openai.alarmcompanion.reconcile.PriorityRequest
import com.openai.alarmcompanion.reconcile.ReminderCreateRequest
import com.openai.alarmcompanion.reconcile.ReminderSeriesCreateRequest
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater
import java.util.UUID

sealed interface ControlMutationResult {
    data class Applied(val desired:DesiredAlarmSnapshot?,val localStatus:DeviceMutationStatus):ControlMutationResult
    data class Failed(val message:String,val serverCommitted:Boolean=false):ControlMutationResult
}

class ControlCenterMutations(private val context:Context,private val bridgeOverride:com.openai.alarmcompanion.reconcile.BridgeTransport?=null){
    private val transport get()=bridgeOverride?:ServiceLocator.bridgeTransport(context)

    fun rename(item:ControlCenterItem,title:String,requestId:String):ControlMutationResult{
        val alarmId=item.alarmId?:return ControlMutationResult.Failed("This item cannot be renamed here")
        val revision=item.revision?:return ControlMutationResult.Failed("Refresh this item before editing")
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        if(item.snoozed||item.startEpochMs<=System.currentTimeMillis())return ControlMutationResult.Failed("Finish the active reminder before editing its title")
        val desired=try{bridge.renameItem(com.openai.alarmcompanion.reconcile.TitleRequest(requestId,alarmId,title,revision,item.seriesId,item.occurrenceLocalDate))}
            catch(error:Exception){return ControlMutationResult.Failed("Title could not be saved. Refresh the item and try again.")}
        if(desired.canceled){
            ServiceLocator.coordinator(context).cancel(CancelAlarmCommand(desired.alarmId,desired.revision,"control-title-canceled:${desired.alarmId}:${desired.revision}"))
            runCatching{AlarmWidgetUpdater.requestUpdate(context)}
            return ControlMutationResult.Failed("This item was canceled while the title was being edited. Refresh the schedule.",true)
        }
        return applyCanonical(desired,"control-title:${desired.alarmId}:${desired.revision}")
    }

    fun patchDetails(item:ControlCenterItem,notes:String?,noteTitle:String?,notesPreview:String,scope:MutationScope,requestId:String):ControlMutationResult{
        val alarmId=item.alarmId?:return ControlMutationResult.Failed("This item has no companion alarm")
        val revision=item.revision?:return ControlMutationResult.Failed("Refresh this item before editing")
        if(item.snoozed||item.startEpochMs<=System.currentTimeMillis())return ControlMutationResult.Failed("Finish the active reminder before editing details")
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        val desired=try{bridge.patchDetails(DetailsPatchRequest(requestId,alarmId,revision,scope,notes,noteTitle,notesPreview))}
            catch(error:Exception){return ControlMutationResult.Failed(error.message?:"Details could not be saved. Refresh and retry.")}
        if(desired.canceled)return ControlMutationResult.Failed("This item was canceled while details were being edited. Refresh the schedule.",true)
        return applyCanonical(desired,"control-details:${desired.alarmId}:${desired.revision}")
    }

    fun setPolicy(item:ControlCenterItem,mode:AlarmMode,scope:MutationScope,leadMinutes:Int=0,requestId:String=UUID.randomUUID().toString()):ControlMutationResult{
        if(item.alarmId==null)return createCalendarAlert(item,mode,leadMinutes,scope,requestId)
        val alarmId=item.alarmId
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        val desired=try{bridge.setAlertPolicy(AlertPolicyRequest(requestId,alarmId,mode,scope,item.seriesId,item.occurrenceLocalDate))}
            catch(error:Exception){return ControlMutationResult.Failed(error.message?:"Policy update failed")}
        if(desired.mode!=mode)return ControlMutationResult.Failed("Bridge does not support the requested delivery; phone state was not changed",serverCommitted=true)
        val coordinator=ServiceLocator.coordinator(context);val command=ScheduleAlarmCommand(
            alarmId=desired.alarmId,revision=desired.revision,fireAtEpochMs=desired.fireAtEpochMs,
            displayTimezone=desired.displayTimezone,label=desired.label,mode=desired.mode,
            serverCommandId="control-policy:${desired.alarmId}:${desired.revision}",
            entityKind=desired.entityKind(),durationMinutes=desired.durationMinutes(),
            allDay=desired.metadata["all_day"]=="true",
            notes=desired.metadata["notes"].takeUnless{desired.metadata["notes_is_null"]=="true"},
            location=desired.metadata["location"]?.takeIf{it.isNotBlank()},priorityLevel=desired.priorityLevel(),
            noteTitle=desired.metadata["note_title"].takeUnless{desired.metadata["note_title_is_null"]=="true"},notesPreview=desired.metadata["notes_preview"]?:"body"
        );val result=if(ExecutionHorizon.shouldArmNow(desired.fireAtEpochMs))coordinator.schedule(command) else coordinator.defer(command)
        val accepted=if(mode==AlarmMode.NONE)result.status in setOf(DeviceMutationStatus.SUPPRESSED,DeviceMutationStatus.DEFERRED)
            else result.status in setOf(DeviceMutationStatus.ARMED,DeviceMutationStatus.ALREADY_ARMED,DeviceMutationStatus.DEFERRED)
        if(!accepted)return ControlMutationResult.Failed(result.errorCode?:"Phone did not apply the canonical policy",serverCommitted=true)
        runCatching{AlarmWidgetUpdater.requestUpdate(context)}
        return ControlMutationResult.Applied(desired,result.status)
    }

    fun setPriority(item:ControlCenterItem,priorityLevel:Int,scope:MutationScope,requestId:String=UUID.randomUUID().toString()):ControlMutationResult{
        val alarmId=item.alarmId?:return ControlMutationResult.Failed("Priority requires an Alarm Companion item")
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        val desired=try{bridge.setPriority(PriorityRequest(requestId,alarmId,priorityLevel,scope,item.seriesId,item.occurrenceLocalDate))}
            catch(error:Exception){return ControlMutationResult.Failed(error.message?:"Priority update failed")}
        return applyCanonical(desired,"control-priority:${desired.alarmId}:${desired.revision}")
    }

    fun createReminder(draft:CreationDraft,requestId:String=UUID.randomUUID().toString()):ControlMutationResult{
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        if(draft.recurrence!=RecurrenceChoice.NONE){
            return try{
                val created=bridge.createReminderSeries(ReminderSeriesCreateRequest(
                    requestId,draft.title,draft.policy,draft.time.withSecond(0).withNano(0).toString(),draft.timezone,draft.date.toString(),draft.endDate?.toString(),
                    draft.recurrence.wire,draft.interval,draft.weekdays,draft.date.dayOfMonth,draft.date.monthValue,
                    if(draft.kind==CreationKind.EVENT)ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER,
                    if(draft.kind==CreationKind.EVENT)draft.durationMinutes else 0,draft.allDay,draft.notes,draft.location,draft.priorityLevel
                ))
                created.desired?.let{
                    if(it.mode!=draft.policy)return ControlMutationResult.Failed("Bridge does not support the requested delivery; phone state was not changed",serverCommitted=true)
                    val first=applyCanonical(it,"reminder-series-create:$requestId")
                    if(first is ControlMutationResult.Failed)first else{
                        val summary=ReconciliationRuntime.requestBlocking(context,ReconcileTrigger.MANUAL).summary
                        if(summary.fetchError!=null)ControlMutationResult.Failed("Series created; phone reconciliation is pending",true) else first
                    }
                }?:ControlMutationResult.Applied(null,DeviceMutationStatus.DEFERRED).also{runCatching{AlarmWidgetUpdater.requestUpdate(context)}}
            }catch(error:Exception){ControlMutationResult.Failed(error.message?:"Recurring reminder creation failed")}
        }
        val isEvent=draft.kind==CreationKind.EVENT
        val desired=try{bridge.createReminder(ReminderCreateRequest(requestId,draft.startEpochMs,draft.timezone,draft.title,draft.policy,
            if(isEvent)ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER,if(isEvent)draft.durationMinutes else 0,draft.allDay,draft.notes,draft.location,draft.priorityLevel))}
            catch(error:Exception){return ControlMutationResult.Failed(error.message?:"Reminder creation failed")}
        if(desired.mode!=draft.policy)return ControlMutationResult.Failed("Bridge does not support the requested delivery; phone state was not changed",serverCommitted=true)
        return applyCanonical(desired,"reminder-create:$requestId")
    }

    fun createLinkedReminder(item:ControlCenterItem,mode:AlarmMode,leadMinutes:Int,recurring:Boolean,requestId:String=UUID.randomUUID().toString()):ControlMutationResult{
        val eventId=item.calendarEventId?:return ControlMutationResult.Failed("Calendar identity is unavailable")
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        val desired=try{
            if(recurring)bridge.createCalendarSeriesAlert(CalendarEditor(context).seriesAlertRequest(item,mode,leadMinutes,requestId))
            else bridge.createCalendarAlert(CalendarAlertRequest(requestId,eventId.toString(),item.calendarInstanceStartMs?:item.startEpochMs,leadMinutes,item.startEpochMs-leadMinutes*60_000L,java.time.ZoneId.systemDefault().id,item.title,mode))
        }catch(error:Exception){return ControlMutationResult.Failed(error.message?:"Linked reminder creation failed")}
        return applyCanonical(desired,"linked-reminder-create:$requestId")
    }

    private fun createCalendarAlert(item:ControlCenterItem,mode:AlarmMode,leadMinutes:Int,scope:MutationScope,requestId:String):ControlMutationResult{
        if(mode==AlarmMode.NONE)return ControlMutationResult.Applied(null,DeviceMutationStatus.SUPPRESSED)
        val eventId=item.calendarEventId?:return ControlMutationResult.Failed("Calendar identity is unavailable")
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        val desired=try{
            if(item.calendarRecurring&&scope==MutationScope.THIS_AND_FOLLOWING)
                bridge.createCalendarSeriesAlert(CalendarEditor(context).seriesAlertRequest(item,mode,leadMinutes,requestId))
            else bridge.createCalendarAlert(CalendarAlertRequest(
                requestId,eventId.toString(),item.calendarInstanceStartMs?:item.startEpochMs,leadMinutes,
                item.startEpochMs-leadMinutes*60_000L,java.time.ZoneId.systemDefault().id,item.title,mode
            ))
        }catch(error:Exception){return ControlMutationResult.Failed(error.message?:"Could not create Calendar alert")}
        val coordinator=ServiceLocator.coordinator(context);val command=ScheduleAlarmCommand(
            desired.alarmId,desired.revision,desired.fireAtEpochMs,desired.displayTimezone,desired.label,desired.mode,
            "calendar-alert:${desired.alarmId}:${desired.revision}",desired.entityKind(),desired.durationMinutes(),
            desired.metadata["all_day"]=="true",desired.metadata["notes"].takeUnless{desired.metadata["notes_is_null"]=="true"},
            desired.metadata["location"]?.takeIf{it.isNotBlank()},desired.priorityLevel(),
            desired.metadata["note_title"].takeUnless{desired.metadata["note_title_is_null"]=="true"},desired.metadata["notes_preview"]?:"body"
        );val local=if(ExecutionHorizon.shouldArmNow(desired.fireAtEpochMs))coordinator.schedule(command) else coordinator.defer(command)
        if(local.status !in setOf(DeviceMutationStatus.ARMED,DeviceMutationStatus.ALREADY_ARMED,DeviceMutationStatus.DEFERRED,DeviceMutationStatus.SUPPRESSED))
            return ControlMutationResult.Failed(local.errorCode?:"Calendar alert committed but this phone did not arm",true)
        runCatching{AlarmWidgetUpdater.requestUpdate(context)}
        return ControlMutationResult.Applied(desired,local.status)
    }

    private fun applyCanonical(desired:DesiredAlarmSnapshot,commandId:String):ControlMutationResult{
        val coordinator=ServiceLocator.coordinator(context);val command=ScheduleAlarmCommand(desired.alarmId,desired.revision,desired.fireAtEpochMs,desired.displayTimezone,desired.label,desired.mode,commandId,
            desired.entityKind(),desired.durationMinutes(),desired.metadata["all_day"]=="true",desired.metadata["notes"].takeUnless{desired.metadata["notes_is_null"]=="true"},desired.metadata["location"]?.takeIf{it.isNotBlank()},desired.priorityLevel(),
            desired.metadata["note_title"].takeUnless{desired.metadata["note_title_is_null"]=="true"},desired.metadata["notes_preview"]?:"body")
        val local=if(ExecutionHorizon.shouldArmNow(desired.fireAtEpochMs))coordinator.schedule(command) else coordinator.defer(command)
        val accepted=local.status in setOf(DeviceMutationStatus.ARMED,DeviceMutationStatus.ALREADY_ARMED,DeviceMutationStatus.DEFERRED,DeviceMutationStatus.SUPPRESSED)
        if(!accepted)return ControlMutationResult.Failed(local.errorCode?:"Canonical reminder committed but local apply failed",true)
        runCatching{AlarmWidgetUpdater.requestUpdate(context)};return ControlMutationResult.Applied(desired,local.status)
    }

    fun cancel(item:ControlCenterItem,scope:MutationScope,requestId:String=UUID.randomUUID().toString()):ControlMutationResult{
        val alarmId=item.alarmId?:return ControlMutationResult.Failed("Calendar cancellation is handled by the Calendar provider")
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        val canonical=try{bridge.cancelFromControl(ControlCancelRequest(requestId,alarmId,scope,item.seriesId,item.occurrenceLocalDate))}
            catch(error:Exception){return ControlMutationResult.Failed(error.message?:"Cancellation failed")}
        val desired=runCatching{bridge.fetchDesired().firstOrNull{it.alarmId==alarmId&&it.canceled}}.getOrNull()
        val revision=desired?.revision?:canonical.revision
        val local=ServiceLocator.coordinator(context).cancel(CancelAlarmCommand(alarmId,revision,"control-cancel:$alarmId:$revision"))
        if(local.status !in setOf(DeviceMutationStatus.CANCELED,DeviceMutationStatus.ALREADY_CANCELED,DeviceMutationStatus.STALE_IGNORED))
            return ControlMutationResult.Failed(local.errorCode?:"Server canceled it, but phone cleanup is pending",serverCommitted=true)
        runCatching{AlarmWidgetUpdater.requestUpdate(context)}
        return ControlMutationResult.Applied(desired,local.status)
    }

    fun linkCalendar(item:ControlCenterItem,desired:DesiredAlarmSnapshot,eventId:Long,instanceStartMs:Long,scope:MutationScope=MutationScope.THIS_OCCURRENCE,requestId:String=UUID.randomUUID().toString()):ControlMutationResult{
        val bridge=transport?:return ControlMutationResult.Failed("Phone is not paired")
        return try {
            val linked=bridge.linkCalendar(com.openai.alarmcompanion.reconcile.CalendarLinkRequest(
                requestId,desired.alarmId,eventId.toString(),instanceStartMs,item.calendarLeadMinutes?:0,true,scope
            ))
            ControlMutationResult.Applied(linked,DeviceMutationStatus.ALREADY_ARMED)
        } catch(error:Exception){ControlMutationResult.Failed(error.message?:"Calendar linkage update failed",true)}
    }
}

private fun DesiredAlarmSnapshot.entityKind():ScheduleEntityKind =
    if(metadata["entity_kind"]=="event")ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER

private fun DesiredAlarmSnapshot.durationMinutes():Int = metadata["duration_minutes"]?.toIntOrNull()?:0
private fun DesiredAlarmSnapshot.priorityLevel():Int = metadata["priority_level"]?.toIntOrNull()?.coerceIn(1,2)?:1
