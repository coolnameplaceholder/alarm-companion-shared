package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmCoordinator
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmEvent
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.core.AlarmStore
import com.openai.alarmcompanion.core.CancelAlarmCommand
import com.openai.alarmcompanion.core.DeviceMutationResult
import com.openai.alarmcompanion.core.DeviceMutationStatus
import com.openai.alarmcompanion.core.ScheduleAlarmCommand
import com.openai.alarmcompanion.core.ScheduleEntityKind
import org.json.JSONObject

interface LocalAlarmGateway {
    fun highestRevision(alarmId: String): Long?
    fun currentRecord(alarmId: String): AlarmRecord?
    fun hasEvent(alarmId: String, revision: Long, type: AlarmEventType): Boolean
    fun lifecycleEvents(alarmId: String, revision: Long): List<AlarmEvent> = emptyList()
    fun schedule(desired: DesiredAlarmSnapshot): DeviceMutationResult
    fun cancel(desired: DesiredAlarmSnapshot): DeviceMutationResult
}

class CoordinatorLocalAlarmGateway(
    private val store: AlarmStore,
    private val coordinator: AlarmCoordinator
) : LocalAlarmGateway {
    override fun highestRevision(alarmId: String): Long? = store.getHighestRevision(alarmId)

    override fun currentRecord(alarmId: String): AlarmRecord? = store.getAlarm(alarmId)

    override fun hasEvent(alarmId: String, revision: Long, type: AlarmEventType): Boolean =
        store.listEvents(alarmId, 1000).any { it.revision == revision && it.type == type }

    override fun lifecycleEvents(alarmId: String, revision: Long): List<AlarmEvent> =
        store.listEvents(alarmId, 1000)
            .asSequence()
            .filter { it.revision == revision }
            .sortedBy { it.sequence }
            .toList()

    override fun schedule(desired: DesiredAlarmSnapshot): DeviceMutationResult {
        val marker = desired.metadata["daily_cycle"]?.let { encoded ->
            runCatching {
                val data = JSONObject(encoded)
                require(data.keys().asSequence().toSet() == setOf("routine_id","cycle_date","cutoff_epoch_ms"))
                ConditionalProtocol.dailyAlarmMarker(data)
            }.getOrElse {
                return DeviceMutationResult(DeviceMutationStatus.FAILED,desired.alarmId,desired.revision,"invalid_daily_cycle_alarm")
            }
        }
        return coordinator.schedule(
        ScheduleAlarmCommand(
            alarmId = desired.alarmId,
            revision = desired.revision,
            fireAtEpochMs = desired.fireAtEpochMs,
            displayTimezone = desired.displayTimezone,
            label = desired.label,
            mode = desired.mode,
            serverCommandId = "bridge:${desired.alarmId}:${desired.revision}",
            entityKind = if(desired.metadata["entity_kind"]=="event") ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER,
            durationMinutes = desired.metadata["duration_minutes"]?.toIntOrNull()?:0,
            allDay = desired.metadata["all_day"]=="true",
            notes = desired.metadata["notes"].takeUnless{desired.metadata["notes_is_null"]=="true"},
            noteTitle = desired.metadata["note_title"].takeUnless{desired.metadata["note_title_is_null"]=="true"},
            notesPreview = desired.metadata["notes_preview"] ?: "body",
            location = desired.metadata["location"]?.takeIf{it.isNotBlank()},
            priorityLevel = com.openai.alarmcompanion.core.PriorityCompatibility.fromRemote(
                desired.metadata["priority_level"]?.toIntOrNull(), desired.metadata["priority_model"]
            ),
            dailyCycle = marker
        )
        )
    }

    override fun cancel(desired: DesiredAlarmSnapshot): DeviceMutationResult = coordinator.cancel(
        CancelAlarmCommand(
            alarmId = desired.alarmId,
            revision = desired.revision,
            serverCommandId = "bridge:${desired.alarmId}:${desired.revision}:cancel"
        )
    )
}
