package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmState
import com.openai.alarmcompanion.core.Clock
import com.openai.alarmcompanion.core.DeviceMutationResult
import com.openai.alarmcompanion.core.DeviceMutationStatus
import com.openai.alarmcompanion.time.AlarmTimeException
import com.openai.alarmcompanion.time.OneTimeAlarmTime
import java.util.UUID

class AlarmReconciler(
    private val transport: BridgeTransport,
    private val local: LocalAlarmGateway,
    private val outbox: DeviceReportOutbox,
    private val clock: Clock,
    private val acknowledgementIds: AcknowledgementIdSource = UuidAcknowledgementIdSource,
    private val healthProvider: DeviceHealthProvider? = null,
    private val reportAdmission: (DeviceReportEnvelope) -> Boolean = { true }
) {
    private val lifecycleJournal = DeviceLifecycleJournal(outbox, acknowledgementIds)
    fun reconcileOnce(): ReconcileSummary {
        val firstFlush = flushPendingReports()
        var delivered = firstFlush.delivered
        var transientReportFailures = firstFlush.transientFailures
        val desired = try {
            transport.fetchDesired()
        } catch (e: BridgeTransportException) {
            return summaryWithPendingState(
                fetchedDesiredCount = 0,
                appliedCount = 0,
                staleDesiredCount = 0,
                alreadyConvergedCount = 0,
                reportsDelivered = delivered,
                fetchError = "${e.code}:${e.message ?: "bridge fetch failed"}",
                transientReportFailures = transientReportFailures,
                healthUploadError = publishHealth()
            )
        }

        val malformed = desired.firstNotNullOfOrNull { invalidDesired(it) }
            ?: if (desired.groupingBy { it.alarmId }.eachCount().any { it.value > 1 }) "duplicate_alarm_id" else null
        if (malformed != null) {
            return summaryWithPendingState(
                fetchedDesiredCount = desired.size,
                appliedCount = 0,
                staleDesiredCount = 0,
                alreadyConvergedCount = 0,
                reportsDelivered = delivered,
                fetchError = "malformed_desired_state:$malformed",
                transientReportFailures = transientReportFailures,
                healthUploadError = publishHealth()
            )
        }

        var applied = 0
        var stale = 0
        var converged = 0
        var expiredUnarmed = 0

        desired.forEach { item ->
            backfillLocalLifecycle(item)
            val highest = local.highestRevision(item.alarmId)
            when {
                highest != null && highest > item.revision -> stale++
                highest == item.revision -> {
                    when (reconcileCurrentRevision(item)) {
                        CurrentRevisionAction.CONVERGED -> converged++
                        CurrentRevisionAction.APPLIED -> applied++
                        CurrentRevisionAction.STALE -> stale++
                        CurrentRevisionAction.EXPIRED_UNARMED -> expiredUnarmed++
                    }
                }
                !item.canceled && fireTimeElapsed(item) -> {
                    queueReportIfAbsent(
                        item,
                        DeviceReportState.FAILED,
                        "fire_time_elapsed_before_arm",
                        "Desired fire time passed before this device durably reached ARMED."
                    )
                    expiredUnarmed++
                }
                else -> {
                    val result = applyDesired(item)
                    if (result.status == DeviceMutationStatus.STALE_IGNORED) stale++ else applied++
                    queueMutationReport(item, result)
                }
            }
        }

        val secondFlush = flushPendingReports()
        delivered += secondFlush.delivered
        transientReportFailures += secondFlush.transientFailures
        return summaryWithPendingState(
            fetchedDesiredCount = desired.size,
            appliedCount = applied,
            staleDesiredCount = stale,
            alreadyConvergedCount = converged,
            reportsDelivered = delivered,
            expiredUnarmedCount = expiredUnarmed,
            transientReportFailures = transientReportFailures,
            healthUploadError = publishHealth()
        )
    }

    private fun reconcileCurrentRevision(item: DesiredAlarmSnapshot): CurrentRevisionAction {
        val record = local.currentRecord(item.alarmId)
        if (item.canceled) {
            if (local.hasEvent(item.alarmId, item.revision, AlarmEventType.CANCELED)) {
                queueReportIfAbsent(item, DeviceReportState.CANCELLED)
                return CurrentRevisionAction.CONVERGED
            }
            if (record?.state == AlarmState.ERROR) {
                queueReportIfAbsent(item, DeviceReportState.FAILED, record.lastErrorCode ?: "cancel_failed", record.lastErrorDetail)
                return CurrentRevisionAction.CONVERGED
            }
            if (record?.state == AlarmState.CANCELED) {
                val result = local.cancel(item)
                queueMutationReport(item, result)
                return if (result.status == DeviceMutationStatus.STALE_IGNORED) CurrentRevisionAction.STALE else CurrentRevisionAction.APPLIED
            }
            // Same-revision schedule<->cancel changes are forbidden by the bridge revision model.
            queueReportIfAbsent(item, DeviceReportState.FAILED, "same_revision_desired_conflict", "Local state does not match a cancellation for this revision")
            return CurrentRevisionAction.CONVERGED
        }

        return when (record?.state) {
            AlarmState.ARMED,
            AlarmState.FIRED,
            AlarmState.OUTPUT_STARTED,
            AlarmState.DISMISSED -> {
                // Later lifecycle states necessarily imply this revision had been armed; do not register again.
                queueReportIfAbsent(item, DeviceReportState.ARMED)
                CurrentRevisionAction.CONVERGED
            }
            AlarmState.ERROR -> {
                queueReportIfAbsent(item, DeviceReportState.FAILED, record.lastErrorCode ?: "local_alarm_error", record.lastErrorDetail)
                CurrentRevisionAction.CONVERGED
            }
            AlarmState.PERSISTED,
            AlarmState.DEFERRED,
            AlarmState.RECEIVED,
            AlarmState.VALIDATED -> {
                if (item.mode == com.openai.alarmcompanion.core.AlarmMode.NONE && record.mode == item.mode) {
                    return CurrentRevisionAction.CONVERGED
                }
                if (fireTimeElapsed(item)) {
                    queueReportIfAbsent(
                        item,
                        DeviceReportState.FAILED,
                        "fire_time_elapsed_before_arm",
                        "Desired fire time passed before this device durably reached ARMED."
                    )
                    CurrentRevisionAction.EXPIRED_UNARMED
                } else {
                    // Resume an interrupted same-revision local commit; AlarmCoordinator's retry path is idempotent.
                    val result = local.schedule(item)
                    queueMutationReport(item, result)
                    if (result.status == DeviceMutationStatus.STALE_IGNORED) CurrentRevisionAction.STALE else CurrentRevisionAction.APPLIED
                }
            }
            AlarmState.CANCELED -> {
                queueReportIfAbsent(item, DeviceReportState.FAILED, "same_revision_desired_conflict", "Local revision is canceled while bridge desires a schedule")
                CurrentRevisionAction.CONVERGED
            }
            null -> {
                if (fireTimeElapsed(item)) {
                    queueReportIfAbsent(
                        item,
                        DeviceReportState.FAILED,
                        "fire_time_elapsed_before_arm",
                        "Desired fire time passed before this device durably reached ARMED."
                    )
                    CurrentRevisionAction.EXPIRED_UNARMED
                } else {
                    queueReportIfAbsent(item, DeviceReportState.FAILED, "local_revision_state_missing", "Highest local revision exists but alarm record is missing")
                    CurrentRevisionAction.CONVERGED
                }
            }
        }
    }

    private fun applyDesired(item: DesiredAlarmSnapshot): DeviceMutationResult =
        if (item.canceled) local.cancel(item) else local.schedule(item)

    private fun queueMutationReport(item: DesiredAlarmSnapshot, result: DeviceMutationResult) {
        when (result.status) {
            DeviceMutationStatus.ARMED,
            DeviceMutationStatus.ALREADY_ARMED -> queueReportIfAbsent(item, DeviceReportState.ARMED)

            DeviceMutationStatus.CANCELED,
            DeviceMutationStatus.ALREADY_CANCELED -> queueReportIfAbsent(item, DeviceReportState.CANCELLED)

            DeviceMutationStatus.SUPPRESSED -> queueReportIfAbsent(item, DeviceReportState.RECEIVED_BY_DEVICE)
            DeviceMutationStatus.DEFERRED -> queueReportIfAbsent(item, DeviceReportState.RECEIVED_BY_DEVICE)

            DeviceMutationStatus.FAILED,
            DeviceMutationStatus.CONFLICT -> queueReportIfAbsent(
                item,
                DeviceReportState.FAILED,
                result.errorCode ?: "local_mutation_failed",
                result.errorDetail
            )

            DeviceMutationStatus.TERMINAL_DUPLICATE -> {
                val record = local.currentRecord(item.alarmId)
                if (!item.canceled && record?.state in setOf(AlarmState.FIRED, AlarmState.OUTPUT_STARTED, AlarmState.DISMISSED)) {
                    queueReportIfAbsent(item, DeviceReportState.ARMED)
                } else {
                    queueReportIfAbsent(item, DeviceReportState.FAILED, "terminal_duplicate", "Local revision is already terminal")
                }
            }

            DeviceMutationStatus.STALE_IGNORED -> Unit
        }
    }

    private fun queueReportIfAbsent(
        item: DesiredAlarmSnapshot,
        state: DeviceReportState,
        errorCode: String? = null,
        errorDetail: String? = null
    ) {
        runCatching {
            lifecycleJournal.report(
                alarmId = item.alarmId,
                revision = item.revision,
                state = state,
                observedAtEpochMs = clock.nowEpochMs(),
                errorCode = errorCode,
                errorDetail = errorDetail
            )
        }
    }

    private fun backfillLocalLifecycle(item: DesiredAlarmSnapshot) {
        local.lifecycleEvents(item.alarmId, item.revision).forEach { event ->
            runCatching { lifecycleJournal.reportEvent(event) }
        }
    }

    private fun publishHealth(): String? {
        val provider = healthProvider ?: return null
        return try {
            transport.uploadHealth(provider.snapshot())
            null
        } catch (e: BridgeTransportException) {
            "${e.code}:${e.message ?: "device health upload failed"}"
        } catch (e: RuntimeException) {
            "health_snapshot_failed:${e.message ?: e::class.java.simpleName}"
        }
    }

    private fun flushPendingReports(): FlushResult {
        var delivered = 0
        var transientFailures = 0
        for (pending in pendingReports()) {
            if (!pending.retryable) continue
            // Causal prerequisites retain observations without recording an HTTP failure.
            if (!runCatching { reportAdmission(pending.report) }.getOrDefault(false)) continue
            val now = clock.nowEpochMs()
            val retryAt = TransportRetryPolicy.retryAt(pending.lastAttemptAtEpochMs, pending.attemptCount)
            if (retryAt != null && now < retryAt) continue

            if (runCatching { outbox.markAttempt(pending.report.acknowledgementId, now) }.isFailure) continue
            try {
                transport.uploadReport(pending.report)
                runCatching { outbox.markDelivered(pending.report.acknowledgementId, clock.nowEpochMs()) }
                delivered++
            } catch (e: BridgeTransportException) {
                val failureClass = TransportRetryPolicy.classify(e.code)
                val retryable = failureClass == TransportFailureClass.TRANSIENT
                runCatching {
                    outbox.markFailure(
                        pending.report.acknowledgementId,
                        clock.nowEpochMs(),
                        e.code,
                        e.message,
                        retryable
                    )
                }
                if (retryable) transientFailures++
            }
        }
        return FlushResult(delivered, transientFailures)
    }

    private fun summaryWithPendingState(
        fetchedDesiredCount: Int,
        appliedCount: Int,
        staleDesiredCount: Int,
        alreadyConvergedCount: Int,
        reportsDelivered: Int,
        fetchError: String? = null,
        expiredUnarmedCount: Int = 0,
        transientReportFailures: Int = 0,
        healthUploadError: String? = null
    ): ReconcileSummary {
        val pending = pendingReports()
        val now = clock.nowEpochMs()
        val retryablePending = pending.filter { it.retryable }
        val retryTimes = retryablePending.mapNotNull { TransportRetryPolicy.retryAt(it.lastAttemptAtEpochMs, it.attemptCount) }
        return ReconcileSummary(
            fetchedDesiredCount = fetchedDesiredCount,
            appliedCount = appliedCount,
            staleDesiredCount = staleDesiredCount,
            alreadyConvergedCount = alreadyConvergedCount,
            reportsDelivered = reportsDelivered,
            reportsPending = pending.size,
            fetchError = fetchError,
            expiredUnarmedCount = expiredUnarmedCount,
            transientReportFailureCount = transientReportFailures,
            permanentReportFailureCount = pending.count { !it.retryable },
            reportRetryDeferredCount = retryablePending.count {
                val retryAt = TransportRetryPolicy.retryAt(it.lastAttemptAtEpochMs, it.attemptCount)
                retryAt != null && retryAt > now
            },
            nextReportRetryAtEpochMs = retryTimes.filter { it > now }.minOrNull(),
            healthUploadError = healthUploadError
        )
    }

    private fun fireTimeElapsed(item: DesiredAlarmSnapshot): Boolean = item.fireAtEpochMs <= clock.nowEpochMs()

    private fun pendingReports(): List<PendingDeviceReport> = runCatching { outbox.pending() }.getOrDefault(emptyList())

    private fun invalidDesired(item: DesiredAlarmSnapshot): String? {
        try { UUID.fromString(item.alarmId) } catch (_: IllegalArgumentException) { return "invalid_alarm_id" }
        if (item.revision <= 0) return "invalid_revision"
        if (item.fireAtEpochMs <= 0) return "invalid_fire_time"
        if (item.label.isBlank() || item.label.length > 200) return "invalid_label"
        if (item.metadata.size > 32 || item.metadata.any { it.key.isBlank() || it.key.length > 100 || it.value.length > 1000 }) {
            return "invalid_metadata"
        }
        try { OneTimeAlarmTime.requireDisplayTimezone(item.displayTimezone) } catch (_: AlarmTimeException) { return "invalid_display_timezone" }
        return null
    }

    private data class FlushResult(val delivered: Int, val transientFailures: Int)
    private enum class CurrentRevisionAction { CONVERGED, APPLIED, STALE, EXPIRED_UNARMED }
}
