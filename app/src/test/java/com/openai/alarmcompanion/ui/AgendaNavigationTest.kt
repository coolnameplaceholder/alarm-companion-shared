package com.openai.alarmcompanion.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import com.openai.alarmcompanion.core.AlarmMode
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Attached screens with synthetic canonical rows; no pairing or handset access. */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,qualifiers="w840dp-h800dp-mdpi")
class AgendaNavigationTest {
    private val selected=LocalDate.now().plusWeeks(2)
    private fun get(a:MainActivity,n:String)=a.javaClass.getDeclaredField(n).apply{isAccessible=true}.get(a)
    private fun set(a:MainActivity,n:String,v:Any?)=a.javaClass.getDeclaredField(n).apply{isAccessible=true}.set(a,v)
    private fun rows(a:MainActivity)=get(a,"agenda") as LinearLayout
    private fun scroll(a:MainActivity)=get(a,"agendaScroll") as ScrollView
    private fun children(a:MainActivity)=(0 until rows(a).childCount).map(rows(a)::getChildAt)
    private fun select(a:MainActivity,mode:ControlViewMode){a.javaClass.getDeclaredMethod("selectView",ControlViewMode::class.java).apply{isAccessible=true}.invoke(a,mode)}
    private fun settle(a:MainActivity,width:Int=840){
        repeat(3){
            shadowOf(Looper.getMainLooper()).idle()
            a.window.decorView.apply{
                measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY))
                layout(0,0,width,800)
            }
        }
    }
    private fun fixtures(from:Int=-90,to:Int=90)=(from..to).map{offset->
        val ms=selected.plusDays(offset.toLong()).atTime(12,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        ControlCenterItem("fixture:$offset","Fixture $offset",ms,ms,ControlItemSource.ALARM_COMPANION,mode=AlarmMode.NONE)
    }
    private fun render(a:MainActivity,items:List<ControlCenterItem>,updating:Boolean=false){
        val window=a.javaClass.getDeclaredMethod("currentWindow").apply{isAccessible=true}.invoke(a) as CalendarWindow
        val snapshot=ControlCenterSnapshot(items.filter{it.startEpochMs in window.fetchFrom until window.fetchTo},false,true,updating)
        a.javaClass.getDeclaredMethod("render",ControlCenterSnapshot::class.java).apply{isAccessible=true}.invoke(a,snapshot)
    }
    private fun withScreen(width:Int=840,block:(MainActivity)->Unit){
        RuntimeEnvironment.setQualifiers("w${width}dp-h800dp-mdpi")
        val controller=Robolectric.buildActivity(MainActivity::class.java).setup().visible()
        try{
            val a=controller.get()
            // Isolate all refresh IO: fixture snapshots exercise the actual UI.
            set(a,"destroyedForRefresh",true);settle(a,width);block(a)
        }finally{controller.pause().stop().destroy()}
    }
    private fun enter(a:MainActivity,from:ControlViewMode,width:Int=840){
        select(a,from);set(a,"selectedDate",selected);render(a,fixtures());settle(a,width)
        select(a,ControlViewMode.AGENDA);render(a,fixtures());settle(a,width)
    }

    @Test fun weekAndDailyOpenAtSelectedDayWithEarlierAndLaterItemsScrollable(){
        for(width in listOf(360,840))for(mode in listOf(ControlViewMode.WEEK,ControlViewMode.DAILY))withScreen(width){a->
            enter(a,mode,width)
            val day=children(a).single{it.tag==selected}
            assertEquals("Entry is the selected day, not the beginning of the query",day.top,scroll(a).scrollY)
            assertTrue(scroll(a).canScrollVertically(-1));assertTrue(scroll(a).canScrollVertically(1))
            assertTrue(children(a).any{it.tag=="fixture:-7"})
            scroll(a).scrollTo(0,children(a).single{it.tag==selected.minusWeeks(1)}.top)
            assertEquals(selected.minusWeeks(1),get(a,"visibleAgendaDate"))
            select(a,mode);settle(a,width)
            assertEquals(selected.minusWeeks(1),get(a,"selectedDate"))
        }
    }

    @Test fun prependedRemoteRowsKeepVisibleItemAndOffsetInsteadOfRawScrollPixels(){
        withScreen{a->
            enter(a,ControlViewMode.WEEK)
            val card=children(a).single{it.tag=="fixture:2"}
            scroll(a).scrollTo(0,card.top+12)
            render(a,fixtures().map{if(it.stableId=="fixture:-2")it.copy(title="Long updated fixture ".repeat(12))else it})
            settle(a)
            assertEquals(-12,children(a).single{it.tag=="fixture:2"}.top-scroll(a).scrollY)
        }
    }

    @Test fun localThenRemoteEntryStillTargetsTheSelectedDayAndTodayOverridesPendingFocus(){
        withScreen{a->
            set(a,"selectedDate",selected);render(a,fixtures());settle(a)
            select(a,ControlViewMode.AGENDA)
            render(a,fixtures(5,20),true);settle(a)
            render(a,fixtures());settle(a)
            assertEquals(children(a).single{it.tag==selected}.top,scroll(a).scrollY)
            a.goToday();render(a,fixtures());settle(a)
            assertEquals(LocalDate.now(),get(a,"selectedDate"))
            assertEquals(children(a).single{it.tag==LocalDate.now()}.top,scroll(a).scrollY)
        }
    }

    @Test fun returningToSparseAgendaRecomputesVisibleDateEvenWhenScrollRemainsZero(){
        withScreen{a->
            enter(a,ControlViewMode.WEEK)
            scroll(a).scrollTo(0,children(a).single{it.tag==selected.minusWeeks(1)}.top)
            select(a,ControlViewMode.WEEK)
            set(a,"selectedDate",selected.plusWeeks(1));render(a,fixtures());settle(a)
            select(a,ControlViewMode.AGENDA);render(a,fixtures(7,7));settle(a)
            assertEquals(0,scroll(a).scrollY)
            assertEquals(selected.plusWeeks(1),get(a,"visibleAgendaDate"))
            render(a,emptyList());settle(a)
            assertNull(get(a,"visibleAgendaDate"))
            render(a,fixtures(7,7));settle(a)
            select(a,ControlViewMode.WEEK)
            assertEquals(selected.plusWeeks(1),get(a,"selectedDate"))
        }
    }

    @Test fun laterEdgePagesForwardAndVisibleDateSurvivesSavingAndUnfolding(){
        withScreen(360){a->
            enter(a,ControlViewMode.DAILY,360)
            scroll(a).scrollTo(0,rows(a).height)
            val center=get(a,"selectedDate") as LocalDate
            val s=scroll(a)
            for((action,y) in listOf(MotionEvent.ACTION_DOWN to 360f,MotionEvent.ACTION_MOVE to 220f,MotionEvent.ACTION_UP to 180f)){
                val e=MotionEvent.obtain(0,10L+action,action,160f,y,0)
                try{s.dispatchTouchEvent(e)}finally{e.recycle()}
            }
            settle(a,360);render(a,fixtures());settle(a,360)
            assertEquals(center.plusDays(30),get(a,"selectedDate"))
            assertTrue(children(a).any{it.tag=="fixture:45"})
            val visible=get(a,"visibleAgendaDate") as LocalDate
            assertNotEquals(center.plusDays(30),visible)
            val state=Bundle()
            a.javaClass.getDeclaredMethod("onSaveInstanceState",Bundle::class.java).apply{isAccessible=true}.invoke(a,state)
            assertEquals(visible.toString(),state.getString("selected_date"))
            RuntimeEnvironment.setQualifiers("w840dp-h800dp-mdpi")
            settle(a,840);render(a,fixtures());settle(a,840)
            assertEquals(ControlViewMode.WEEK,get(a,"viewMode"))
            assertEquals(visible,get(a,"selectedDate"))
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) fun captureActualAgendaEntryAndEarlierRows(){
        for(width in listOf(360,840))withScreen(width){a->
            enter(a,ControlViewMode.WEEK,width)
            fun capture(name:String){
                val root=a.window.decorView
                val bitmap=Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                val file=java.io.File("build/reports/calendar-render/agenda-followup-$width-$name.png")
                file.parentFile?.mkdirs();file.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()
            }
            capture("selected")
            scroll(a).scrollTo(0,children(a).single{it.tag==selected.minusWeeks(1)}.top)
            capture("earlier")
        }
    }

    @Test fun edgeScrollLoadsAdjacentBoundedRangesWithoutMovingTheAnchorOrMutatingFilters(){
        withScreen{a->
            enter(a,ControlViewMode.WEEK)
            val filters=VisibilityFilters(gentle=false);set(a,"filters",filters)
            scroll(a).scrollTo(0,0)
            val anchor=children(a).first().tag
            val oldCenter=get(a,"selectedDate") as LocalDate
            // A real pull at the top, not a direct call to the paging helper.
            val s=scroll(a)
            for((action,y) in listOf(MotionEvent.ACTION_DOWN to 120f,MotionEvent.ACTION_MOVE to 230f,MotionEvent.ACTION_UP to 260f)){
                val e=MotionEvent.obtain(0,10L+action,action,400f,y,0)
                try{s.dispatchTouchEvent(e)}finally{e.recycle()}
            }
            settle(a);render(a,fixtures());settle(a)
            assertEquals(oldCenter.minusDays(30),get(a,"selectedDate"))
            assertEquals(0,children(a).single{it.tag==anchor}.top-scroll(a).scrollY)
            assertTrue(children(a).any{it.tag=="fixture:-45"})
            assertEquals(filters,get(a,"filters"))
            val window=a.javaClass.getDeclaredMethod("currentWindow").apply{isAccessible=true}.invoke(a) as CalendarWindow
            assertTrue(window.fetchTo-window.fetchFrom<=93L*86_400_000L)
            // Programmatic restoration/refresh never chains more requests.
            render(a,fixtures());settle(a);assertEquals(oldCenter.minusDays(30),get(a,"selectedDate"))
        }
    }

    @Test fun agendaBoundsIncludeBothDirectionsAcrossDstAndDirectFarFutureJumps(){
        val zone=ZoneId.of("America/New_York")
        for(date in listOf(LocalDate.of(2026,3,8),LocalDate.of(2026,11,1),LocalDate.of(2126,1,1))){
            val w=CalendarWindows.forMode(ControlViewMode.AGENDA,date,zone)
            assertEquals(date.minusDays(30).atStartOfDay(zone).toInstant().toEpochMilli(),w.visibleFrom)
            assertEquals(date.plusDays(30).atStartOfDay(zone).toInstant().toEpochMilli(),w.visibleTo)
            assertTrue(w.fetchTo-w.fetchFrom<=93L*86_400_000L)
        }
    }
}
