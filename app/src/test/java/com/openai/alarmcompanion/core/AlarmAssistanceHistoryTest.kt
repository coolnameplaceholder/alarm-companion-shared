package com.openai.alarmcompanion.core

import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class AlarmAssistanceHistoryTest {
    private val database get() = AlarmDatabase.get(RuntimeEnvironment.getApplication())
    private fun command(id: String, revision: Long = 1, time: Long = 100_000) =
        ScheduleAlarmCommand(id, revision, time, "UTC", "Disposable fixture", AlarmMode.SILENT, null)
    private fun count(store: SqliteAlarmStore, id: String) = AlarmAssistanceHistory.deferralCount(store.listEvents(id, 1000))

    @Test fun firstFireHasZeroAndAcceptedSnoozesSurviveStoreReload() {
        val id = UUID.randomUUID().toString(); val store = SqliteAlarmStore(database)
        store.persistSchedule(command(id), 1_000); store.markArmed(id, 1, 2_000)
        assertEquals(FireDecision.ALLOW, store.markFiredIfCurrent(id, 1, 100_000))
        assertEquals(0, count(store, id))
        val snooze = PendingSnooze(id, 1, 200_000, 10, 101_000)
        assertTrue(store.beginSnoozeIfCurrent(snooze))
        // Preparing or failing an arm is not a successful deferral.
        assertEquals(0, count(store, id))
        assertTrue(store.commitSnoozeIfCurrent(snooze, 101_000))
        assertEquals(1, count(SqliteAlarmStore(database), id))
        store.commitSnoozeIfCurrent(snooze, 101_100)
        assertEquals(1, count(store, id))
    }

    @Test fun canonicalMovesCountOnceButMetadataAndReplaysDoNot() {
        val id = UUID.randomUUID().toString(); val store = SqliteAlarmStore(database)
        val original = command(id)
        store.persistSchedule(original, 1_000)
        store.persistSchedule(original, 1_100)
        store.persistSchedule(original.copy(revision = 2, label = "Edited label", mode = AlarmMode.VIBRATE), 2_000)
        assertEquals(0, count(store, id))
        val moved = command(id, 3, 300_000)
        store.persistSchedule(moved, 3_000)
        store.persistSchedule(moved, 3_100)
        store.persistSchedule(original, 3_200)
        assertEquals(1, count(SqliteAlarmStore(database), id))
        store.persistSchedule(command(id, 4, 400_000), 4_000)
        assertEquals(2, count(store, id))
    }

    @Test fun metadataRevisionAfterSnoozeDoesNotMisidentifyLocalRingTimeAsReschedule() {
        val id = UUID.randomUUID().toString(); val store = SqliteAlarmStore(database)
        store.persistSchedule(command(id), 1_000); store.markArmed(id, 1, 2_000)
        store.markFiredIfCurrent(id, 1, 100_000)
        val snooze = PendingSnooze(id, 1, 200_000, 10, 101_000)
        store.beginSnoozeIfCurrent(snooze); store.commitSnoozeIfCurrent(snooze, 101_000)
        store.persistSchedule(command(id, 2).copy(label = "Only label changed"), 102_000)
        assertEquals(1, count(store, id))
        store.persistSchedule(command(id, 3, 400_000), 103_000)
        assertEquals(2, count(store, id))
    }

    @Test fun legacyUnknownHistoryIsNotInventedAndDuplicateEventsAreNotCounted() {
        val id = UUID.randomUUID().toString(); val store = SqliteAlarmStore(database)
        store.persistSchedule(command(id), 1_000)
        val previous = store.getAlarm(id)!!
        val legacySnooze = AlarmEvent(123, id, 1, AlarmEventType.SNOOZED, 2_000, null)
        val detail = AlarmAssistanceHistory.scheduleDetail(command(id, 2, 300_000), previous, listOf(legacySnooze))
        assertTrue(detail.endsWith("rescheduled=false"))
        assertEquals(1, AlarmAssistanceHistory.deferralCount(listOf(legacySnooze, legacySnooze)))
    }
}
