package com.openai.alarmcompanion.ui

import android.app.Application
import android.os.Bundle
import android.view.View
import java.time.LocalDate
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real view/Activity state, isolated from the handset, pairing and production. */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,qualifiers="w360dp-h800dp-mdpi")
class CalendarNavigationCorrectionsTest {
    private fun size(view:View,width:Int,height:Int=720){
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        view.layout(0,0,width,height)
    }
    private fun field(target:Any,name:String)=target.javaClass.getDeclaredField(name).apply{isAccessible=true}
    private fun get(a:MainActivity,name:String)=field(a,name).get(a)
    private fun set(a:MainActivity,name:String,value:Any?)=field(a,name).set(a,value)
    private fun render(a:MainActivity){a.javaClass.getDeclaredMethod("renderCurrentLocal").apply{isAccessible=true}.invoke(a)}
    private fun build(a:MainActivity,wide:Boolean){
        val root=a.javaClass.getDeclaredMethod("buildScreen",Boolean::class.javaPrimitiveType).apply{isAccessible=true}.invoke(a,wide) as View
        a.setContentView(root);render(a)
    }
    private fun layoutCalendar(a:MainActivity,width:Int){
        (get(a,"linkedWeekLayout") as? LinkedWeekLayout)?.let{size(it,width)}
        (get(a,"dailyCalendarView") as? DailyCalendarView)?.let{size(it,width)}
        (get(a,"monthCalendarView") as? MonthCalendarView)?.let{size(it,width)}
    }
    private fun assertToday(a:MainActivity,now:ZonedDateTime,width:Int,layout:Boolean=true){
        if(layout)layoutCalendar(a,width)
        assertEquals(now.toLocalDate(),get(a,"selectedDate"))
        val linked=get(a,"linkedWeekLayout") as? LinkedWeekLayout
        val daily=linked?.daily?:get(a,"dailyCalendarView") as? DailyCalendarView
        if(daily!=null){
            val viewport=daily.visibleWindow()
            assertEquals(now.toLocalDate(),daily.weekStart.plusDays(viewport.day.toLong()))
            assertEquals(now.toLocalDate(),daily.selectedDate)
            val minute=now.hour*60f+now.minute
            assertTrue("Today time $minute must be visible: $viewport",minute>=viewport.startMinute-.1f&&minute<=viewport.endMinute+.1f)
            if(linked!=null){assertEquals(now.toLocalDate(),linked.overview.selectedDate);assertEquals(viewport,linked.overview.lensWindow)}
        }
        (get(a,"monthCalendarView") as? MonthCalendarView)?.let{assertEquals(java.time.YearMonth.from(now),it.month);assertEquals(now.toLocalDate(),it.selectedDate)}
    }

    @Test fun todayWinsOverSavedViewportInEveryModeWithoutChangingFiltersOrMode(){
        for(width in listOf(360,840))for(mode in ControlViewMode.entries){
            RuntimeEnvironment.setQualifiers("w${width}dp-h800dp-mdpi")
            val app=RuntimeEnvironment.getApplication()
            app.getSharedPreferences("week_lens_v1",0).edit().putFloat("hour_dp",144f).putFloat("scroll_px",20f*144f).putInt("day_offset",6).putBoolean("magnifier_zoom_v2",true).commit()
            val controller=Robolectric.buildActivity(MainActivity::class.java).create()
            val a=controller.get()
            val filters=VisibilityFilters(events=false,recurring=false)
            set(a,"filters",filters);set(a,"viewMode",mode);set(a,"selectedDate",LocalDate.of(2035,12,29));render(a);layoutCalendar(a,width)
            // Actual viewport diverges from cached selection after scroll/seeker movement.
            (get(a,"linkedWeekLayout") as? LinkedWeekLayout)?.daily?.moveWindow(6,1250f)
            (get(a,"dailyCalendarView") as? DailyCalendarView)?.moveWindow(5,1200f)
            set(a,"visibleAgendaDate",LocalDate.of(2036,1,2))
            val now=ZonedDateTime.parse("2026-11-01T14:35:00-05:00[America/New_York]")
            a.goToday(now);assertToday(a,now,width)
            assertEquals(mode,get(a,"viewMode"));assertEquals(filters,get(a,"filters"))
            // A refresh/re-render must not resurrect the old persisted day/time.
            render(a);assertToday(a,now,width)
            assertNull(get(a,"visibleAgendaDate"))
            controller.destroy()
        }
    }

