package com.openai.alarmcompanion.core

data class RecoveryObservation(
    val alarmId: String,
    val revision: Long,
    val outcome: RecoveryOutcome,
    val observedAtEpochMs: Long,
    val errorCode: String? = null,
    val errorDetail: String? = null
)

data class RecoverySummary(
    val examined: Int,
    val rearmed: Int,
    val missed: Int,
    val skippedAlreadyRecovered: Int,
    val skippedSuperseded: Int,
    val skippedSuppressed: Int,
    val failed: Int,
    val observations: List<RecoveryObservation>
)

/**
 * Android-free lifecycle recovery core. A recovery key identifies one durable lifecycle generation
 * (for example one boot count). The key makes LOCKED_BOOT_COMPLETED + BOOT_COMPLETED idempotent while
 * allowing a later reboot or package replacement to perform a fresh recovery pass.
 */
class LocalRecoveryEngine(
    private val store: AlarmStore,
    private val scheduler: SystemAlarmScheduler,
    private val readinessProvider: AlarmReadinessProvider,
    private val clock: Clock
) {
    fun recover(recoveryKey: String, reason: String): RecoverySummary {
        require(recoveryKey.isNotBlank()) { "recoveryKey must not be blank" }
        val candidates = store.listRecoveryCandidates()
        var rearmed = 0
        var missed = 0
        var skippedRecovered = 0
        var skippedSuperseded = 0
        var skippedSuppressed = 0
        var failed = 0
        val observations = mutableListOf<RecoveryObservation>()

        for (snapshot in candidates) {
            AlarmMutationLocks.withAlarmLock(snapshot.alarmId) {
                val current = store.getAlarm(snapshot.alarmId)
                if (current == null || current.revision != snapshot.revision ||
                    current.state !in RECOVERABLE_STATES
                ) {
                    skippedSuperseded++
                    return@withAlarmLock
                }
                if (store.hasRecoveryMark(current.alarmId, current.revision, recoveryKey)) {
                    skippedRecovered++
                    return@withAlarmLock
                }

                // NONE remains a durable, visible desired item, but it must never be turned into
                // an exact alarm by boot/package recovery. Cancel any stale platform intent from
                // an older audible revision and leave the canonical local record PERSISTED.
                if (current.mode == AlarmMode.NONE) {
                    scheduler.cancel(current.alarmId)
                    skippedSuppressed++
                    return@withAlarmLock
                }

                val now = clock.nowEpochMs()
                if (current.fireAtEpochMs <= now) {
                    if (store.markMissedIfCurrent(
                            current.alarmId,
                            current.revision,
                            MISSED_ERROR_CODE,
                            "$reason; intended_fire_at=${current.fireAtEpochMs}",
                            now
                        )) {
                        if (store.recordRecoveryMarkIfCurrent(
                                current.alarmId,
                                current.revision,
                                recoveryKey,
                                RecoveryOutcome.MISSED,
                                now,
                                reason
                            )) {
                            observations += RecoveryObservation(
                                current.alarmId,
                                current.revision,
                                RecoveryOutcome.MISSED,
                                now,
                                MISSED_ERROR_CODE,
                                "$reason; intended_fire_at=${current.fireAtEpochMs}"
                            )
                            missed++
                        } else {
                            skippedSuperseded++
                        }
                    } else {
                        skippedSuperseded++
                    }
                    return@withAlarmLock
                }

                val readiness = readinessProvider.snapshot()
                if (!readiness.exactAlarmCapable) {
                    store.markErrorIfCurrent(
                        current.alarmId,
                        current.revision,
                        "rearm_exact_alarm_unavailable",
                        "$reason; ${readiness.detail ?: "exact alarm unavailable"}",
                        now
                    )
                    // Deliberately do not mark this recovery key complete: a later lifecycle signal
                    // in the same boot may succeed after settings/permission state changes.
                    failed++
                    return@withAlarmLock
                }

                val result = scheduler.schedule(current)
                if (!result.success) {
                    store.markErrorIfCurrent(
                        current.alarmId,
                        current.revision,
                        result.errorCode ?: "rearm_failed",
                        "$reason; ${result.errorDetail ?: ""}".trimEnd(),
                        clock.nowEpochMs()
                    )
                    failed++
                    return@withAlarmLock
                }

                val committedAt = clock.nowEpochMs()
                if (!store.markRearmedIfCurrent(current.alarmId, current.revision, committedAt, reason)) {
                    // A newer revision cannot enter concurrently in-process because it uses the same
                    // alarm lock. Treat failure as superseded/corrupt state and do not mark complete.
                    skippedSuperseded++
                    return@withAlarmLock
                }
                if (!store.recordRecoveryMarkIfCurrent(
                        current.alarmId,
                        current.revision,
                        recoveryKey,
                        RecoveryOutcome.REARMED,
                        committedAt,
                        reason
                    )) {
                    skippedSuperseded++
                    return@withAlarmLock
                }
                observations += RecoveryObservation(
                    current.alarmId,
                    current.revision,
                    RecoveryOutcome.REARMED,
                    committedAt
                )
                rearmed++
            }
        }

        return RecoverySummary(
            examined = candidates.size,
            rearmed = rearmed,
            missed = missed,
            skippedAlreadyRecovered = skippedRecovered,
            skippedSuperseded = skippedSuperseded,
            skippedSuppressed = skippedSuppressed,
            failed = failed,
            observations = observations.toList()
        )
    }

    companion object {
        const val MISSED_ERROR_CODE = "missed_during_device_unavailable"
        private val RECOVERABLE_STATES = setOf(AlarmState.ARMED, AlarmState.PERSISTED, AlarmState.ERROR)
    }
}
