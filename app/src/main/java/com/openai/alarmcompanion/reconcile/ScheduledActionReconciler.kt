package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.*
import java.util.UUID

data class ScheduledActionReport(
    val acknowledgementId: String,
    val actionId: String,
    val revision: Long,
    val state: ScheduledActionState,
    val observedAtEpochMs: Long,
    val resultCode: String?,
    val resultDetail: String?
)

data class ScheduledActionReconcileSummary(
    val fetched: Int,
    val applied: Int,
    val stale: Int,
    val conflicts: Int,
    val reportsUploaded: Int,
    val error: String? = null
)

class ScheduledActionReconciler(
    private val transport: BridgeTransport,
    private val store: ScheduledActionStore,
    private val coordinator: ScheduledActionCoordinator,
    private val clock: Clock
) {
    fun reconcileOnce(): ScheduledActionReconcileSummary {
        val desired = try { transport.fetchScheduledActions() }
        catch (e: BridgeTransportException) { return ScheduledActionReconcileSummary(0, 0, 0, 0, 0, "${e.code}:${e.message}") }
        if (desired.any { invalid(it) }) return ScheduledActionReconcileSummary(desired.size, 0, 0, desired.size, 0, "malformed_scheduled_action")
        var applied = 0; var stale = 0; var conflicts = 0
        desired.forEach {
            when (coordinator.apply(it).outcome) {
                ScheduledActionApplyOutcome.APPLIED -> applied++
                ScheduledActionApplyOutcome.STALE -> stale++
                ScheduledActionApplyOutcome.CONFLICT -> conflicts++
                ScheduledActionApplyOutcome.ALREADY_CURRENT -> Unit
            }
        }
        var uploaded = 0
        store.unreportedReportable().forEach { record ->
            try {
                transport.uploadScheduledActionReport(
                    ScheduledActionReport(
                        UUID.nameUUIDFromBytes("scheduled-action-report:${record.actionId}:${record.revision}:${record.state}".toByteArray()).toString(),
                        record.actionId, record.revision, record.state,
                        record.updatedAtEpochMs, record.resultCode, record.resultDetail
                    )
                )
                if (store.markReported(record.actionId, record.revision, record.state, clock.nowEpochMs())) uploaded++
            } catch (_: BridgeTransportException) { /* durable row remains pending for next pass */ }
        }
        return ScheduledActionReconcileSummary(desired.size, applied, stale, conflicts, uploaded)
    }

    private fun invalid(item: DesiredScheduledAction): Boolean = runCatching {
        UUID.fromString(item.actionId)
        require(item.revision > 0)
        require(item.executeAtEpochMs > 0)
        require(item.expiresAtEpochMs > item.executeAtEpochMs)
    }.isFailure
}
