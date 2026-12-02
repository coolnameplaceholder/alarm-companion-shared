package com.openai.alarmcompanion

import android.app.Application
import com.google.firebase.messaging.FirebaseMessaging
import com.openai.alarmcompanion.reconcile.DeviceProtectedPushTokenStore
import com.openai.alarmcompanion.reconcile.ReconcileWorkScheduler
import com.openai.alarmcompanion.platform.AlarmOutputRecoveryWorker
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater
import com.openai.alarmcompanion.core.ExecutionHorizon
import com.openai.alarmcompanion.core.ScheduleAlarmCommand

class AlarmCompanionApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        runCatching { com.openai.alarmcompanion.platform.CapacityGuard.retireConnectivityTimer(this) }
        runCatching { com.openai.alarmcompanion.platform.CapacityGuard.channels(this) }
        runCatching { AlarmWidgetUpdater.requestUpdate(this) }

        // Fallback must remain useful even when Firebase initialization/token acquisition is unavailable.
        runCatching { ReconcileWorkScheduler.ensurePeriodic(this) }
        // Re-arm the output watchdog on every process start; it is a no-op when no alarm is active.
        runCatching { AlarmOutputRecoveryWorker.arm(this) }
        Thread({ runCatching { com.openai.alarmcompanion.reconcile.ConditionalRuntime.tick(this) } }, "context-dispatch-recovery").start()

        // One-time upgrade/backstop: retain far-future canonical rows for the UI,
        // while removing exact AlarmManager registrations until they enter the
        // bounded execution horizon. This is local-only and never invents state.
        Thread({
            runCatching{
                val now=System.currentTimeMillis();val store=ServiceLocator.store(this);val coordinator=ServiceLocator.coordinator(this)
                store.listFutureRearmCandidates(now).filter{!ExecutionHorizon.shouldArmNow(it.fireAtEpochMs,now)}.forEach{record->
                    coordinator.defer(ScheduleAlarmCommand(
                        record.alarmId, record.revision, record.fireAtEpochMs, record.displayTimezone,
                        record.label, record.mode, record.serverCommandId, record.entityKind,
                        record.durationMinutes, record.allDay, record.notes, record.location, record.priorityLevel, record.noteTitle, record.notesPreview
                    ))
                }
            }
        },"far-future-deferral").start()

        runCatching {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (task.isSuccessful) {
                    task.result?.takeIf { it.isNotBlank() }
                        ?.let { DeviceProtectedPushTokenStore(this).save(it) }
                }
            }
        }
    }
}
