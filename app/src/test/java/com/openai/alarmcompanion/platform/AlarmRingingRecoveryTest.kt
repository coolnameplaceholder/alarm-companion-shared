package com.openai.alarmcompanion.platform

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import com.openai.alarmcompanion.ui.AlarmActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.UUID

/** Real service and SQLite transitions; every physical output call is replaced with a recorder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@LooperMode(LooperMode.Mode.PAUSED)
class AlarmRingingRecoveryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var durable: SqliteAlarmStore
    private lateinit var store: ControlledStore
    private lateinit var controller: ServiceController<AlarmService>
    private lateinit var output: RecordingOutput
    private lateinit var scheduler: RecordingScheduler
    private var oldFactory: ((Context) -> AlarmOutputDriver)? = null
    private val originalLocatorValues = linkedMapOf<String, Any?>()
    private val ids = linkedSetOf<String>()
    private var commandNumber = 0

    private class RecordingOutput : AlarmOutputDriver {
        val starts = mutableListOf<Pair<String, Long>>()
        var stops = 0
        var playing = false
        override fun start(record: AlarmRecord): OutputStartResult {
            starts += record.alarmId to record.revision
            playing = true
            return OutputStartResult(true, AlarmEventType.SOUND_STARTED, "fake output only")
        }
        override fun stop() { stops++; playing = false }
    }

    private class RecordingScheduler : SystemAlarmScheduler {
        val scheduled = mutableListOf<AlarmRecord>()
        var failWithException = false
        override fun schedule(record: AlarmRecord): SchedulerResult {
            if (failWithException) throw IllegalStateException("simulated scheduler failure")
            scheduled += record
            return SchedulerResult(true)
        }
        override fun cancel(alarmId: String) = SchedulerResult(true)
    }

    private class ControlledStore(private val delegate: AlarmStore, private val ids: Set<String>) : AlarmStore by delegate {
        val failingDismissals = mutableSetOf<String>()
        var afterOutputCommit: (() -> Unit)? = null
        override fun listActiveOutputCandidates() = delegate.listActiveOutputCandidates().filter { it.alarmId in ids }
        override fun markDismissedIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long): Boolean {
            if (alarmId in failingDismissals) throw IllegalStateException("simulated unavailable dismissal write")
            return delegate.markDismissedIfCurrent(alarmId, revision, nowEpochMs)
        }
        override fun markOutputStartedIfCurrent(alarmId: String, revision: Long, eventType: AlarmEventType, detail: String?, nowEpochMs: Long): Boolean {
            val committed = delegate.markOutputStartedIfCurrent(alarmId, revision, eventType, detail, nowEpochMs)
            if (committed) afterOutputCommit?.also { afterOutputCommit = null }?.invoke()
            return committed
        }
    }

    private fun inject(name: String, value: Any?) {
        val field = ServiceLocator.javaClass.getDeclaredField(name).apply { isAccessible = true }
        originalLocatorValues.putIfAbsent(name, field.get(null))
        field.set(null, value)
    }

    @Before fun setUp() {
        durable = SqliteAlarmStore(AlarmDatabase.get(context))
        store = ControlledStore(durable, ids)
        inject("storeInstance", store)
        inject("bridgeReporterInstance", NoopBridgeReporter)
        scheduler = RecordingScheduler()
        inject("schedulerInstance", scheduler)
        output = RecordingOutput()
        oldFactory = AlarmService.outputFactory
        AlarmService.outputFactory = { output }
        ActiveAlarmControls.publish(context, emptyList())
        controller = Robolectric.buildService(AlarmService::class.java).create()
    }

    @After fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
        oldFactory?.let { AlarmService.outputFactory = it }
        ActiveAlarmControls.publish(context, emptyList())
        originalLocatorValues.forEach { (name, value) ->
            ServiceLocator.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(null, value)
        }
    }

    private fun id(): String = UUID.randomUUID().toString().also { ids += it }

    private fun armed(id: String, revision: Long = 1): AlarmRecord {
        val now = System.currentTimeMillis()
        assertEquals(SchedulePersistOutcome.NEW, durable.persistSchedule(
            ScheduleAlarmCommand(id, revision, now + 3_600_000, "UTC", "Local regression fixture", AlarmMode.URGENT, null), now
        ).outcome)
        assertTrue(durable.markArmed(id, revision, now))
        return durable.getAlarm(id)!!
    }

    private fun fired(id: String = id(), revision: Long = 1): AlarmRecord {
        armed(id, revision)
        assertEquals(FireDecision.ALLOW, durable.markFiredIfCurrent(id, revision, System.currentTimeMillis()))
        return durable.getAlarm(id)!!
    }

    private fun command(action: String, id: String? = null, revision: Long = 1, minutes: Int? = null) {
        val intent = Intent(context, AlarmService::class.java).setAction(action)
        id?.let { intent.putExtra(AlarmIntentFactory.EXTRA_ALARM_ID, it).putExtra(AlarmIntentFactory.EXTRA_REVISION, revision) }
        minutes?.let { intent.putExtra(AlarmService.EXTRA_SNOOZE_MINUTES, it) }
        controller.get().onStartCommand(intent, 0, ++commandNumber)
    }

    @Test fun staleStartAndDismissCannotRemoveOrStopNewerOwnedOutput() {
        val id = id(); fired(id, 2)
        command(AlarmService.ACTION_START, id, 2)
        val stops = output.stops
        command(AlarmService.ACTION_START, id, 1)
        command(AlarmService.ACTION_DISMISS, id, 1)
        assertEquals(listOf(id to 2L), output.starts)
        assertEquals(stops, output.stops)
        assertTrue(output.playing)
        assertEquals(AlarmState.OUTPUT_STARTED, durable.getAlarm(id)!!.state)
        assertNotNull(ActiveAlarmControls.find(context, id, 2))
    }

    @Test fun oldOwnedSessionRemainsControllableWhenCanonicalRevisionIsFutureArmed() {
        val id = id(); fired(id)
        command(AlarmService.ACTION_START, id)
        armed(id, 2)
        assertNotNull(ActiveAlarmControls.find(context, id, 1))
        command(AlarmService.ACTION_DISMISS, id, 1)
        assertFalse(output.playing)
        assertNull(ActiveAlarmControls.find(context, id, 1))
        assertEquals(2L, durable.getAlarm(id)!!.revision)
        assertEquals(AlarmState.ARMED, durable.getAlarm(id)!!.state)
    }

    @Test fun stopAllDismissesOwnedAndDurableSessionsAndPreservesFutureArmed() {
        val oldOwned = id(); fired(oldOwned)
        command(AlarmService.ACTION_START, oldOwned)
        val secondOwned = id(); fired(secondOwned)
        command(AlarmService.ACTION_START, secondOwned)
        val durableOnly = fired().alarmId
        // A newer firing is committed while the old revision still owns output.
        fired(oldOwned, 2)
        val future = id(); armed(future)
        command(AlarmService.ACTION_STOP_ALL)
        assertFalse(output.playing)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(oldOwned)!!.state)
        assertEquals(2L, durable.getAlarm(oldOwned)!!.revision)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(secondOwned)!!.state)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(durableOnly)!!.state)
        assertEquals(AlarmState.ARMED, durable.getAlarm(future)!!.state)
        assertTrue(ActiveAlarmControls.current(context).isEmpty())
        val starts = output.starts.size
        command(AlarmService.ACTION_START, oldOwned, 2)
        command(AlarmService.ACTION_START, durableOnly)
        assertEquals(starts, output.starts.size)
        assertFalse(output.playing)
    }

    @Test fun stopAllWorksWhenServiceHasNotRecoveredDurableSessionsYet() {
        val first = fired().alarmId
        val second = fired().alarmId
        command(AlarmService.ACTION_STOP_ALL)
        assertTrue(output.starts.isEmpty())
        assertTrue(output.stops > 0)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(first)!!.state)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(second)!!.state)
        assertTrue(ActiveAlarmControls.current(context).isEmpty())
    }

    @Test @Config(sdk = [34])
    fun duplicateStartRestoresNotificationWithoutRestartingOutputOrFullScreen() {
        val id = fired().alarmId
        command(AlarmService.ACTION_START, id)
        val notifications = context.getSystemService(NotificationManager::class.java)
        notifications.cancel(NotificationFactory.notificationId(id))
        command(AlarmService.ACTION_START, id)
        val restored = shadowOf(notifications).getNotification(NotificationFactory.notificationId(id))
        assertNotNull(restored)
        assertNull(restored.fullScreenIntent)
        assertEquals(1, output.starts.size)
        assertTrue(output.playing)
    }

    @Test fun notificationDeleteIntentRestoresControlsWithoutOutputRestart() {
        val id = fired().alarmId
        command(AlarmService.ACTION_START, id)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val original = shadowOf(notifications).getNotification(NotificationFactory.notificationId(id))
        assertNotNull(original.deleteIntent)
        val intent = shadowOf(original.deleteIntent).savedIntent
        assertEquals(AlarmService.ACTION_RESTORE_NOTIFICATION, intent.action)
        notifications.cancel(NotificationFactory.notificationId(id))
        controller.get().onStartCommand(intent, 0, ++commandNumber)
        val restored = shadowOf(notifications).getNotification(NotificationFactory.notificationId(id))
        assertNotNull(restored)
        assertNotNull(restored.contentIntent)
        assertNull(restored.fullScreenIntent)
        assertEquals(1, output.starts.size)
    }

    @Test fun staleNotificationDeleteCannotResurrectDismissedSession() {
        val id = fired().alarmId
        command(AlarmService.ACTION_START, id)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val notification = shadowOf(notifications).getNotification(NotificationFactory.notificationId(id))
        val deletedIntent = shadowOf(notification.deleteIntent).savedIntent
        command(AlarmService.ACTION_DISMISS, id)
        controller.get().onStartCommand(deletedIntent, 0, ++commandNumber)
        assertNull(shadowOf(notifications).getNotification(NotificationFactory.notificationId(id)))
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(id)!!.state)
        assertEquals(1, output.starts.size)
        assertFalse(output.playing)
    }

    @Test fun serviceRecreationRecoversDurableSessionAfterOwnedSnapshotIsLost() {
        val id = fired().alarmId
        command(AlarmService.ACTION_START, id)
        controller.destroy()
        assertFalse(output.playing)
        assertNotNull(ActiveAlarmControls.find(context, id, 1))
        controller = Robolectric.buildService(AlarmService::class.java).create()
        command(AlarmService.ACTION_START, id)
        assertEquals(listOf(id to 1L, id to 1L), output.starts)
        assertTrue(output.playing)
        command(AlarmService.ACTION_STOP_ALL)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(id)!!.state)
        assertFalse(output.playing)
    }

    @Test fun dismissalWriteFailureSilencesImmediatelyAttemptsOtherSessionsAndRetries() {
        val failed = fired().alarmId
        command(AlarmService.ACTION_START, failed)
        val other = fired().alarmId
        command(AlarmService.ACTION_START, other)
        store.failingDismissals += failed
        command(AlarmService.ACTION_STOP_ALL)
        assertFalse(output.playing)
        assertTrue(ActiveAlarmControls.dismissalPending)
        assertEquals(AlarmState.OUTPUT_STARTED, durable.getAlarm(failed)!!.state)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(other)!!.state)
        val starts = output.starts.size
        command(AlarmService.ACTION_START, failed)
        assertEquals(starts, output.starts.size)
        assertFalse(output.playing)
        store.failingDismissals.clear()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(failed)!!.state)
        assertFalse(ActiveAlarmControls.dismissalPending)
        assertTrue(ActiveAlarmControls.current(context).isEmpty())
        assertFalse(output.playing)
    }

    @Test fun destroyingPopupLeavesSessionAvailableAndReopeningUsesOwnedOldRevision() {
        val id = fired().alarmId
        command(AlarmService.ACTION_START, id)
        armed(id, 2)
        fun popup() = Robolectric.buildActivity(AlarmActivity::class.java,
            Intent(context, AlarmActivity::class.java).putExtra(AlarmIntentFactory.EXTRA_ALARM_ID, id)
                .putExtra(AlarmIntentFactory.EXTRA_REVISION, 1L)).create().start().resume()
        val first = popup()
        assertFalse(first.get().isFinishing)
        first.pause().stop().destroy()
        assertTrue(output.playing)
        assertNotNull(ActiveAlarmControls.find(context, id, 1))
        val reopened = popup()
        assertFalse(reopened.get().isFinishing)
        reopened.pause().stop().destroy()
        command(AlarmService.ACTION_DISMISS, id)
        assertFalse(output.playing)
        assertEquals(AlarmState.ARMED, durable.getAlarm(id)!!.state)
    }

    @Test fun canonicalAdvanceAfterOutputCommitDoesNotReplaceActualOwnedRevision() {
        val id = fired().alarmId
        store.afterOutputCommit = { armed(id, 2) }
        command(AlarmService.ACTION_START, id)
        assertTrue(output.playing)
        assertEquals(listOf(id to 1L), output.starts)
        assertNotNull(ActiveAlarmControls.find(context, id, 1))
        assertNull(ActiveAlarmControls.find(context, id, 2))
        command(AlarmService.ACTION_DISMISS, id)
        assertFalse(output.playing)
        assertEquals(AlarmState.ARMED, durable.getAlarm(id)!!.state)
    }

    @Test fun safetyTimeoutDurablyDismissesSoRecoveryCannotRestartOutput() {
        val id = fired().alarmId
        command(AlarmService.ACTION_START, id)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(30))
        assertFalse(output.playing)
        assertEquals(AlarmState.DISMISSED, durable.getAlarm(id)!!.state)
        val events = durable.listEvents(id, 100)
        assertTrue(events.any { it.type == AlarmEventType.SAFETY_TIMEOUT })
        assertTrue(events.any { it.type == AlarmEventType.DISMISSED })
        assertTrue(store.listActiveOutputCandidates().isEmpty())
        assertTrue(ActiveAlarmControls.current(context).isEmpty())
        controller.destroy()
        controller = Robolectric.buildService(AlarmService::class.java).create()
        command(AlarmService.ACTION_START, id)
        assertEquals(1, output.starts.size)
        assertFalse(output.playing)
    }

    @Test fun timeoutDoesNotDismissAnotherFiringWaitingForServiceDispatch() {
        val old=fired().alarmId
        command(AlarmService.ACTION_START,old)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(29))
        val newlyDue=fired().alarmId
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertEquals(AlarmState.DISMISSED,durable.getAlarm(old)!!.state)
        assertEquals(AlarmState.FIRED,durable.getAlarm(newlyDue)!!.state)
        assertNotNull(ActiveAlarmControls.find(context,newlyDue,1))
        command(AlarmService.ACTION_START,newlyDue)
        assertTrue(output.playing)
        assertEquals(AlarmState.OUTPUT_STARTED,durable.getAlarm(newlyDue)!!.state)
    }

    @Test fun successfulSnoozePersistsFutureAlarmAndKeepsUnrelatedSessionRinging() {
        val snoozed = fired().alarmId
        command(AlarmService.ACTION_START, snoozed)
        val remaining = fired().alarmId
        command(AlarmService.ACTION_START, remaining)
        val before = System.currentTimeMillis()
        command(AlarmService.ACTION_SNOOZE, snoozed, minutes = 10)
        val after = System.currentTimeMillis()
        val current = durable.getAlarm(snoozed)!!
        assertEquals(AlarmState.ARMED, current.state)
        assertTrue(current.fireAtEpochMs in (before + 600_000)..(after + 600_000))
        assertEquals(current.fireAtEpochMs, scheduler.scheduled.single().fireAtEpochMs)
        assertEquals(snoozed, scheduler.scheduled.single().alarmId)
        assertTrue(durable.listPendingSnoozes().none { it.alarmId == snoozed })
        assertTrue(durable.listEvents(snoozed, 100).any { it.type == AlarmEventType.SNOOZED })
        assertNull(ActiveAlarmControls.find(context, snoozed, 1))
        assertNotNull(ActiveAlarmControls.find(context, remaining, 1))
        assertEquals(AlarmState.OUTPUT_STARTED, durable.getAlarm(remaining)!!.state)
        assertEquals(remaining to 1L, output.starts.last())
        assertTrue(output.playing)
    }

    @Test fun rejectedAndExceptionSnoozesKeepSessionAndBroadcastControlError() {
        val id = fired().alarmId
        command(AlarmService.ACTION_START, id)
        val app: android.app.Application = RuntimeEnvironment.getApplication()
        fun errors() = shadowOf(app).broadcastIntents.filter {
            it.action == ActiveAlarmControls.ACTION_CHANGED && it.hasExtra(AlarmService.EXTRA_CONTROL_ERROR)
        }
        val initialErrors = errors().size
        val starts = output.starts.size
        command(AlarmService.ACTION_SNOOZE, id, minutes = 0)
        assertEquals(initialErrors + 1, errors().size)
        scheduler.failWithException = true
        command(AlarmService.ACTION_SNOOZE, id, minutes = 10)
        assertEquals(initialErrors + 2, errors().size)
        for (error in errors().drop(initialErrors)) {
            assertEquals(context.packageName, error.`package`)
            assertEquals(id, error.getStringExtra(AlarmIntentFactory.EXTRA_ALARM_ID))
            assertEquals(1L, error.getLongExtra(AlarmIntentFactory.EXTRA_REVISION, -1))
            assertTrue(error.getStringExtra(AlarmService.EXTRA_CONTROL_ERROR)!!.isNotBlank())
        }
        assertEquals(AlarmState.OUTPUT_STARTED, durable.getAlarm(id)!!.state)
        assertNotNull(ActiveAlarmControls.find(context, id, 1))
        assertEquals(starts, output.starts.size)
        assertTrue(output.playing)
        command(AlarmService.ACTION_DISMISS, id)
        assertFalse(output.playing)
        assertTrue(durable.listPendingSnoozes().none { it.alarmId == id })
    }
}
