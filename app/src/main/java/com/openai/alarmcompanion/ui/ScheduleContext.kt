package com.openai.alarmcompanion.ui

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.reconcile.DesiredAlarmSnapshot
import java.time.Instant
import kotlin.math.abs

enum class ScheduleSource { CALENDAR, ALARM_COMPANION }
data class ScheduleItem(val id:String,val title:String,val startEpochMs:Long,val endEpochMs:Long,val source:ScheduleSource)
data class ScheduleContextResult(
    val items:List<ScheduleItem>,val calendarAvailable:Boolean,val alarmCompanionAvailable:Boolean,
    val latencyMs:Long,val fromEpochMs:Long=Long.MIN_VALUE,val toEpochMs:Long=Long.MAX_VALUE,val error:String?=null
)

object ScheduleContextLogic {
    const val DEFAULT_PROXIMITY_MINUTES = 90

    fun merge(calendar:List<ScheduleItem>,alarms:List<ScheduleItem>):List<ScheduleItem> =
        (calendar + alarms).sortedWith(compareBy<ScheduleItem> { it.startEpochMs }.thenBy { it.source.ordinal }.thenBy { it.title })

    fun nearby(items:List<ScheduleItem>,candidateEpochMs:Long,minutes:Int=DEFAULT_PROXIMITY_MINUTES):List<ScheduleItem> {
        val window=minutes*60_000L
        return items.filter { item ->
            item.startEpochMs < candidateEpochMs + window && item.endEpochMs > candidateEpochMs - window
        }.sortedBy { abs(it.startEpochMs-candidateEpochMs) }
    }

    fun warning(result:ScheduleContextResult,candidateEpochMs:Long):String = when {
        !result.calendarAvailable || !result.alarmCompanionAvailable -> "Schedule unavailable"
        candidateEpochMs !in result.fromEpochMs..result.toEpochMs -> "Schedule outside loaded preview"
        else -> nearby(result.items,candidateEpochMs).firstOrNull()?.let { "⚠ ${it.title} nearby" } ?: "✓ No items within 90 min"
    }
}

class ScheduleContextLoader(private val context:Context) {
    fun load(fromEpochMs:Long,toEpochMs:Long):ScheduleContextResult {
        val started=System.nanoTime();val calendarAvailable=true;var alarmAvailable=false;val errors=mutableListOf<String>()
        val calendar=emptyList<ScheduleItem>()
        val alarms=runCatching { ServiceLocator.bridgeTransport(context)?.fetchSchedule(fromEpochMs,toEpochMs) ?: error("bridge_not_configured") }
            .onSuccess { alarmAvailable=true }.onFailure { errors+="alarm_companion" }.getOrDefault(emptyList())
            .filter { !it.canceled && it.fireAtEpochMs in fromEpochMs..toEpochMs }.map(::alarmItem)
        return ScheduleContextResult(ScheduleContextLogic.merge(calendar,alarms),calendarAvailable,alarmAvailable,
            (System.nanoTime()-started)/1_000_000,fromEpochMs,toEpochMs,errors.takeIf { it.isNotEmpty() }?.joinToString(",")).also {
            runCatching { ScheduleContextMetrics(context).record(it) }
        }
    }

    private fun alarmItem(value:DesiredAlarmSnapshot)=ScheduleItem(
        "alarm:${value.alarmId}:${value.revision}",value.label,value.fireAtEpochMs,value.fireAtEpochMs+(value.metadata["duration_minutes"]?.toLongOrNull()?.coerceAtLeast(1)?:1)*60_000,ScheduleSource.ALARM_COMPANION
    )
}
