package com.openai.alarmcompanion.data

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.platform.AlarmReceiver
import com.openai.alarmcompanion.platform.AndroidSystemAlarmScheduler
import com.openai.alarmcompanion.platform.DailyArrivalWake
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DailyCycleAlarmTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private inner class Fixture {
        val db = AlarmDatabase.get(context)
        val store = SqliteAlarmStore(db)
        val id = UUID.randomUUID().toString()
        val start = System.currentTimeMillis()
        val cutoff = start + 600_000L
        val qualified = start + 20_000L
        val early = qualified + 5_000L
        val cycle = DailyCycleAlarm(UUID.randomUUID().toString(),"2026-11-30",cutoff)
        val command = ScheduleAlarmCommand(id,1,cutoff,"UTC","Fixture",AlarmMode.VIBRATE,null,dailyCycle=cycle)

        fun arm() {
            assertEquals(SchedulePersistOutcome.NEW,store.persistSchedule(command,start).outcome)
            assertTrue(store.markArmed(id,1,start))
        }

        fun qualify() = requireNotNull(store.qualifyDailyArrival(id,1,cycle,qualified,early))
    }

    @Test fun arrivalWinsOnceAndBothStaleIntentsRespectAnActiveSnooze() {
        val f = Fixture()
        f.arm()
        assertEquals(f.early,f.qualify().earlyFireAtEpochMs)
        assertEquals(FireDecision.REJECT_STATE,f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.early-1,f.early))
        assertEquals(FireDecision.ALLOW,f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.early,f.early))
        val snoozedTime = f.cutoff + 300_000L
        val snooze = PendingSnooze(f.id,1,snoozedTime,15,f.early+2_000L)
        assertTrue(f.store.beginSnoozeIfCurrent(snooze))
        assertTrue(f.store.commitSnoozeIfCurrent(snooze,f.early+2_000L))
        assertEquals(FireDecision.REJECT_STATE,f.store.markScheduledFireIfCurrent(f.id,1,f.cutoff,f.cutoff))
        assertEquals(FireDecision.REJECT_STATE,f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.cutoff,f.early))
        assertEquals(FireDecision.ALLOW,f.store.markScheduledFireIfCurrent(f.id,1,snoozedTime,snoozedTime))
        assertEquals(f.early,f.store.dailyAlarm(f.id,1)?.firstFiredAtEpochMs)
    }

    @Test fun cutoffWinsIfTheQualifiedEarlyIntentNeverFires() {
        val f=Fixture()
        f.arm()
        f.qualify()
        assertEquals(FireDecision.REJECT_STATE,f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.early+120_000L,f.early))
        assertEquals(FireDecision.REJECT_STATE,f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.cutoff,f.early))
        assertEquals(FireDecision.ALLOW,f.store.markScheduledFireIfCurrent(f.id,1,f.cutoff,f.cutoff))
        f.db.close()
        val reopened = SqliteAlarmStore(f.db)
        assertEquals(f.cutoff,reopened.dailyAlarm(f.id,1)?.firstFiredAtEpochMs)
        assertEquals(FireDecision.REJECT_STATE,reopened.markDailyArrivalFiredIfCurrent(f.id,1,f.cutoff,f.early))
        assertEquals(1,reopened.listEvents(f.id).count { it.type == AlarmEventType.FIRED })
    }

    @Test fun interleavedCompetingNativeCallbacksCommitOnlyOneFirstFire() {
        val f=Fixture()
        f.arm()
        val qualified = f.cutoff-5_001
        f.store.qualifyDailyArrival(f.id,1,f.cycle,qualified,f.cutoff-1)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val early = pool.submit<FireDecision> {
                start.await()
                f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.cutoff-1,f.cutoff-1)
            }
            val cutoff = pool.submit<FireDecision> {
                start.await()
                f.store.markScheduledFireIfCurrent(f.id,1,f.cutoff,f.cutoff)
            }
            start.countDown()
            assertEquals(1,listOf(early.get(5,TimeUnit.SECONDS),cutoff.get(5,TimeUnit.SECONDS)).count { it==FireDecision.ALLOW })
            assertEquals(1,f.store.listEvents(f.id).count { it.type==AlarmEventType.FIRED })
        } finally { pool.shutdownNow() }
    }

    @Test fun desiredCancellationSuppressesBothPathsBeforeOrdinaryTombstoneArrives() {
        val f=Fixture()
        f.arm()
        f.qualify()
        f.store.suppressDailyAlarm(f.id,1,f.cycle)
        assertEquals(FireDecision.REJECT_STATE,f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.early,f.early))
        assertEquals(FireDecision.REJECT_STATE,f.store.markScheduledFireIfCurrent(f.id,1,f.cutoff,f.cutoff))
        assertEquals(CancelPersistOutcome.APPLIED,f.store.persistCancel(CancelAlarmCommand(f.id,2,null),f.early).outcome)
        assertEquals(FireDecision.REJECT_STALE,f.store.markScheduledFireIfCurrent(f.id,1,f.cutoff,f.cutoff))
        assertNull(f.store.dailyAlarm(f.id,1)?.firstFiredAtEpochMs)
    }

    @Test fun oldEarlyCallbackCannotFireAfterNativeRevisionChanges() {
        val f=Fixture()
        f.arm()
        f.qualify()
        assertEquals(SchedulePersistOutcome.NEW,f.store.persistSchedule(f.command.copy(revision=2),f.qualified).outcome)
        f.store.markArmed(f.id,2,f.qualified)
        assertEquals(FireDecision.REJECT_STALE,f.store.markDailyArrivalFiredIfCurrent(f.id,1,f.early,f.early))
        assertNull(f.store.dailyAlarm(f.id,2)?.earlyFireAtEpochMs)
        assertEquals(FireDecision.ALLOW,f.store.markScheduledFireIfCurrent(f.id,2,f.cutoff,f.cutoff))
    }

    @Test fun orphanPendingIntentDoesNotPreventRecoveryFromSchedulingEarlyAlarm() {
        val f=Fixture()
        f.arm()
        val checkpoint=f.qualify()
        val intent = Intent(context,AlarmReceiver::class.java).setAction(DailyArrivalWake.ACTION)
            .setData(Uri.parse("alarm-companion://daily-arrival/${Uri.encode(f.id)}"))
        val token = PendingIntent.getBroadcast(context,AlarmOperationIdentity.requestCode(f.id) xor 0xDA11,
            intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val manager = shadowOf(context.getSystemService(AlarmManager::class.java))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        try {
            assertNull(manager.peekNextScheduledAlarm())
            assertTrue(DailyArrivalWake.schedule(context,checkpoint,f.qualified))
            assertEquals(token,manager.peekNextScheduledAlarm()?.operation)
        } finally { DailyArrivalWake.cancel(context,f.id) }
    }

    @Test fun clockCorrectionClearsOnlyUnspentEarlyClaimsAndLeavesNativeCutoffArmed() {
        val pending = Fixture()
        pending.arm()
        pending.qualify()
        val fired = Fixture()
        fired.arm()
        fired.qualify()
        assertEquals(FireDecision.ALLOW,fired.store.markDailyArrivalFiredIfCurrent(fired.id,1,fired.early,fired.early))
        val manager = shadowOf(context.getSystemService(AlarmManager::class.java))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val scheduler = AndroidSystemAlarmScheduler(context)
        try {
            assertTrue(scheduler.schedule(pending.store.getAlarm(pending.id)!!).success)
            assertEquals(2,manager.scheduledAlarms.size)
            DailyArrivalWake.invalidateAfterClockSet(context,pending.store)
            val invalidated = pending.store.dailyAlarm(pending.id,1)!!
            assertNull(invalidated.qualifiedAtEpochMs)
            assertNull(invalidated.earlyFireAtEpochMs)
            assertEquals(1,manager.scheduledAlarms.size)
            assertEquals(AlarmState.ARMED,pending.store.getAlarm(pending.id)!!.state)
            assertEquals(FireDecision.REJECT_STATE,
                pending.store.markDailyArrivalFiredIfCurrent(pending.id,1,pending.early,pending.early))
            assertEquals(FireDecision.ALLOW,
                pending.store.markScheduledFireIfCurrent(pending.id,1,pending.cutoff,pending.cutoff))
            assertEquals(fired.early,fired.store.dailyAlarm(fired.id,1)?.firstFiredAtEpochMs)
            assertEquals(fired.qualified,fired.store.dailyAlarm(fired.id,1)?.qualifiedAtEpochMs)
        } finally { scheduler.cancel(pending.id) }
    }
}