    @Test fun todayRemainsCorrectAtMidnightSundayNewYearAndDstBoundaries(){
        val controller=Robolectric.buildActivity(MainActivity::class.java).create();val a=controller.get()
        for(stamp in listOf("2026-10-31T23:59:00-04:00[America/New_York]","2026-11-01T00:01:00-04:00[America/New_York]",
            "2026-11-01T01:30:00-04:00[America/New_York]","2026-11-01T01:30:00-05:00[America/New_York]","2027-01-01T00:01:00-05:00[America/New_York]")){
            val now=ZonedDateTime.parse(stamp);a.goToday(now);assertToday(a,now,360)
        }
        controller.destroy()
    }

    @Test fun wideEntryDefaultsToCombinedButDoesNotOverrideIntentionalNavigation(){
        RuntimeEnvironment.setQualifiers("w840dp-h800dp-mdpi")
        val controller=Robolectric.buildActivity(MainActivity::class.java).create();val a=controller.get()
        assertEquals(ControlViewMode.WEEK,get(a,"viewMode"));assertNotNull(get(a,"linkedWeekLayout"))
        for(mode in listOf(ControlViewMode.AGENDA,ControlViewMode.MONTH,ControlViewMode.DAILY)){
            set(a,"viewMode",mode);build(a,true)
            assertEquals(mode,get(a,"viewMode"))
        }
        val date=LocalDate.of(2027,2,15);val filters=VisibilityFilters(reminders=false)
        set(a,"selectedDate",date);set(a,"filters",filters)
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi");build(a,false)
        set(a,"viewMode",ControlViewMode.MONTH);render(a)
        RuntimeEnvironment.setQualifiers("w840dp-h800dp-mdpi");build(a,true)
        assertEquals(ControlViewMode.WEEK,get(a,"viewMode"));assertNotNull(get(a,"linkedWeekLayout"))
        assertEquals(date,get(a,"selectedDate"));assertEquals(filters,get(a,"filters"))
        size(get(a,"linkedWeekLayout") as LinkedWeekLayout,840)
        assertEquals(420,(get(a,"linkedWeekLayout") as LinkedWeekLayout).overview.width)
        // Same-wide recreation preserves a deliberate layout; narrow→wide recreation defaults.
        val state=Bundle();controller.saveInstanceState(state);state.putString("view_mode",ControlViewMode.MONTH.name)
        controller.destroy()
        val restored=Robolectric.buildActivity(MainActivity::class.java).create(state)
        assertEquals(ControlViewMode.MONTH,get(restored.get(),"viewMode"));restored.destroy()
        state.putBoolean("wide_layout",false)
        val unfolded=Robolectric.buildActivity(MainActivity::class.java).create(state)
        assertEquals(ControlViewMode.WEEK,get(unfolded.get(),"viewMode"));unfolded.destroy()
    }

    @Test fun linkedTodaySurvivesResizeAndOwnershipSwitchWithoutMovingTheDate(){
        val context=RuntimeEnvironment.getApplication();val date=LocalDate.of(2026,11,1)
        val linked=LinkedWeekLayout(context).apply{weekStart=date;selectedDate=date}
        // Exercise navigation before the initial measurement: the original failure.
        linked.focusDate(date,true,875f);size(linked,840)
        for(width in listOf(360,840,450,840)){
            size(linked,width);linked.setDailyInteraction(!linked.dailyInteractionActive)
            assertEquals(date,linked.selectedDate);assertEquals(date,linked.overview.selectedDate)
            assertEquals(0,linked.daily.visibleWindow().day)
            val w=linked.daily.visibleWindow();assertTrue(875f in w.startMinute..w.endMinute)
        }
    }

