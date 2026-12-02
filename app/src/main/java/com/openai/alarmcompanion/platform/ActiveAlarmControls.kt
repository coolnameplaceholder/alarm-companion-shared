package com.openai.alarmcompanion.platform

import android.content.Context
import android.content.Intent
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmRecord

/** A view of service-owned output, not another alarm authority. SQLite survives process death. */
object ActiveAlarmControls {
    const val ACTION_CHANGED = "com.openai.alarmcompanion.action.ACTIVE_OUTPUT_CHANGED"
    @Volatile private var owned: List<AlarmRecord> = emptyList()
    @Volatile var dismissalPending: Boolean = false
        private set

    internal fun publish(context: Context, records: Collection<AlarmRecord>, pending: Boolean = false) {
        owned = records.toList()
        dismissalPending = pending
        runCatching { context.sendBroadcast(Intent(ACTION_CHANGED).setPackage(context.packageName)) }
    }

    fun current(context: Context): List<AlarmRecord> {
        val durable = runCatching { ServiceLocator.store(context).listActiveOutputCandidates() }.getOrDefault(emptyList())
        return (owned + durable).distinctBy { it.alarmId to it.revision }
            .sortedBy { it.firedAtEpochMs ?: it.fireAtEpochMs }
    }

    fun find(context: Context, id: String, revision: Long): AlarmRecord? =
        current(context).firstOrNull { it.alarmId == id && it.revision == revision }
}
