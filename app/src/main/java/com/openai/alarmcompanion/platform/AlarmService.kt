package com.openai.alarmcompanion.platform

import android.app.Service
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmState
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.core.AlarmMutationLocks
import com.openai.alarmcompanion.core.SnoozeEngine
import com.openai.alarmcompanion.core.SystemClock
import com.openai.alarmcompanion.widget.AlarmWidgetUpdater

class AlarmService : Service() {
    private lateinit var output: AlarmOutputDriver
    private lateinit var notifications: NotificationFactory
    private var wakeLock: PowerManager.WakeLock? = null
    private val active = linkedMapOf<String, AlarmRecord>()
    private val handler = Handler(Looper.getMainLooper())
    private val pendingDismissals = linkedMapOf<Pair<String, Long>, AlarmRecord>()
    private val retryDismissals = Runnable { retryPendingDismissals() }

    private val safetyStop = Runnable {
        active.values.forEach { record ->
            runCatching { ServiceLocator.store(this).recordEventIfCurrent(
                record.alarmId, record.revision, AlarmEventType.SAFETY_TIMEOUT,
                System.currentTimeMillis(), "output stopped after ${SAFETY_TIMEOUT_MS}ms"
            ) }
        }
        handleStopAll(includeDurable = false)
    }

    override fun onCreate() {
        super.onCreate()
        output = outputFactory(this)
        notifications = NotificationFactory(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        if (intent.action == ACTION_STOP_ALL) return handleStopAll()
        val alarmId = intent.getStringExtra(AlarmIntentFactory.EXTRA_ALARM_ID) ?: return START_NOT_STICKY
        val revision = intent.getLongExtra(AlarmIntentFactory.EXTRA_REVISION, -1L)
        if (revision <= 0) return START_NOT_STICKY

        return when (intent.action) {
            ACTION_START -> handleStart(alarmId, revision)
            ACTION_RESTORE_NOTIFICATION -> restoreNotification(alarmId, revision)
            ACTION_DISMISS -> handleDismiss(alarmId, revision)
            ACTION_SNOOZE -> handleSnooze(alarmId, revision, intent.getIntExtra(EXTRA_SNOOZE_MINUTES, -1))
            ACTION_RESCHEDULE_COMPLETE -> handleRescheduleComplete(alarmId, revision, intent.getLongExtra(EXTRA_NEW_REVISION, -1L))
            else -> START_NOT_STICKY
        }
    }

    private fun handleStart(alarmId: String, revision: Long): Int {
        if (pendingDismissals.containsKey(alarmId to revision)) {
            retryPendingDismissals()
            return START_NOT_STICKY
        }
        val store = try { ServiceLocator.store(this) } catch (_: Exception) {
            runCatching { AlarmOutputRecoveryWorker.arm(this) }
            if (active.isEmpty() && pendingDismissals.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }
        val record = runCatching { store.getAlarm(alarmId) }.getOrNull()
        if (record == null || record.revision != revision || record.state !in setOf(AlarmState.FIRED, AlarmState.OUTPUT_STARTED)) {
            // A stale delivery cannot remove a newer session, nor the still-ringing
            // old session while a remote reschedule is waiting for local arming.
            if (active.isEmpty() && pendingDismissals.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }

        if (active[alarmId]?.revision == revision) return restoreNotification(alarmId, revision)
        active[alarmId] = record
        val notification = try { notifications.build(record) } catch (e: Exception) {
            recordFailure(record, "notification_build_failed", e)
            runCatching { AlarmOutputRecoveryWorker.arm(this) }
            stopSelf()
            return START_NOT_STICKY
        }
        val notificationId = NotificationFactory.notificationId(alarmId)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            } else {
                startForeground(notificationId, notification)
            }
        } catch (e: Exception) {
            recordFailure(record, "foreground_start_failed", e)
            runCatching { AlarmOutputRecoveryWorker.arm(this) }
            stopSelf()
            return START_NOT_STICKY
        }
        runCatching { acquireWakeLock() }.onFailure { recordNonTerminalError(record, "wake_lock_failed", it) }

        val strongest = active.values.maxByOrNull { it.mode.strength } ?: record
        val result = try { output.start(strongest) } catch (e: Exception) {
            com.openai.alarmcompanion.platform.OutputStartResult(
                false, AlarmEventType.OUTPUT_STARTED, errorCode = "output_driver_crashed", errorDetail = e.safeMessage()
            )
        }
        if (result.success) {
            active.values.toList().forEach { item ->
                val committed = runCatching { store.markOutputStartedIfCurrent(
                    item.alarmId, item.revision, result.primaryEvent,
                    "coalesced=${active.keys.sorted().joinToString(",")}; ${result.detail.orEmpty()}", System.currentTimeMillis()
                ) }.getOrDefault(false)
                if (committed) {
                    runCatching { store.getAlarm(item.alarmId) }.getOrNull()?.takeIf {
                        it.revision == item.revision && it.state in setOf(AlarmState.FIRED, AlarmState.OUTPUT_STARTED)
                    }?.let { current ->
                        active[item.alarmId] = current
                        runCatching { ServiceLocator.bridgeReporter(this).reportAlarmState(current, result.primaryEvent, result.detail) }
                    }
                }
            }
            if (result.errorCode != null) active.values.forEach {
                recordNonTerminalError(it, result.errorCode, IllegalStateException(result.errorDetail ?: "degraded output"))
            }
        } else {
            val code = result.errorCode ?: "output_start_failed"
            active.values.forEach { recordFailure(it, code, IllegalStateException(result.errorDetail ?: code)) }
            runCatching { AlarmOutputRecoveryWorker.arm(this) }
        }
        handler.removeCallbacks(safetyStop)
        handler.postDelayed(safetyStop, SAFETY_TIMEOUT_MS)
        publishControls()
        runCatching { AlarmWidgetUpdater.requestUpdate(this) }
        return START_NOT_STICKY
    }

    private fun handleDismiss(alarmId: String, revision: Long): Int {
        val owned = active[alarmId]
        // Old notification actions must never silence a newer firing of this identity.
        if (owned != null && owned.revision != revision) return START_NOT_STICKY
        val record = owned ?: ActiveAlarmControls.find(this, alarmId, revision)
        if (record == null) {
            if (active.isEmpty() && pendingDismissals.isEmpty()) stopSelf()
            return START_NOT_STICKY
        }
        active.remove(alarmId)
        if (active.isEmpty()) runCatching { output.stop() } else restartStrongestOutput()
        dismissDurably(record)
        removeNotification(record)
        finishControlChange()
        return START_NOT_STICKY
    }

    /** A user stop must silence owned output even if database/reporting work fails. */
    private fun handleStopAll(includeDurable: Boolean = true): Int {
        runCatching { output.stop() }
        // User Stop all includes pending recovery. The timeout applies only to output
        // owned by this service, never a different alarm that just became due.
        val records = (active.values + pendingDismissals.values +
            if (includeDurable) ActiveAlarmControls.current(this) else emptyList())
            .distinctBy { it.alarmId to it.revision }
        active.clear()
        records.forEach { record -> dismissDurably(record); removeNotification(record) }
        finishControlChange()
        return START_NOT_STICKY
    }

    private fun dismissDurably(record: AlarmRecord) {
        val key = record.alarmId to record.revision
        val completed = runCatching {
            AlarmMutationLocks.withAlarmLock(record.alarmId) {
                val store = ServiceLocator.store(this)
                val current = store.getAlarm(record.alarmId)
                if (current == null || current.revision != record.revision || current.state !in setOf(AlarmState.FIRED, AlarmState.OUTPUT_STARTED)) true
                else if (store.markDismissedIfCurrent(record.alarmId, record.revision, System.currentTimeMillis())) {
                    store.getAlarm(record.alarmId)?.let { dismissed ->
                        runCatching { ServiceLocator.bridgeReporter(this).reportAlarmState(dismissed, AlarmEventType.DISMISSED) }
                    }
                    true
                } else false
            }
        }.getOrDefault(false)
        if (completed) pendingDismissals.remove(key) else pendingDismissals[key] = record
    }

    private fun retryPendingDismissals() {
        pendingDismissals.values.toList().forEach(::dismissDurably)
        finishControlChange()
    }

    private fun publishControls() = ActiveAlarmControls.publish(this,
        active.values + pendingDismissals.values, pendingDismissals.isNotEmpty())

    private fun removeNotification(record: AlarmRecord) {
        runCatching { getSystemService(NotificationManager::class.java).cancel(NotificationFactory.notificationId(record.alarmId)) }
    }

    private fun finishControlChange() {
        handler.removeCallbacks(retryDismissals)
        if (pendingDismissals.isNotEmpty()) handler.postDelayed(retryDismissals, 5_000)
        publishControls()
        if (active.isEmpty()) {
            runCatching { output.stop() }
            handler.removeCallbacks(safetyStop)
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (pendingDismissals.isEmpty()) stopSelf()
        } else refreshForegroundNotification()
        runCatching { AlarmWidgetUpdater.requestUpdate(this) }
    }

    private fun restoreNotification(alarmId: String, revision: Long): Int {
        if (pendingDismissals.containsKey(alarmId to revision)) return START_NOT_STICKY
        val record = active[alarmId]?.takeIf { it.revision == revision }
            ?: ActiveAlarmControls.find(this, alarmId, revision)
        if (record != null) runCatching {
            getSystemService(NotificationManager::class.java).notify(NotificationFactory.notificationId(alarmId),
                notifications.build(record, requestFullScreen = false))
        }
        if (active.isEmpty() && pendingDismissals.isEmpty()) stopSelf()
        return START_NOT_STICKY
    }

    private fun handleSnooze(alarmId: String, revision: Long, minutes: Int): Int {
        if (active[alarmId]?.revision?.let { it != revision } == true) return START_NOT_STICKY
        val result = runCatching {
            SnoozeEngine(ServiceLocator.store(this), ServiceLocator.scheduler(this), SystemClock())
                .snooze(alarmId, revision, minutes)
        }.getOrElse { SnoozeEngine.SnoozeResult.Rejected("storage_unavailable") }
        if (result is SnoozeEngine.SnoozeResult.Scheduled) {
            runCatching { ServiceLocator.bridgeReporter(this).reportAlarmState(result.record, AlarmEventType.SNOOZED,
                "minutes=${result.pending.minutes}; fire_at_epoch_ms=${result.pending.fireAtEpochMs}") }
            active.remove(alarmId)
            runCatching { getSystemService(NotificationManager::class.java).cancel(NotificationFactory.notificationId(alarmId)) }
            if (active.isNotEmpty()) restartStrongestOutput()
            finishControlChange()
        } else {
            sendBroadcast(Intent(ActiveAlarmControls.ACTION_CHANGED).setPackage(packageName)
                .putExtra(AlarmIntentFactory.EXTRA_ALARM_ID, alarmId)
                .putExtra(AlarmIntentFactory.EXTRA_REVISION, revision)
                .putExtra(EXTRA_CONTROL_ERROR, "Couldn’t snooze. This reminder is still active; retry or tap Dismiss."))
        }
        return START_NOT_STICKY
    }

    private fun handleRescheduleComplete(alarmId:String,oldRevision:Long,newRevision:Long):Int {
        val current=runCatching { ServiceLocator.store(this).getAlarm(alarmId) }.getOrNull()
        if(newRevision<=oldRevision||current?.revision!=newRevision||current.state !in setOf(AlarmState.ARMED,AlarmState.DEFERRED))return START_NOT_STICKY
        if(active[alarmId]?.revision?.let{it!=oldRevision}==true)return START_NOT_STICKY
        active.remove(alarmId)
        runCatching { getSystemService(NotificationManager::class.java).cancel(NotificationFactory.notificationId(alarmId)) }
        if(active.isNotEmpty())restartStrongestOutput()
        finishControlChange()
        return START_NOT_STICKY
    }

    private fun restartStrongestOutput() {
        val strongest = active.values.maxByOrNull { it.mode.strength } ?: return
        runCatching { output.start(strongest) }.onFailure { recordNonTerminalError(strongest, "output_restart_failed", it) }
    }

    /** Keep notification actions bound to an alarm that is still sounding after one is removed. */
    private fun refreshForegroundNotification() {
        val remaining = active.values.maxByOrNull { it.mode.strength } ?: return
        runCatching {
            val notification = notifications.build(remaining, requestFullScreen = false)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NotificationFactory.notificationId(remaining.alarmId), notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                )
            } else {
                startForeground(NotificationFactory.notificationId(remaining.alarmId), notification)
            }
        }.onFailure { recordNonTerminalError(remaining, "notification_handoff_failed", it) }
    }

    private fun recordFailure(record: AlarmRecord, code: String, error: Throwable) {
        val detail = error.safeMessage()
        runCatching {
            val store = ServiceLocator.store(this)
            if (store.markErrorIfCurrent(record.alarmId, record.revision, code, detail, System.currentTimeMillis())) {
                store.getAlarm(record.alarmId)?.let { current ->
                    runCatching { ServiceLocator.bridgeReporter(this).reportAlarmState(current, AlarmEventType.ERROR, detail) }
                }
            }
        }
    }

    /** Records degraded output without changing OUTPUT_STARTED back to ERROR. */
    private fun recordNonTerminalError(record: AlarmRecord, code: String, error: Throwable) {
        runCatching { ServiceLocator.store(this).recordEventIfCurrent(
            record.alarmId, record.revision, AlarmEventType.ERROR, System.currentTimeMillis(), "$code: ${error.safeMessage()}"
        ) }
    }

    private val AlarmMode.strength: Int get() = when (this) {
        AlarmMode.NONE, AlarmMode.SILENT -> 0
        AlarmMode.VIBRATE -> 1
        AlarmMode.GENTLE -> 2
        AlarmMode.LOUD, AlarmMode.URGENT -> 3
    }

    private fun Throwable.safeMessage(): String = javaClass.simpleName + (message?.take(300)?.let { ": $it" } ?: "")

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:alarm-output").apply {
            setReferenceCounted(false)
            acquire(SAFETY_TIMEOUT_MS + 30_000L)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(safetyStop)
        handler.removeCallbacks(retryDismissals)
        runCatching { output.stop() }
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        wakeLock = null
        active.clear()
        ActiveAlarmControls.publish(this, emptyList())
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        internal var outputFactory: (Context) -> AlarmOutputDriver = { AndroidAlarmOutputDriver(it) }
        const val ACTION_STOP_ALL = "com.openai.alarmcompanion.action.STOP_ALL_RINGING"
        const val ACTION_RESTORE_NOTIFICATION = "com.openai.alarmcompanion.action.RESTORE_ALARM_NOTIFICATION"
        const val ACTION_START = "com.openai.alarmcompanion.action.START_ALARM"
        const val ACTION_DISMISS = "com.openai.alarmcompanion.action.DISMISS_ALARM"
        const val ACTION_SNOOZE = "com.openai.alarmcompanion.action.SNOOZE_ALARM"
        const val ACTION_RESCHEDULE_COMPLETE = "com.openai.alarmcompanion.action.RESCHEDULE_COMPLETE"
        const val EXTRA_SNOOZE_MINUTES = "snooze_minutes"
        const val EXTRA_NEW_REVISION = "new_revision"
        const val EXTRA_CONTROL_ERROR = "control_error"
        private const val SAFETY_TIMEOUT_MS = 30L * 60L * 1000L

        fun startAlarm(context: Context, alarmId: String, revision: Long) {
            val intent = Intent(context, AlarmService::class.java).apply {
                action = ACTION_START
                putExtra(AlarmIntentFactory.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmIntentFactory.EXTRA_REVISION, revision)
            }
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        }

        fun dismissAll(context: Context) {
            context.startService(Intent(context, AlarmService::class.java).setAction(ACTION_STOP_ALL))
        }

        fun dismiss(context: Context, alarmId: String, revision: Long) {
            val intent = Intent(context, AlarmService::class.java).apply {
                action = ACTION_DISMISS
                putExtra(AlarmIntentFactory.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmIntentFactory.EXTRA_REVISION, revision)
            }
            context.startService(intent)
        }

        fun snooze(context: Context, alarmId: String, revision: Long, minutes: Int) {
            val intent = Intent(context, AlarmService::class.java).apply {
                action = ACTION_SNOOZE
                putExtra(AlarmIntentFactory.EXTRA_ALARM_ID, alarmId)
                putExtra(AlarmIntentFactory.EXTRA_REVISION, revision)
                putExtra(EXTRA_SNOOZE_MINUTES, minutes)
            }
            context.startService(intent)
        }

        fun finishRescheduled(context:Context,alarmId:String,oldRevision:Long,newRevision:Long){
            context.startService(Intent(context,AlarmService::class.java).apply {
                action=ACTION_RESCHEDULE_COMPLETE
                putExtra(AlarmIntentFactory.EXTRA_ALARM_ID,alarmId)
                putExtra(AlarmIntentFactory.EXTRA_REVISION,oldRevision)
                putExtra(EXTRA_NEW_REVISION,newRevision)
            })
        }
    }
}
