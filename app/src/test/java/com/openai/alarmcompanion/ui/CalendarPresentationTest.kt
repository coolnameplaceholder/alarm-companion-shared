package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ExecutionHorizon
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarPresentationTest{
    private val zone=ZoneId.of("America/New_York")
    private val base=LocalDate.of(2026,9,27)
    private fun item(id:String,start:Long,end:Long,source:ControlItemSource=ControlItemSource.CALENDAR,mode:AlarmMode?=null)=ControlCenterItem(id,id,start,end,source,alarmId=if(source==ControlItemSource.CALENDAR)null else id,mode=mode)

    @Test fun weekWindowHasSevenVisibleDaysAndBoundedPrefetch(){
        val window=CalendarWindows.forMode(ControlViewMode.WEEK,base,zone);assertEquals(7*86_400_000L,window.visibleTo-window.visibleFrom);assertTrue(window.fetchTo-window.fetchFrom<=93L*86_400_000L)
    }
    @Test fun monthGridAlwaysHasSixWeeksStartingSunday(){
        val days=CalendarWindows.monthGrid(YearMonth.of(2085,3));assertEquals(42,days.size);assertEquals(java.time.DayOfWeek.SUNDAY,days.first().dayOfWeek);assertEquals(java.time.DayOfWeek.SATURDAY,days.last().dayOfWeek)
    }
    @Test fun hundredYearJumpIsDirectAndBounded(){
        val target=CalendarWindows.maximumDate(base);assertEquals(2126,target.year);val window=CalendarWindows.forMode(ControlViewMode.MONTH,target,zone);assertTrue(window.fetchTo-window.fetchFrom<60L*86_400_000L)
    }
    @Test fun overlapLayoutUsesSeparateLanes(){
        val minute=60_000L;val a=item("a",minute,3*minute);val b=item("b",2*minute,4*minute);val c=item("c",5*minute,6*minute);val lanes=CalendarLayoutLogic.overlapping(listOf(a,b,c));assertEquals(2,lanes.first{it.item==a}.laneCount);assertEquals(2,lanes.first{it.item==b}.laneCount);assertEquals(1,lanes.first{it.item==c}.laneCount)
    }
    @Test fun nearbyPointRemindersUseSeparateVisualLanes(){
        val minute=60_000L;val first=item("r1",12*60*minute,12*60*minute,ControlItemSource.ALARM_COMPANION);val second=item("r2",(12*60+10)*minute,(12*60+10)*minute,ControlItemSource.ALARM_COMPANION)
        val lanes=CalendarLayoutLogic.overlapping(listOf(first,second),23);assertEquals(2,lanes.first{it.item==first}.laneCount);assertEquals(2,lanes.first{it.item==second}.laneCount)
    }
    @Test fun filtersAreSemanticAndNeverMutateItems(){
        val event=item("event",100,200);val reminder=item("reminder",100,200,ControlItemSource.ALARM_COMPANION,AlarmMode.URGENT);val hidden=VisibilityFilters(events=true,reminders=false)
        assertTrue(ControlCenterLogic.visible(event,hidden));assertFalse(ControlCenterLogic.visible(reminder,hidden));assertEquals(AlarmMode.URGENT,reminder.mode)
    }
    @Test fun alertFiltersDistinguishEveryPolicy(){
        fun visible(mode:AlarmMode,filters:VisibilityFilters)=ControlCenterLogic.visible(item(mode.name,100,200,ControlItemSource.ALARM_COMPANION,mode),filters)
        assertFalse(visible(AlarmMode.URGENT,VisibilityFilters(urgent=false)));assertFalse(visible(AlarmMode.GENTLE,VisibilityFilters(gentle=false)));assertFalse(visible(AlarmMode.VIBRATE,VisibilityFilters(vibrate=false)));assertFalse(visible(AlarmMode.NONE,VisibilityFilters(none=false)))
    }
    @Test fun semanticColorsPreserveEntityIdentityWhilePriorityHeatProgresses(){
        val p=SemanticPalette(1,2,3,4);val event=item("e",1,2);val reminder=item("r",1,2,ControlItemSource.ALARM_COMPANION,AlarmMode.GENTLE)
        assertEquals(1,p.color(event));assertEquals(2,p.color(reminder));assertTrue(p.priorityStrokeDp(2)>p.priorityStrokeDp(1));assertTrue(p.priorityAccent(2)!=p.priorityAccent(1));assertEquals("High urgency",p.priorityDescription(2));assertEquals("Low urgency",p.priorityDescription(1))
    }
    @Test fun sundayWeekBoundarySurvivesSaturdayAndDst(){
        val saturday=LocalDate.of(2026,10,31);val sunday=LocalDate.of(2026,11,1)
        val first=CalendarWindows.forMode(ControlViewMode.WEEK,saturday,zone);val second=CalendarWindows.forMode(ControlViewMode.WEEK,sunday,zone)
        assertTrue(first.visibleFrom<second.visibleFrom);assertEquals(sunday.atStartOfDay(zone).toInstant().toEpochMilli(),second.visibleFrom)
    }
    @Test fun septemberTwentyEighthBelongsToSundayFirstSeptemberTwentySeventhWeek(){
        val window=CalendarWindows.forMode(ControlViewMode.WEEK,LocalDate.of(2026,9,28),zone)
        assertEquals(LocalDate.of(2026,9,27).atStartOfDay(zone).toInstant().toEpochMilli(),window.visibleFrom)
        assertEquals(LocalDate.of(2026,10,4).atStartOfDay(zone).toInstant().toEpochMilli(),window.visibleTo)
    }
    @Test fun recurrenceAndPriorityFiltersAreIndependent(){
        val one=item("one",100,200,ControlItemSource.ALARM_COMPANION,AlarmMode.VIBRATE).copy(priorityLevel=2)
        val recurring=one.copy(stableId="series",seriesId="s",mode=AlarmMode.URGENT,priorityLevel=1)
        assertFalse(ControlCenterLogic.visible(one,VisibilityFilters(oneTime=false)))
        assertFalse(ControlCenterLogic.visible(recurring,VisibilityFilters(priorityHigh=false)))
        assertTrue(ControlCenterLogic.visible(recurring,VisibilityFilters(priorityNormal=false)))
        assertFalse(ControlCenterLogic.visible(one,VisibilityFilters(urgencyNone=false)))
        assertTrue(ControlCenterLogic.visible(one,VisibilityFilters(priorityHigh=false,priorityNormal=false)))
    }
    @Test fun creationDraftEncodesRecurringForms(){
        fun draft(choice:RecurrenceChoice)=CreationDraft(CreationKind.REMINDER,"Test",base,LocalTime.NOON,60,false,choice,2,listOf(1,3),base.plusYears(1),AlarmMode.NONE,0,zone.id,null,null,null)
        assertTrue(draft(RecurrenceChoice.DAILY).rrule()!!.startsWith("FREQ=DAILY"));assertTrue(draft(RecurrenceChoice.WEEKLY).rrule()!!.contains("BYDAY=MO,WE"));assertTrue(draft(RecurrenceChoice.EVERY_N_WEEKS).rrule()!!.contains("INTERVAL=2"));assertTrue(draft(RecurrenceChoice.MONTHLY).rrule()!!.contains("BYMONTHDAY=27"));assertTrue(draft(RecurrenceChoice.EVERY_N_MONTHS).rrule()!!.contains("INTERVAL=2"));assertTrue(draft(RecurrenceChoice.YEARLY).rrule()!!.contains("FREQ=YEARLY"));assertTrue(draft(RecurrenceChoice.DAILY).rrule()!!.contains("UNTIL="))
    }
    @Test fun allDayCreationUsesCalendarProviderUtcBoundaries(){
        val draft=CreationDraft(CreationKind.EVENT,"All day",base,LocalTime.NOON,60,true,RecurrenceChoice.NONE,1,emptyList(),null,AlarmMode.NONE,0,zone.id,1,null,null)
        assertEquals(base.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli(),draft.startEpochMs);assertEquals(86_400_000L,draft.endEpochMs-draft.startEpochMs)
    }
    @Test fun farFutureReminderIsOutsideExecutionHorizon(){
        val now=base.atStartOfDay(zone).toInstant().toEpochMilli();val far=base.plusYears(55).atTime(9,0).atZone(zone).toInstant().toEpochMilli();assertFalse(ExecutionHorizon.shouldArmNow(far,now));assertTrue(ExecutionHorizon.shouldArmNow(base.plusDays(29).atTime(9,0).atZone(zone).toInstant().toEpochMilli(),now))
    }
    @Test fun quietTestModeNeverSelectsAudibleProfileImplicitly(){
        assertEquals(AlarmMode.SILENT,QuietTestPolicy.mode(AlarmMode.URGENT,true,false));assertEquals(AlarmMode.SILENT,QuietTestPolicy.mode(AlarmMode.GENTLE,true,false));assertEquals(AlarmMode.VIBRATE,QuietTestPolicy.mode(AlarmMode.VIBRATE,true,false));assertEquals(AlarmMode.URGENT,QuietTestPolicy.mode(AlarmMode.URGENT,true,true))
    }
}
