package com.openai.alarmcompanion.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmMutationLocks
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.FireDecision
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater
import java.util.concurrent.Executors

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_RECOVER_OUTPUT) {
            recoverOutput(context)
            return
        }
        if (intent.action != ACTION_FIRE) return
        val alarmId = intent.getStringExtra(AlarmIntentFactory.EXTRA_ALARM_ID) ?: return
        val revision = intent.getLongExtra(AlarmIntentFactory.EXTRA_REVISION, -1L)
        if (revision <= 0) return

        val pending = goAsync()
        EXECUTOR.execute {
            try {
                AlarmMutationLocks.withAlarmLock(alarmId) {
                    val store = ServiceLocator.store(context)
                    when (store.markFiredIfCurrent(alarmId, revision, System.currentTimeMillis())) {
                        FireDecision.ALLOW -> {
                            // Persist a process-independent recovery job before crossing the service boundary.
                            // If the process dies on the next instruction, WorkManager will retry from SQLite.
                            runCatching { AlarmOutputRecoveryWorker.arm(context) }
                            runCatching { AlarmOutputRecoveryAlarm.arm(context) }
                            // FIRED is committed in the local ledger first. Then synchronously attempt to
                            // journal the bridge observation before starting any sound/vibration output.
                            // Outbox failure may not suppress the actual alarm; reconciliation can backfill
                            // from the durable local FIRED event after process/network recovery.
                            store.getAlarm(alarmId)?.let { record ->
                                runCatching { ServiceLocator.bridgeReporter(context).reportAlarmState(record, AlarmEventType.FIRED) }
                            }
                            runCatching { AlarmService.startAlarm(context, alarmId, revision) }
                            runCatching { AlarmWidgetUpdater.requestUpdate(context) }
                        }
                        else -> Unit
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun recoverOutput(context: Context) {
        val pending = goAsync()
        EXECUTOR.execute {
            try {
                val active = runCatching { ServiceLocator.store(context).listActiveOutputCandidates() }.getOrDefault(emptyList())
                active.forEach { record ->
                    runCatching { AlarmService.startAlarm(context, record.alarmId, record.revision) }
                }
                if (active.isNotEmpty()) runCatching { AlarmOutputRecoveryAlarm.arm(context, continuation = true) }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_FIRE = "com.openai.alarmcompanion.action.FIRE"
        const val ACTION_RECOVER_OUTPUT = "com.openai.alarmcompanion.action.RECOVER_OUTPUT"
        private val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
