package com.openai.alarmcompanion.core

data class FireTransitionPolicyResult(
    val decision: FireDecision,
    val inferArmedFromDelivery: Boolean = false
)

/** Pure decision policy for an AlarmManager fire callback. */
object AlarmFirePolicy {
    fun evaluate(currentRevision: Long?, deliveredRevision: Long, state: AlarmState?, mode:AlarmMode?=null): FireTransitionPolicyResult {
        if (currentRevision == null || state == null) return FireTransitionPolicyResult(FireDecision.MISSING)
        if (currentRevision != deliveredRevision) return FireTransitionPolicyResult(FireDecision.REJECT_STALE)
        // A platform PendingIntent from an older audible revision can race a canonical switch to
        // NONE. Revision equality alone is therefore insufficient: presentation policy is part of
        // the durable local record and must suppress delivery before FIRED is committed.
        if(mode==AlarmMode.NONE)return FireTransitionPolicyResult(FireDecision.REJECT_STATE)
        return when (state) {
            AlarmState.ARMED -> FireTransitionPolicyResult(FireDecision.ALLOW)
            AlarmState.PERSISTED -> FireTransitionPolicyResult(
                FireDecision.ALLOW,
                inferArmedFromDelivery = true
            )
            AlarmState.DEFERRED -> FireTransitionPolicyResult(FireDecision.REJECT_STATE)
            else -> FireTransitionPolicyResult(FireDecision.REJECT_STATE)
        }
    }
}
