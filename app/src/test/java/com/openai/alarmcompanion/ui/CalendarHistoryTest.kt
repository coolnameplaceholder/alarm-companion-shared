package com.openai.alarmcompanion.ui

import android.app.Application
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import com.openai.alarmcompanion.reconcile.BridgeTransport
import com.openai.alarmcompanion.reconcile.DesiredAlarmSnapshot
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Real SQLite, synthetic calendar rows, no network, AlarmManager, or alarm output. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class CalendarHistoryTest {
    private val context get()=RuntimeEnvironment.getApplication()
    private val db get()=AlarmDatabase.get(context)
    private val store get()=SqliteAlarmStore(db)
    private val now=1_800_000_000_000L
    private val at=now-86_400_000L
    private val from=at-3_600_000L
    private val to=now+86_400_000L

    @Before fun clearSyntheticDatabase(){
        for(table in listOf("pending_snoozes","alarm_events","alarms","revision_heads"))
            db.writableDatabase.delete(table,null,null)
    }

    private fun seed(id:String,kind:ScheduleEntityKind=ScheduleEntityKind.REMINDER,
                     fire:Long=at,mode:AlarmMode=AlarmMode.SILENT,dismissed:Boolean=true):DesiredAlarmSnapshot {
        store.persistSchedule(ScheduleAlarmCommand(id,1,fire,"UTC","History fixture $id",mode,null,
            entityKind=kind,durationMinutes=if(kind==ScheduleEntityKind.EVENT)60 else 0),at-86_400_000L)
        if(mode!=AlarmMode.NONE){
            assertTrue(store.markArmed(id,1,at-1000))
            if(dismissed){
                assertEquals(FireDecision.ALLOW,store.markFiredIfCurrent(id,1,fire))
                assertTrue(store.markDismissedIfCurrent(id,1,fire+1000))
            }
        }
        return DesiredAlarmSnapshot(id,1,fire,"UTC","History fixture $id",mode,false,
            mapOf("entity_kind" to kind.name.lowercase(),"duration_minutes" to if(kind==ScheduleEntityKind.EVENT)"60" else "0"))
    }
    private fun loader(rows:List<DesiredAlarmSnapshot>?=null):ControlCenterLoader {
        val transport=Proxy.newProxyInstance(BridgeTransport::class.java.classLoader,arrayOf(BridgeTransport::class.java)){_,method,_->
            when(method.name){
                "fetchSchedule","searchSchedule"->rows?:error("fixture offline")
                else->error("Calendar must not mutate: ${method.name}")
            }
        } as BridgeTransport
        return ControlCenterLoader(context,store){transport}
    }

    @Test fun dismissedPastEventsAndRemindersSurviveLocalAndRemoteCalendarReads(){
        val desired=listOf(seed("event",ScheduleEntityKind.EVENT),seed("reminder"))
        val rowsBefore=desired.map{store.getAlarm(it.alarmId)}
        val historyBefore=desired.map{store.listEvents(it.alarmId)}
        val reader=loader(desired)
        for(snapshot in listOf(reader.localSnapshot(now,from,to),reader.refreshed(now,from,to))){
            assertEquals(setOf("event","reminder"),snapshot.items.map{it.alarmId}.toSet())
            assertTrue(snapshot.items.all{it.alarmState==AlarmState.DISMISSED&&!it.pending&&!it.snoozed})
            assertEquals(3_600_000L,snapshot.items.single{it.alarmId=="event"}.let{it.endEpochMs-it.startEpochMs})
            assertEquals(at,snapshot.items.single{it.alarmId=="reminder"}.endEpochMs)
        }
        assertEquals(rowsBefore,desired.map{store.getAlarm(it.alarmId)})
        assertEquals(historyBefore,desired.map{store.listEvents(it.alarmId)})
    }

    @Test fun offlineRefreshKeepsDismissedAndCalendarOnlyPastItems(){
        seed("dismissed");seed("calendar-only",ScheduleEntityKind.EVENT,mode=AlarmMode.NONE)
        val snapshot=loader().refreshed(now,from,to)
        assertFalse(snapshot.canonicalAvailable)
        assertEquals(setOf("dismissed","calendar-only"),snapshot.items.map{it.alarmId}.toSet())
        assertTrue(snapshot.items.none{it.pending})
    }

    @Test fun recurringDismissalAndSearchPreserveStableOccurrenceIdentity(){
        val previous=seed("occurrence-one").copy(metadata=mapOf("series_id" to "series-fixture","occurrence_local_date" to "2027-01-14"))
        val next=seed("occurrence-two",fire=now+1000,dismissed=false).copy(metadata=previous.metadata+mapOf("occurrence_local_date" to "2027-01-15"))
        val reader=loader(listOf(previous,next))
        for(items in listOf(reader.refreshed(now,from,to).items,reader.search("fixture"))){
            assertEquals(2,items.size)
            assertTrue(items.all{it.recurring&&it.seriesId=="series-fixture"})
            assertEquals(AlarmState.DISMISSED,items.single{it.alarmId==previous.alarmId}.alarmState)
            assertEquals(AlarmState.ARMED,items.single{it.alarmId==next.alarmId}.alarmState)
        }
    }

    @Test fun explicitCancellationIsNotRestoredLocallyRemotelyOrInSearch(){
        val canceled=seed("canceled")
        store.persistCancel(CancelAlarmCommand(canceled.alarmId,2,null),now)
        assertTrue(loader().localSnapshot(now,from,to).items.isEmpty())
        assertTrue(loader(listOf(canceled.copy(revision=2,canceled=true))).refreshed(now,from,to).items.isEmpty())
        // Also suppress a same-revision schedule response lagging local cancellation.
        assertTrue(loader(listOf(canceled.copy(revision=2))).search("fixture").isEmpty())
    }

    @Test fun newerCanonicalRescheduleDoesNotInheritOlderDismissal(){
        val old=seed("moved")
        val new=old.copy(revision=2,fireAtEpochMs=System.currentTimeMillis()+86_400_000L)
        val item=loader(listOf(new)).search("fixture").single()
        assertEquals(2L,item.revision)
        assertNull(item.alarmState)
        assertTrue(item.pending)
        assertFalse(item.snoozed)
        assertEquals(AlarmState.DISMISSED,store.getAlarm(old.alarmId)!!.state)
    }

    @Test fun historySurvivesDatabaseReopenAndNeverBecomesRearmOrWidgetCandidate(){
        seed("dismissed");seed("upcoming",fire=now+1000,dismissed=false)
        db.close()
        val snapshot=loader().localSnapshot(now,from,to)
        assertEquals(setOf("dismissed","upcoming"),snapshot.items.map{it.alarmId}.toSet())
        assertEquals(listOf("upcoming"),store.listVisibleFuture(now).map{it.alarmId})
        assertEquals(listOf("upcoming"),store.listFutureRearmCandidates(now).map{it.alarmId})
        assertEquals(listOf("upcoming"),store.listRecoveryCandidates().map{it.alarmId})
        assertTrue(store.listActiveOutputCandidates().isEmpty())
        assertEquals(FireDecision.REJECT_STATE,AlarmFirePolicy.evaluate(1,1,store.getAlarm("dismissed")!!.state,AlarmMode.SILENT).decision)
    }

    @Test fun calendarRangeExcludesOtherDatesAndStaleRevisionHeads(){
        seed("before",fire=from-1);seed("start",fire=from);seed("end",fire=to);seed("after",fire=to+1);seed("stale")
        db.writableDatabase.execSQL("UPDATE revision_heads SET highest_revision=2 WHERE alarm_id='stale'")
        assertEquals(listOf("start","end"),loader().localSnapshot(now,from,to).items.map{it.alarmId})
    }

    @Test(expected=IllegalArgumentException::class) fun calendarReadRemainsBounded(){
        store.listCalendarRange(at,at+94L*86_400_000L)
    }

    @Test fun remoteCanonicalTimeWinsOverRetainedLocalSnoozeTimeWithoutChangingEither(){
        val desired=seed("snoozed",dismissed=false)
        assertEquals(FireDecision.ALLOW,store.markFiredIfCurrent(desired.alarmId,1,at))
        val snooze=PendingSnooze(desired.alarmId,1,at+600_000,10,at+1000)
        assertTrue(store.beginSnoozeIfCurrent(snooze));assertTrue(store.commitSnoozeIfCurrent(snooze,at+1000))
        assertEquals(FireDecision.ALLOW,store.markFiredIfCurrent(desired.alarmId,1,snooze.fireAtEpochMs))
        assertTrue(store.markDismissedIfCurrent(desired.alarmId,1,snooze.fireAtEpochMs+1000))
        val record=store.getAlarm(desired.alarmId)
        val events=store.listEvents(desired.alarmId)
        val item=loader(listOf(desired)).refreshed(now,from,to).items.single()
        assertEquals(at,item.startEpochMs)
        assertEquals(AlarmState.DISMISSED,item.alarmState)
        assertFalse(item.snoozed)
        assertEquals(record,store.getAlarm(desired.alarmId));assertEquals(events,store.listEvents(desired.alarmId))
    }

    @Test fun emptyCanonicalResultDoesNotResurrectRemovedLocalEntries(){
        seed("old-local")
        assertTrue(loader(emptyList()).refreshed(now,from,to).items.isEmpty())
    }
}
