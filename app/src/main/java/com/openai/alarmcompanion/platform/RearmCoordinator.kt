package com.openai.alarmcompanion.platform

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmMutationLocks
import com.openai.alarmcompanion.core.AlarmState
import com.openai.alarmcompanion.core.LocalRecoveryEngine
import com.openai.alarmcompanion.core.RecoveryOutcome
import com.openai.alarmcompanion.core.RecoverySummary
import com.openai.alarmcompanion.reconcile.DeviceReportState

class RearmCoordinator(private val context: Context) {
    /** Boot/package lifecycle recovery, including explicit missed-while-off policy. */
    fun recover(reason: String, recoveryKey: String): RecoverySummary {
        val summary = LocalRecoveryEngine(
            store = ServiceLocator.store(context),
            scheduler = ServiceLocator.scheduler(context),
            readinessProvider = ServiceLocator.readiness(context),
            clock = com.openai.alarmcompanion.core.SystemClock()
        ).recover(recoveryKey, reason)

        // Journal the local recovery outcome before any network work. The shared lifecycle journal
        // is idempotent by alarm/revision/state and is the same path used by fire/output/dismiss.
        val lifecycle = ServiceLocator.lifecycleJournal(context)
        summary.observations.forEach { observation ->
            runCatching {
                when (observation.outcome) {
                    RecoveryOutcome.REARMED -> lifecycle.report(
                        observation.alarmId, observation.revision, DeviceReportState.ARMED, observation.observedAtEpochMs
                    )
                    RecoveryOutcome.MISSED -> lifecycle.report(
                        observation.alarmId, observation.revision, DeviceReportState.FAILED, observation.observedAtEpochMs,
                        observation.errorCode ?: LocalRecoveryEngine.MISSED_ERROR_CODE, observation.errorDetail
                    )
                }
            }
        }
        return summary
    }

    /**
     * Wall-clock correction path from Turn 8. It intentionally touches only future alarms and never
     * converts an elapsed instant into a late alarm or a boot-missed outcome.
     */
    fun rearm(reason: String) {
        val store = ServiceLocator.store(context)
        val scheduler = ServiceLocator.scheduler(context)
        val readiness = ServiceLocator.readiness(context).snapshot()
        val now = System.currentTimeMillis()
        if (!readiness.exactAlarmCapable) {
            store.listFutureRearmCandidates(now).forEach { record ->
                AlarmMutationLocks.withAlarmLock(record.alarmId) {
                    val current = store.getAlarm(record.alarmId)
                    if (current?.revision == record.revision && current.mode != com.openai.alarmcompanion.core.AlarmMode.NONE && current.state in RECOVERABLE_STATES && current.fireAtEpochMs > System.currentTimeMillis()) {
                        if (store.markErrorIfCurrent(
                            current.alarmId,
                            current.revision,
                            "rearm_exact_alarm_unavailable",
                            "$reason; ${readiness.detail}",
                            System.currentTimeMillis()
                        )) {
                            store.getAlarm(current.alarmId)?.let { updated ->
                                runCatching { ServiceLocator.bridgeReporter(context).reportAlarmState(updated, com.openai.alarmcompanion.core.AlarmEventType.ERROR, readiness.detail) }
                            }
                        }
                    }
                }
            }
            return
        }

        store.listFutureRearmCandidates(now).forEach { record ->
            AlarmMutationLocks.withAlarmLock(record.alarmId) {
                val current = store.getAlarm(record.alarmId)
                if (current == null || current.revision != record.revision || current.mode == com.openai.alarmcompanion.core.AlarmMode.NONE || current.state !in RECOVERABLE_STATES || current.fireAtEpochMs <= System.currentTimeMillis()) {
                    return@withAlarmLock
                }
                val result = scheduler.schedule(current)
                if (result.success) {
                    if (store.markRearmedIfCurrent(current.alarmId, current.revision, System.currentTimeMillis(), reason)) {
                        store.getAlarm(current.alarmId)?.let { updated ->
                            runCatching { ServiceLocator.bridgeReporter(context).reportAlarmState(updated, com.openai.alarmcompanion.core.AlarmEventType.REARMED_AFTER_BOOT, reason) }
                        }
                    }
                } else {
                    if (store.markErrorIfCurrent(
                        current.alarmId,
                        current.revision,
                        result.errorCode ?: "rearm_failed",
                        "$reason; ${result.errorDetail ?: ""}".trimEnd(),
                        System.currentTimeMillis()
                    )) {
                        store.getAlarm(current.alarmId)?.let { updated ->
                            runCatching { ServiceLocator.bridgeReporter(context).reportAlarmState(updated, com.openai.alarmcompanion.core.AlarmEventType.ERROR, result.errorDetail) }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private val RECOVERABLE_STATES = setOf(AlarmState.ARMED, AlarmState.PERSISTED, AlarmState.ERROR)
    }
}
