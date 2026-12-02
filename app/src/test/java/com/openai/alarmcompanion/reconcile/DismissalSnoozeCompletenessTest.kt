package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import com.openai.alarmcompanion.ui.ActivityQuery
import com.openai.alarmcompanion.ui.ActivityRepository
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class DismissalSnoozeCompletenessTest {
    private data class Fixture(val id:String,val store:SqliteAlarmStore,val outbox:SqliteDeviceReportOutbox,val reporter:OutboxBridgeReporter)
    private fun fixture():Fixture {
        val db=AlarmDatabase.get(RuntimeEnvironment.getApplication())
        val store=SqliteAlarmStore(db)
        val outbox=SqliteDeviceReportOutbox(db)
        return Fixture(UUID.randomUUID().toString(),store,outbox,OutboxBridgeReporter(store,DeviceLifecycleJournal(outbox)))
    }
    private fun fire(f:Fixture,at:Long){assertEquals(FireDecision.ALLOW,f.store.markFiredIfCurrent(f.id,1,at))}
    private fun newArmed(f:Fixture, fireAt:Long=100_000){
        val scheduled=f.store.persistSchedule(ScheduleAlarmCommand(f.id,1,fireAt,"UTC","Test",AlarmMode.VIBRATE,null),1_000)
        assertEquals(SchedulePersistOutcome.NEW,scheduled.outcome)
        assertTrue(f.store.markArmed(f.id,1,2_000))
    }
    private fun dismissAndReport(f:Fixture,at:Long):DeviceReportEnvelope {
        assertTrue(f.store.markDismissedIfCurrent(f.id,1,at))
        f.reporter.reportAlarmState(f.store.getAlarm(f.id)!!,AlarmEventType.DISMISSED)
        return f.outbox.pending(100).single{it.report.alarmId==f.id&&it.report.state==DeviceReportState.DISMISSED}.report
    }

    @Test fun immediateDismissalReportsExplicitZeroFromDurableEvent(){
        val f=fixture();newArmed(f);fire(f,100_000)
        val report=dismissAndReport(f,101_000)
        assertEquals(0,report.snoozeCount)
        assertEquals(0,f.store.listEvents(f.id,20).first{it.type==AlarmEventType.DISMISSED}.toDeviceLifecycle()?.snoozeCount)
        val body=HttpUrlConnectionBridgeTransport.encodeReport(report)
        assertTrue(body.contains("\"state\":\"dismissed\""))
        assertTrue(body.contains("\"snooze_count\":0"))
        assertFalse(body.contains("\"snoozed_until\""))
    }

    @Test fun twoAcceptedSnoozesPersistFinalCountAndRetryIdentity(){
        val f=fixture();newArmed(f);fire(f,100_000)
        val first=PendingSnooze(f.id,1,200_000,5,101_000)
        assertTrue(f.store.beginSnoozeIfCurrent(first))
        assertTrue(f.store.commitSnoozeIfCurrent(first,101_000))
        fire(f,200_000)
        val second=PendingSnooze(f.id,1,300_000,5,201_000)
        assertTrue(f.store.beginSnoozeIfCurrent(second))
        assertTrue(f.store.commitSnoozeIfCurrent(second,201_000))
        fire(f,300_000)
        val firstReport=dismissAndReport(f,301_000)
        assertEquals(2,firstReport.snoozeCount)
        assertTrue(HttpUrlConnectionBridgeTransport.encodeReport(firstReport).contains("\"snooze_count\":2"))
        assertTrue(f.store.markDismissedIfCurrent(f.id,1,302_000))
        f.reporter.reportAlarmState(f.store.getAlarm(f.id)!!,AlarmEventType.DISMISSED)
        val retry=f.outbox.pending(100).single{it.report.alarmId==f.id&&it.report.state==DeviceReportState.DISMISSED}.report
        assertEquals(firstReport.acknowledgementId,retry.acknowledgementId)
        assertEquals(firstReport.sourceEventSequence,retry.sourceEventSequence)
        assertEquals(2,retry.snoozeCount)
        assertEquals(1,f.store.listEvents(f.id,30).count{it.type==AlarmEventType.DISMISSED})
    }

    @Test fun legacyDismissalWithoutCountRemainsUnknown(){
        val legacy=AlarmEvent(1,"legacy",1,AlarmEventType.DISMISSED,100_000,null)
        val mapped=legacy.toDeviceLifecycle()!!
        assertEquals(DeviceReportState.DISMISSED,mapped.state)
        assertNull(mapped.snoozeCount)
        val body=HttpUrlConnectionBridgeTransport.encodeReport(DeviceReportEnvelope("ack","legacy",1,mapped.state,100_000,snoozeCount=mapped.snoozeCount))
        assertFalse(body.contains("\"snooze_count\""))
    }

    @Test fun localStatsAverageCompletedEpisodesAndExcludeLegacyUnknown(){
        val immediate=fixture();newArmed(immediate,9_000_000);fire(immediate,9_000_000)
        dismissAndReport(immediate,9_001_000)

        val twice=fixture();newArmed(twice,10_000_000);fire(twice,10_000_000)
        val first=PendingSnooze(twice.id,1,10_100_000,5,10_001_000)
        assertTrue(twice.store.beginSnoozeIfCurrent(first));assertTrue(twice.store.commitSnoozeIfCurrent(first,10_001_000))
        fire(twice,10_100_000)
        val second=PendingSnooze(twice.id,1,10_200_000,5,10_101_000)
        assertTrue(twice.store.beginSnoozeIfCurrent(second));assertTrue(twice.store.commitSnoozeIfCurrent(second,10_101_000))
        fire(twice,10_200_000);dismissAndReport(twice,10_201_000)

        val legacy=fixture();newArmed(legacy,11_000_000);fire(legacy,11_000_000)
        AlarmDatabase.get(RuntimeEnvironment.getApplication()).writableDatabase.execSQL(
            "INSERT INTO alarm_events(alarm_id,revision,event_type,at_epoch_ms,detail) VALUES(?,1,'DISMISSED',11001000,NULL)",
            arrayOf(legacy.id)
        )
        val stats=ActivityRepository(RuntimeEnvironment.getApplication(),null)
            .stats(ActivityQuery(9_000_000,12_000_000)).first!!
        assertEquals(1.0,stats.metrics["mean_snoozes_per_fired"]?.value!!,0.001)
        assertEquals(1.0,stats.metrics["median_snoozes_per_fired"]?.value!!,0.001)
        assertEquals(2L,stats.metrics["mean_snoozes_per_fired"]?.sampleN)
        assertEquals(3L,stats.metrics["mean_snoozes_per_fired"]?.denominatorN)
        assertEquals(1L,stats.metrics["mean_snoozes_per_fired"]?.unknownN)
        assertEquals(1.0,stats.metrics["dismissals_immediate"]?.value!!,0.001)
        assertEquals(1.0,stats.metrics["dismissals_snoozed"]?.value!!,0.001)
        assertEquals(1.0,stats.metrics["dismissals_unknown"]?.value!!,0.001)
    }

    @Test fun localStatsTreatTwoRevisionsOfOneAlarmAsSeparateFiredEpisodes(){
        val f=fixture();newArmed(f,20_000_000);fire(f,20_000_000)
        dismissAndReport(f,20_001_000)

        val second=f.store.persistSchedule(
            ScheduleAlarmCommand(f.id,2,21_000_000,"UTC","Test",AlarmMode.VIBRATE,null),20_002_000
        )
        assertEquals(SchedulePersistOutcome.NEW,second.outcome)
        assertTrue(f.store.markArmed(f.id,2,20_003_000))
        assertEquals(FireDecision.ALLOW,f.store.markFiredIfCurrent(f.id,2,21_000_000))
        val firstSnooze=PendingSnooze(f.id,2,21_100_000,5,21_001_000)
        assertTrue(f.store.beginSnoozeIfCurrent(firstSnooze))
        assertTrue(f.store.commitSnoozeIfCurrent(firstSnooze,21_001_000))
        assertEquals(FireDecision.ALLOW,f.store.markFiredIfCurrent(f.id,2,21_100_000))
        val secondSnooze=PendingSnooze(f.id,2,21_200_000,5,21_101_000)
        assertTrue(f.store.beginSnoozeIfCurrent(secondSnooze))
        assertTrue(f.store.commitSnoozeIfCurrent(secondSnooze,21_101_000))
        assertEquals(FireDecision.ALLOW,f.store.markFiredIfCurrent(f.id,2,21_200_000))
        assertTrue(f.store.markDismissedIfCurrent(f.id,2,21_201_000))

        val stats=ActivityRepository(RuntimeEnvironment.getApplication(),null)
            .stats(ActivityQuery(20_000_000,22_000_000)).first!!
        val mean=stats.metrics["mean_snoozes_per_fired"]!!
        assertEquals(1.0,mean.value!!,0.001)
        assertEquals(2L,mean.sampleN)
        assertEquals(2L,mean.denominatorN)
        assertEquals(0L,mean.unknownN)
        assertEquals(1.0,stats.metrics["median_snoozes_per_fired"]?.value!!,0.001)
    }
}