    @Test fun todayButtonWorksAfterViewSwitchAndSwipeNavigation(){
        RuntimeEnvironment.setQualifiers("w840dp-h800dp-mdpi")
        val controller=Robolectric.buildActivity(MainActivity::class.java).create();val a=controller.get()
        val select=a.javaClass.getDeclaredMethod("selectView",ControlViewMode::class.java).apply{isAccessible=true}
        val swipe=a.javaClass.getDeclaredMethod("swipeView",Int::class.javaPrimitiveType).apply{isAccessible=true}
        val filters=VisibilityFilters(gentle=false);set(a,"filters",filters)
        for(mode in ControlViewMode.entries){
            select.invoke(a,mode)
            set(a,"selectedDate",LocalDate.of(2035,12,29));render(a);layoutCalendar(a,840)
            (get(a,"dailyCalendarView") as? DailyCalendarView)?.let{daily->
                daily.moveWindow(2,1230f)
                assertEquals(daily.weekStart.plusDays(2),get(a,"selectedDate"))
            }
            if(mode==ControlViewMode.AGENDA){
                set(a,"visibleAgendaDate",LocalDate.of(2036,1,2));swipe.invoke(a,1)
                assertEquals(LocalDate.of(2036,1,2),get(a,"selectedDate"))
            }
            val before=get(a,"viewMode");val now=ZonedDateTime.now()
            assertTrue((get(a,"todayButton") as View).performClick())
            assertToday(a,now,840)
            assertEquals(before,get(a,"viewMode"));assertEquals(filters,get(a,"filters"))
        }
        controller.destroy()
    }

    @Test fun attachedTodayButtonCannotRestoreTheRetiringCalendarsDateDuringDetach(){
        // setup/visible attaches the real hierarchy: create() alone never invokes
        // the retiring LinkedWeekLayout's viewport-save callback during removal.
        for((width,mode) in listOf(360 to ControlViewMode.DAILY,840 to ControlViewMode.WEEK,840 to ControlViewMode.DAILY)){
            RuntimeEnvironment.setQualifiers("w${width}dp-h800dp-mdpi")
            val controller=Robolectric.buildActivity(MainActivity::class.java).setup().visible()
            val a=controller.get()
            try{
                if(get(a,"viewMode")!=mode){
                    a.javaClass.getDeclaredMethod("selectView",ControlViewMode::class.java).apply{isAccessible=true}.invoke(a,mode)
                }
                fun settleAttachedLayout(){
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    size(a.window.decorView,width,800)
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    size(a.window.decorView,width,800)
                }
                settleAttachedLayout()
                val retiringLinked=get(a,"linkedWeekLayout") as? LinkedWeekLayout
                val retiringDaily=retiringLinked?.daily?:get(a,"dailyCalendarView") as DailyCalendarView
                assertTrue("Calendar must be attached to exercise detach callbacks",retiringDaily.isAttachedToWindow)
                val today=LocalDate.now()
                val friday=retiringDaily.weekStart.plusDays(5)
                val otherDay=if(friday!=today)5 else 6
                retiringDaily.moveWindow(otherDay,20f*60f)
                assertEquals(retiringDaily.weekStart.plusDays(otherDay.toLong()),get(a,"selectedDate"))
                assertNotEquals(today,get(a,"selectedDate"))

                val now=ZonedDateTime.now()
                assertTrue((get(a,"todayButton") as View).performClick())
                settleAttachedLayout()
                assertFalse("Today must replace the old attached calendar",retiringDaily.isAttachedToWindow)
                assertToday(a,now,width,layout=false)
                val currentLinked=get(a,"linkedWeekLayout") as? LinkedWeekLayout
                if(currentLinked!=null){
                    assertEquals(today,currentLinked.selectedDate)
                    assertEquals(today,currentLinked.overview.selectedDate)
                    assertEquals(currentLinked.daily.visibleWindow(),currentLinked.overview.lensWindow)
                }
                assertEquals(mode,get(a,"viewMode"))
                // A later refresh detaches another hierarchy and must retain Today.
                render(a);settleAttachedLayout();assertToday(a,now,width,layout=false)
            }finally{controller.pause().stop().destroy()}
        }
    }

    @Test fun laterNavigationSupersedesUnmeasuredTodayFocus(){
        val sunday=LocalDate.of(2026,11,1)
        val daily=DailyCalendarView(RuntimeEnvironment.getApplication()).apply{weekStart=sunday}
        daily.focusDate(sunday,true,900f)
        daily.focusDate(sunday.plusDays(2))
        size(daily,420)
        assertEquals(sunday.plusDays(2),daily.selectedDate)
        assertEquals(2,daily.visibleWindow().day)
    }
}
