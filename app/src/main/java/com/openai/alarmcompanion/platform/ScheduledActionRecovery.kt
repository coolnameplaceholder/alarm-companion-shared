package com.openai.alarmcompanion.platform

import android.content.Context
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.ScheduledActionState

class ScheduledActionRecovery(private val context: Context) {
    fun recover() {
        val now = System.currentTimeMillis()
        val store = ServiceLocator.scheduledActionStore(context)
        val scheduler = ServiceLocator.scheduledActionScheduler(context)
        store.pendingForRecovery().forEach { record ->
            when {
                now > record.expiresAtEpochMs -> {
                    // Claiming past expiry durably records EXPIRED without invoking the executor.
                    ServiceLocator.scheduledActionDispatcher(context).dispatch(record.actionId, record.revision)
                }
                record.state in setOf(ScheduledActionState.PENDING, ScheduledActionState.EXECUTING) -> scheduler.schedule(record)
            }
        }
    }
}
