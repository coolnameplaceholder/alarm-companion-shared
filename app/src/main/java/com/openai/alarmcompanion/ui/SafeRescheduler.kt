package com.openai.alarmcompanion.ui

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.DeviceMutationStatus
import com.openai.alarmcompanion.core.ExecutionHorizon
import com.openai.alarmcompanion.core.CancelAlarmCommand
import com.openai.alarmcompanion.core.ScheduleAlarmCommand
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.reconcile.DesiredAlarmSnapshot
import com.openai.alarmcompanion.reconcile.RescheduleRequest
import com.openai.alarmcompanion.reconcile.MutationScope

sealed interface SafeRescheduleResult {
    data class Armed(val desired:DesiredAlarmSnapshot):SafeRescheduleResult
    data class Deferred(val desired:DesiredAlarmSnapshot):SafeRescheduleResult
    /** Canonical calendar-only item persisted intentionally without an alarm. */
    data class CalendarOnly(val desired:DesiredAlarmSnapshot):SafeRescheduleResult
    data class Failed(val code:String,val serverCommitted:Boolean,val desired:DesiredAlarmSnapshot?=null):SafeRescheduleResult
}

class SafeRescheduler(
    private val gateway:CanonicalRescheduleGateway,
    private val applier:CanonicalAlarmApplier,
    private val canceler:CanonicalAlarmCanceler?=null,
    private val deferrer:CanonicalAlarmDeferrer?=null,
    private val now:()->Long={System.currentTimeMillis()}
) {
    fun reschedule(request:RescheduleRequest,oldRevision:Long):SafeRescheduleResult {
        val desired=try{gateway.reschedule(request)}catch(error:Exception){
            return SafeRescheduleResult.Failed(error.message?.take(160)?:"server_unavailable",false)
        }
        val split=request.scope==MutationScope.THIS_AND_FOLLOWING
        if((!split&&desired.alarmId!=request.alarmId)||(!split&&desired.revision<=oldRevision)||desired.canceled){
            return SafeRescheduleResult.Failed("invalid_canonical_response",true,desired)
        }
        val command=ScheduleAlarmCommand(
            alarmId=desired.alarmId,revision=desired.revision,fireAtEpochMs=desired.fireAtEpochMs,
            displayTimezone=desired.displayTimezone,label=desired.label,mode=desired.mode,
            serverCommandId="device-reschedule:${request.requestId}",
            entityKind=if(desired.metadata["entity_kind"]=="event")ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER,
            durationMinutes=desired.metadata["duration_minutes"]?.toIntOrNull()?:0,
            allDay=desired.metadata["all_day"]=="true",
            notes=desired.metadata["notes"].takeUnless{desired.metadata["notes_is_null"]=="true"},noteTitle=desired.metadata["note_title"].takeUnless{desired.metadata["note_title_is_null"]=="true"},notesPreview=desired.metadata["notes_preview"]?:"body",location=desired.metadata["location"]?.takeIf{it.isNotBlank()}
        )
        val farFuture=!ExecutionHorizon.shouldArmNow(desired.fireAtEpochMs,now())
        val result=if(farFuture)(deferrer?:return SafeRescheduleResult.Failed("deferred_apply_unavailable",true,desired)).defer(command) else applier.apply(command)
        val calendarOnly=desired.mode==com.openai.alarmcompanion.core.AlarmMode.NONE&&result.status in setOf(DeviceMutationStatus.SUPPRESSED,DeviceMutationStatus.DEFERRED)
        return if(calendarOnly||result.status in setOf(DeviceMutationStatus.ARMED,DeviceMutationStatus.ALREADY_ARMED,DeviceMutationStatus.DEFERRED)) {
            if(split){
                val oldCancel=canceler?.cancel(CancelAlarmCommand(request.alarmId,oldRevision+1,"series-split:${request.requestId}"))
                    ?:return SafeRescheduleResult.Failed("old_occurrence_cancel_unavailable",true,desired)
                if(oldCancel.status !in setOf(DeviceMutationStatus.CANCELED,DeviceMutationStatus.ALREADY_CANCELED,DeviceMutationStatus.STALE_IGNORED))
                    return SafeRescheduleResult.Failed(oldCancel.errorCode?:"old_occurrence_not_canceled",true,desired)
            }
            if(calendarOnly)SafeRescheduleResult.CalendarOnly(desired) else if(result.status==DeviceMutationStatus.DEFERRED)SafeRescheduleResult.Deferred(desired) else SafeRescheduleResult.Armed(desired)
        } else {
            SafeRescheduleResult.Failed(result.errorCode?:result.status.name.lowercase(),true,desired)
        }
    }

    companion object {
        fun from(context:Context):SafeRescheduler? {
            val transport=ServiceLocator.bridgeTransport(context)?:return null
            val coordinator=ServiceLocator.coordinator(context)
            return SafeRescheduler(
                CanonicalRescheduleGateway { transport.reschedule(it) },
                CanonicalAlarmApplier { coordinator.schedule(it) },
                CanonicalAlarmCanceler { coordinator.cancel(it) },
                CanonicalAlarmDeferrer { coordinator.defer(it) }
            )
        }
    }
}

fun interface CanonicalRescheduleGateway { fun reschedule(request:RescheduleRequest):DesiredAlarmSnapshot }
fun interface CanonicalAlarmApplier { fun apply(command:ScheduleAlarmCommand):com.openai.alarmcompanion.core.DeviceMutationResult }
fun interface CanonicalAlarmCanceler { fun cancel(command:CancelAlarmCommand):com.openai.alarmcompanion.core.DeviceMutationResult }
fun interface CanonicalAlarmDeferrer { fun defer(command:ScheduleAlarmCommand):com.openai.alarmcompanion.core.DeviceMutationResult }
