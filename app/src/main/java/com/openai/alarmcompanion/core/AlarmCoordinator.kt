package com.openai.alarmcompanion.core

class AlarmCoordinator(
    private val store: AlarmStore,
    private val scheduler: SystemAlarmScheduler,
    private val readinessProvider: AlarmReadinessProvider,
    private val clock: Clock,
    private val reporter: BridgeReporter = NoopBridgeReporter
) {
    fun schedule(command: ScheduleAlarmCommand): DeviceMutationResult =
        AlarmMutationLocks.withAlarmLock(command.alarmId) { scheduleLocked(command) }

    /** Persist canonical far-future state without registering an exact alarm decades early. */
    fun defer(command:ScheduleAlarmCommand):DeviceMutationResult=AlarmMutationLocks.withAlarmLock(command.alarmId){
        val now=clock.nowEpochMs();val validation=command.validate(now);if(validation!=null)return@withAlarmLock DeviceMutationResult(DeviceMutationStatus.FAILED,command.alarmId,command.revision,validation)
        val persisted=store.persistSchedule(command,now)
        when(persisted.outcome){
            SchedulePersistOutcome.STALE->return@withAlarmLock DeviceMutationResult(DeviceMutationStatus.STALE_IGNORED,command.alarmId,command.revision,"stale_revision")
            SchedulePersistOutcome.CONFLICT->return@withAlarmLock DeviceMutationResult(DeviceMutationStatus.CONFLICT,command.alarmId,command.revision,"same_revision_payload_conflict")
            SchedulePersistOutcome.TERMINAL_DUPLICATE->return@withAlarmLock DeviceMutationResult(DeviceMutationStatus.TERMINAL_DUPLICATE,command.alarmId,command.revision)
            else->Unit
        }
        val canceled=scheduler.cancel(command.alarmId)
        if(!canceled.success)return@withAlarmLock DeviceMutationResult(DeviceMutationStatus.FAILED,command.alarmId,command.revision,canceled.errorCode?:"deferred_cancel_failed",canceled.errorDetail)
        if(!store.markDeferredIfCurrent(command.alarmId,command.revision,clock.nowEpochMs(),"outside_30_day_execution_horizon"))return@withAlarmLock DeviceMutationResult(DeviceMutationStatus.FAILED,command.alarmId,command.revision,"deferred_commit_failed")
        store.getAlarm(command.alarmId)?.let{safeReportAlarmState(it,AlarmEventType.PERSISTED,"outside_30_day_execution_horizon")}
        DeviceMutationResult(DeviceMutationStatus.DEFERRED,command.alarmId,command.revision)
    }

    private fun scheduleLocked(command: ScheduleAlarmCommand): DeviceMutationResult {
        val now = clock.nowEpochMs()
        val validationError = command.validate(now)
        if (validationError != null) {
            return DeviceMutationResult(DeviceMutationStatus.FAILED, command.alarmId, command.revision, validationError)
        }

        val persisted = store.persistSchedule(command, now)
        when (persisted.outcome) {
            SchedulePersistOutcome.STALE -> return DeviceMutationResult(
                DeviceMutationStatus.STALE_IGNORED, command.alarmId, command.revision,
                "stale_revision", "Current revision is ${persisted.currentRevision}"
            )
            SchedulePersistOutcome.CONFLICT -> return DeviceMutationResult(
                DeviceMutationStatus.CONFLICT, command.alarmId, command.revision, "same_revision_payload_conflict"
            )
            SchedulePersistOutcome.ALREADY_ARMED -> {
                store.getAlarm(command.alarmId)?.let { safeReportAlarmState(it, AlarmEventType.ARMED) }
                return DeviceMutationResult(DeviceMutationStatus.ALREADY_ARMED, command.alarmId, command.revision)
            }
            SchedulePersistOutcome.TERMINAL_DUPLICATE -> return DeviceMutationResult(
                DeviceMutationStatus.TERMINAL_DUPLICATE, command.alarmId, command.revision
            )
            SchedulePersistOutcome.NEW,
            SchedulePersistOutcome.RETRY -> Unit
        }

        val record = store.getAlarm(command.alarmId)
            ?: return DeviceMutationResult(
                DeviceMutationStatus.FAILED, command.alarmId, command.revision, "persisted_record_missing"
            )

        if (record.revision != command.revision) {
            return DeviceMutationResult(
                DeviceMutationStatus.STALE_IGNORED, command.alarmId, command.revision,
                "revision_superseded_before_schedule"
            )
        }

        // RECEIVED_BY_DEVICE means the exact desired revision is durably local, not that AlarmManager is armed.
        safeReportAlarmState(
            record,
            if (persisted.outcome == SchedulePersistOutcome.RETRY) AlarmEventType.PERSISTED_RETRY else AlarmEventType.PERSISTED
        )

        if (record.mode == AlarmMode.NONE) {
            // NONE is a canonical visible schedule item, not a cancellation and not a
            // silent lifecycle alarm. A stale older PendingIntent is harmless because
            // revision checks suppress it, but cancel it eagerly to avoid needless wakeup.
            val canceled = scheduler.cancel(command.alarmId)
            if (!canceled.success) {
                store.recordEventIfCurrent(
                    command.alarmId, command.revision, AlarmEventType.STALE_FIRE_SUPPRESSED,
                    clock.nowEpochMs(), "alert_policy_none; stale platform cancel failed: ${canceled.errorCode ?: "unknown"}"
                )
            }
            return DeviceMutationResult(DeviceMutationStatus.SUPPRESSED, command.alarmId, command.revision)
        }

        val readiness = readinessProvider.snapshot()
        runCatching { reporter.reportReadiness(readiness) }
        if (!readiness.exactAlarmCapable) {
            store.markErrorIfCurrent(
                command.alarmId, command.revision, "exact_alarm_unavailable", readiness.detail, clock.nowEpochMs()
            )
            reportCurrent(command.alarmId, AlarmEventType.ERROR, readiness.detail)
            return DeviceMutationResult(
                DeviceMutationStatus.FAILED, command.alarmId, command.revision,
                "exact_alarm_unavailable", readiness.detail
            )
        }

        val scheduled = scheduler.schedule(record)
        if (!scheduled.success) {
            val code = scheduled.errorCode ?: "scheduler_failed"
            store.markErrorIfCurrent(command.alarmId, command.revision, code, scheduled.errorDetail, clock.nowEpochMs())
            reportCurrent(command.alarmId, AlarmEventType.ERROR, scheduled.errorDetail)
            return DeviceMutationResult(DeviceMutationStatus.FAILED, command.alarmId, command.revision, code, scheduled.errorDetail)
        }

        if (!store.markArmed(command.alarmId, command.revision, clock.nowEpochMs())) {
            scheduler.cancel(command.alarmId)
            val detail = "System alarm was canceled because the ARMED state could not be committed."
            store.markErrorIfCurrent(command.alarmId, command.revision, "arm_commit_failed", detail, clock.nowEpochMs())
            reportCurrent(command.alarmId, AlarmEventType.ERROR, detail)
            return DeviceMutationResult(
                DeviceMutationStatus.FAILED, command.alarmId, command.revision, "arm_commit_failed", detail
            )
        }

        reportCurrent(command.alarmId, AlarmEventType.ARMED)
        return DeviceMutationResult(DeviceMutationStatus.ARMED, command.alarmId, command.revision)
    }

    fun cancel(command: CancelAlarmCommand): DeviceMutationResult =
        AlarmMutationLocks.withAlarmLock(command.alarmId) { cancelLocked(command) }

    private fun cancelLocked(command: CancelAlarmCommand): DeviceMutationResult {
        if (command.alarmId.isBlank() || command.revision <= 0) {
            return DeviceMutationResult(DeviceMutationStatus.FAILED, command.alarmId, command.revision, "invalid_cancel_command")
        }
        val persisted = store.persistCancel(command, clock.nowEpochMs())
        when (persisted.outcome) {
            CancelPersistOutcome.STALE -> return DeviceMutationResult(
                DeviceMutationStatus.STALE_IGNORED, command.alarmId, command.revision,
                "stale_revision", "Current revision is ${persisted.currentRevision}"
            )
            CancelPersistOutcome.CONFLICT -> return DeviceMutationResult(
                DeviceMutationStatus.CONFLICT, command.alarmId, command.revision, "same_revision_cancel_conflict"
            )
            CancelPersistOutcome.ALREADY_CANCELED -> {
                val confirmed = store.listEvents(command.alarmId, 1000).any {
                    it.revision == command.revision && it.type == AlarmEventType.CANCELED
                }
                if (confirmed) {
                    store.getAlarm(command.alarmId)?.let { safeReportAlarmState(it, AlarmEventType.CANCELED) }
                    return DeviceMutationResult(DeviceMutationStatus.ALREADY_CANCELED, command.alarmId, command.revision)
                }
                // State CANCELED suppresses stale fire locally, but platform cancellation was not yet confirmed.
                // Retry AlarmManager.cancel() idempotently for this same revision.
            }
            CancelPersistOutcome.APPLIED -> Unit
        }

        store.getAlarm(command.alarmId)?.let { safeReportAlarmState(it, AlarmEventType.PERSISTED, "cancel_received") }
        val canceled = scheduler.cancel(command.alarmId)
        if (!canceled.success) {
            val code = canceled.errorCode ?: "cancel_failed"
            // Local CANCELED state intentionally suppresses any stale PendingIntent if platform cancellation fails.
            // Report FAILED so the bridge never mistakes local persistence for confirmed AlarmManager cancellation.
            store.getAlarm(command.alarmId)?.let {
                safeReportAlarmState(it, AlarmEventType.ERROR, "$code${canceled.errorDetail?.let { d -> ": $d" } ?: ""}")
            }
            return DeviceMutationResult(DeviceMutationStatus.FAILED, command.alarmId, command.revision, code, canceled.errorDetail)
        }
        store.recordEventIfCurrent(command.alarmId, command.revision, AlarmEventType.CANCELED, clock.nowEpochMs(), "alarm_manager_cancel_confirmed")
        store.getAlarm(command.alarmId)?.let { safeReportAlarmState(it, AlarmEventType.CANCELED) }
        return DeviceMutationResult(DeviceMutationStatus.CANCELED, command.alarmId, command.revision)
    }

    private fun reportCurrent(alarmId: String, event: AlarmEventType, detail: String? = null) {
        store.getAlarm(alarmId)?.let { safeReportAlarmState(it, event, detail) }
    }

    /** Reporting is best-effort; local alarm state and AlarmManager operations are authoritative. */
    private fun safeReportAlarmState(record: AlarmRecord, event: AlarmEventType, detail: String? = null) {
        runCatching { reporter.reportAlarmState(record, event, detail) }
    }
}
