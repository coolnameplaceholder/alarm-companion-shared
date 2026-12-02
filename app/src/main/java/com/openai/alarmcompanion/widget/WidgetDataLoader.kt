package com.openai.alarmcompanion.widget

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmState
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.LifecyclePresentationReducer
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.ui.PriorityArtwork
import java.util.Locale

internal object WidgetDataLoader {
    fun load(context: Context, nowEpochMs: Long = System.currentTimeMillis()): WidgetSnapshot {
        val app = context.applicationContext
        val alarmResult = runCatching { queryAlarms(app, nowEpochMs) }
        val native=alarmResult.getOrDefault(emptyList())
        return WidgetPresentation.build(
            calendar = native.filter{it.kind==WidgetItemKind.CALENDAR},
            alarms = native.filter{it.kind==WidgetItemKind.ALARM},
            permission = true,
            readFailed = false,
            alarmReadFailed = alarmResult.isFailure
        )
    }

    private fun queryAlarms(context: Context, nowEpochMs: Long): List<WidgetItem> {
        val store = ServiceLocator.store(context)
        return store.listVisibleFuture(nowEpochMs).mapIndexed { index, record ->
            // Only the near-term cards need event details; the count still covers all future local alarms.
            val lifecycle = if(index<10)runCatching {
                LifecyclePresentationReducer.reduce(record.state,record.revision,store.listEvents(record.alarmId,20))
            }.getOrNull() else null
            val snoozed=lifecycle?.snoozed==true
            WidgetItem(
                id = "alarm:${record.alarmId}:${record.revision}",
                startEpochMs = record.fireAtEpochMs,
                endEpochMs = if(record.entityKind==ScheduleEntityKind.EVENT)record.fireAtEpochMs + record.durationMinutes*60_000L else record.fireAtEpochMs,
                title = record.label,
                detail = buildList {
                    add(if(record.entityKind==ScheduleEntityKind.EVENT)"Event" else "Reminder")
                    if(record.mode==AlarmMode.NONE||record.entityKind==ScheduleEntityKind.REMINDER)add(com.openai.alarmcompanion.ui.ControlCenterLogic.policyLabel(record.mode))
                    if(snoozed)add("Snoozed")
                    if(record.state==AlarmState.ERROR)add("Needs attention")
                    else if(lifecycle?.pendingFor(record.mode)==true)add("Sync pending")
                }.joinToString(" · "),
                kind = if(record.entityKind==ScheduleEntityKind.EVENT)WidgetItemKind.CALENDAR else WidgetItemKind.ALARM,
                armed = record.state == AlarmState.ARMED,
                allDay = record.allDay,
                priorityLevel = record.priorityLevel,
                urgencyLevel = PriorityArtwork.urgency(record.mode)
            )
        }
    }
}
