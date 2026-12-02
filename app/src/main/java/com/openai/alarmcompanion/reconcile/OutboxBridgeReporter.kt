package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmEvent
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.core.AlarmStore
import com.openai.alarmcompanion.core.BridgeReporter
import com.openai.alarmcompanion.core.ReadinessSnapshot

/**
 * Converts already-durable local alarm evidence into the durable bridge outbox.
 * Local state is always committed first; report/outbox failure must never undo alarm execution.
 */
class OutboxBridgeReporter(
    private val store: AlarmStore,
    private val lifecycle: DeviceLifecycleJournal
) : BridgeReporter {
    override fun reportAlarmState(record: AlarmRecord, event: AlarmEventType, detail: String?) {
        runCatching {
            if (store.getHighestRevision(record.alarmId) != record.revision) return@runCatching
            val persistedEvent = store.listEvents(record.alarmId, 100)
                .firstOrNull { it.revision == record.revision && it.type == event }
            val persistedEventAt = persistedEvent?.atEpochMs
            val at = persistedEventAt ?: when (event) {
                AlarmEventType.FIRED -> record.firedAtEpochMs ?: record.updatedAtEpochMs
                AlarmEventType.SOUND_STARTED,
                AlarmEventType.VIBRATION_STARTED,
                AlarmEventType.OUTPUT_STARTED -> record.outputStartedAtEpochMs ?: record.updatedAtEpochMs
                AlarmEventType.DISMISSED -> record.dismissedAtEpochMs ?: record.updatedAtEpochMs
                else -> record.updatedAtEpochMs
            }
            val eventDetail = when (event) {
                AlarmEventType.ERROR -> {
                    if (record.lastErrorCode != null) {
                        buildString {
                            append(record.lastErrorCode)
                            val d = detail ?: record.lastErrorDetail
                            if (!d.isNullOrBlank()) append(": ").append(d)
                        }
                    } else {
                        detail?.takeIf { it.isNotBlank() } ?: "local_alarm_error"
                    }
                }
                else -> detail
            }
            lifecycle.reportEvent(
                if (persistedEvent != null) persistedEvent else AlarmEvent(
                    sequence = 0L,
                    alarmId = record.alarmId,
                    revision = record.revision,
                    type = event,
                    atEpochMs = at,
                    detail = eventDetail
                )
            )
        }
    }

    override fun reportReadiness(snapshot: ReadinessSnapshot) = Unit
}
