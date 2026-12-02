package com.openai.alarmcompanion.core

enum class ScheduledActionType { PAUSE_MEDIA }

enum class ScheduledActionState {
    PENDING,
    EXECUTING,
    EXECUTED,
    CANCELLED,
    FAILED,
    EXPIRED
}

data class DesiredScheduledAction(
    val actionId: String,
    val revision: Long,
    val type: ScheduledActionType,
    val executeAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val cancelled: Boolean
)

data class ScheduledActionRecord(
    val actionId: String,
    val revision: Long,
    val type: ScheduledActionType,
    val executeAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val state: ScheduledActionState,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val resultCode: String? = null,
    val resultDetail: String? = null,
    val reportedAtEpochMs: Long? = null
)

enum class ScheduledActionApplyOutcome { APPLIED, ALREADY_CURRENT, STALE, CONFLICT }

data class ScheduledActionApplyResult(
    val outcome: ScheduledActionApplyOutcome,
    val record: ScheduledActionRecord?
)

enum class ScheduledActionClaimOutcome { CLAIMED, NOT_DUE, TERMINAL, STALE, EXPIRED, MISSING }

data class ScheduledActionClaimResult(
    val outcome: ScheduledActionClaimOutcome,
    val record: ScheduledActionRecord? = null
)

interface ScheduledActionStore {
    fun get(actionId: String): ScheduledActionRecord?
    fun applyDesired(desired: DesiredScheduledAction, nowEpochMs: Long): ScheduledActionApplyResult
    fun claim(actionId: String, revision: Long, nowEpochMs: Long): ScheduledActionClaimResult
    fun markTerminal(
        actionId: String,
        revision: Long,
        state: ScheduledActionState,
        resultCode: String,
        resultDetail: String?,
        nowEpochMs: Long
    ): Boolean
    fun markScheduled(actionId: String, revision: Long, nowEpochMs: Long): Boolean
    fun markScheduleFailure(actionId: String, revision: Long, code: String, detail: String?, nowEpochMs: Long): Boolean
    fun markReported(actionId: String, revision: Long, state: ScheduledActionState, nowEpochMs: Long): Boolean
    fun pendingForRecovery(): List<ScheduledActionRecord>
    fun unreportedReportable(): List<ScheduledActionRecord>
    fun list(limit: Int = 100): List<ScheduledActionRecord>
}

data class ScheduledActionScheduleResult(
    val success: Boolean,
    val errorCode: String? = null,
    val errorDetail: String? = null
)

interface ScheduledActionScheduler {
    fun schedule(record: ScheduledActionRecord): ScheduledActionScheduleResult
    fun cancel(actionId: String): ScheduledActionScheduleResult
}

sealed interface MediaPauseResult {
    data class Paused(val pausedSessionCount: Int) : MediaPauseResult
    data object NoPlayingSessions : MediaPauseResult
    data object PermissionMissing : MediaPauseResult
    data class Failed(val code: String, val detail: String? = null) : MediaPauseResult
}

/** Deliberately has no play/toggle operation: callers can only request explicit pause. */
fun interface MediaPauseExecutor {
    fun pausePlayingSessions(): MediaPauseResult
}

class ScheduledActionCoordinator(
    private val store: ScheduledActionStore,
    private val scheduler: ScheduledActionScheduler,
    private val clock: Clock
) {
    fun apply(desired: DesiredScheduledAction): ScheduledActionApplyResult {
        val result = store.applyDesired(desired, clock.nowEpochMs())
        val record = result.record ?: return result
        if (result.outcome == ScheduledActionApplyOutcome.STALE || result.outcome == ScheduledActionApplyOutcome.CONFLICT) return result
        if (record.state == ScheduledActionState.CANCELLED) {
            scheduler.cancel(record.actionId)
            return result
        }
        if (record.state != ScheduledActionState.PENDING) return result
        if (result.outcome == ScheduledActionApplyOutcome.ALREADY_CURRENT && record.resultCode == "scheduled") return result
        val scheduled = scheduler.schedule(record)
        if (!scheduled.success) {
            store.markScheduleFailure(record.actionId, record.revision, scheduled.errorCode ?: "schedule_failed", scheduled.errorDetail, clock.nowEpochMs())
        } else {
            store.markScheduled(record.actionId, record.revision, clock.nowEpochMs())
        }
        return result
    }
}

class ScheduledActionDispatcher(
    private val store: ScheduledActionStore,
    private val mediaPauseExecutor: MediaPauseExecutor,
    private val clock: Clock
) {
    fun dispatch(actionId: String, revision: Long): ScheduledActionClaimResult {
        val claim = store.claim(actionId, revision, clock.nowEpochMs())
        val record = claim.record ?: return claim
        if (claim.outcome != ScheduledActionClaimOutcome.CLAIMED) return claim
        when (record.type) {
            ScheduledActionType.PAUSE_MEDIA -> when (val result = mediaPauseExecutor.pausePlayingSessions()) {
                is MediaPauseResult.Paused -> store.markTerminal(
                    actionId, revision, ScheduledActionState.EXECUTED, "paused", "paused_sessions=${result.pausedSessionCount}", clock.nowEpochMs()
                )
                MediaPauseResult.NoPlayingSessions -> store.markTerminal(
                    actionId, revision, ScheduledActionState.EXECUTED, "no_playing_sessions", null, clock.nowEpochMs()
                )
                MediaPauseResult.PermissionMissing -> store.markTerminal(
                    actionId, revision, ScheduledActionState.FAILED, "media_control_permission_missing", "Notification Listener access is required", clock.nowEpochMs()
                )
                is MediaPauseResult.Failed -> store.markTerminal(
                    actionId, revision, ScheduledActionState.FAILED, result.code, result.detail, clock.nowEpochMs()
                )
            }
        }
        return claim
    }
}
