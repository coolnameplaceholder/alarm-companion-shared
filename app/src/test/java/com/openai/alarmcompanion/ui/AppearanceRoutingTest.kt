package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,qualifiers="w360dp-h800dp-mdpi")
class AppearanceRoutingTest {
    private val foldedSliders=setOf("Daily opacity slider","Daily blur slider","Week opacity slider","Week blur slider")
    private fun reset(){RuntimeEnvironment.getApplication().getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES,0).edit().clear().commit()}
    private fun all(view:View):List<View> = listOf(view)+if(view is ViewGroup)(0 until view.childCount).flatMap{all(view.getChildAt(it))}else emptyList()
    private fun size(view:View,width:Int,height:Int=720){
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        view.layout(0,0,width,height)
    }
    private fun slider(dialog:Dialog,description:String)=all(dialog.window!!.decorView).filterIsInstance<SeekBar>().single{it.contentDescription==description}
    private fun drag(dialog:Dialog,description:String,endX:Float=160f){
        val bar=slider(dialog,description);size(bar,320,48)
        for((action,x) in listOf(MotionEvent.ACTION_DOWN to 18f,MotionEvent.ACTION_MOVE to endX,MotionEvent.ACTION_UP to endX)){
            val event=MotionEvent.obtain(0,1,action,x,24f,0)
            try{bar.dispatchTouchEvent(event)}finally{event.recycle()}
        }
    }
    private fun button(activity:Activity,name:String)=all(activity.window.decorView).filterIsInstance<Button>().single{it.text.toString()==name}
    private fun descriptions(dialog:Dialog)=all(dialog.window!!.decorView).filterIsInstance<SeekBar>().map{it.contentDescription.toString()}.toSet()
    private fun mainField(activity:MainActivity,name:String)=MainActivity::class.java.getDeclaredField(name).apply{isAccessible=true}.get(activity)
    private fun render(activity:MainActivity){MainActivity::class.java.getDeclaredMethod("renderCurrentLocal").apply{isAccessible=true}.invoke(activity)}
    private fun settle(activity:Activity,width:Int){
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        size(activity.window.decorView,width,800)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        size(activity.window.decorView,width,800)
    }

    @Test fun foldedOpacityIncreasesFromTransparentToOpaqueAndBlurUsesTenthsOfDp(){
        reset()
        val controller=Robolectric.buildActivity(Activity::class.java).setup()
        val activity=controller.get()
        try{
            val store=FoldedLayerAppearancePreferences(activity)
            var updates=0
            val dialog=FoldedLayerAppearanceEditor.show(activity,CalendarAppearanceMode.DAILY){updates++}
            for(description in listOf("Daily opacity slider","Week opacity slider")){
                assertEquals(100,slider(dialog,description).max)
                drag(dialog,description,0f)
                val transparent=store.load(CalendarAppearanceMode.DAILY)
                assertEquals(0f,if(description.startsWith("Daily"))transparent.dailyOpacity else transparent.weekOpacity,.001f)
                drag(dialog,description,320f)
                val opaque=store.load(CalendarAppearanceMode.DAILY)
                assertEquals(1f,if(description.startsWith("Daily"))opaque.dailyOpacity else opaque.weekOpacity,.001f)
            }
            for(description in listOf("Daily blur slider","Week blur slider")){
                assertEquals(120,slider(dialog,description).max)
                drag(dialog,description,320f)
                val blurred=store.load(CalendarAppearanceMode.DAILY)
                assertEquals(12f,if(description.startsWith("Daily"))blurred.dailyBlurDp else blurred.weekBlurDp,.001f)
                drag(dialog,description,0f)
                val clear=store.load(CalendarAppearanceMode.DAILY)
                assertEquals(0f,if(description.startsWith("Daily"))clear.dailyBlurDp else clear.weekBlurDp,.001f)
            }
            assertTrue(updates>0)
            assertEquals(FoldedLayerStyle(),store.load(CalendarAppearanceMode.WEEK))
            dialog.dismiss()
        }finally{controller.destroy()}
    }

    @Test fun attachedMainAppearanceDialogKeepsPreviewingTheCurrentCalendarAfterReplacement(){
        reset()
        val controller=Robolectric.buildActivity(MainActivity::class.java).setup().visible()
        val activity=controller.get()
        try{
            settle(activity,360)
            val retired=mainField(activity,"linkedWeekLayout") as LinkedWeekLayout
            assertTrue(retired.isAttachedToWindow);assertTrue(retired.dailyInteractionActive)
            assertTrue((mainField(activity,"period") as View).performLongClick())
            val dialog=ShadowDialog.getLatestDialog()
            assertEquals(foldedSliders,descriptions(dialog))
            val oldAlpha=retired.daily.alpha
            val weekBlur=retired.overview.softwareBlurDp
            render(activity);settle(activity,360)
            val current=mainField(activity,"linkedWeekLayout") as LinkedWeekLayout
            assertNotSame(retired,current);assertFalse(retired.isAttachedToWindow);assertTrue(current.isAttachedToWindow)
            assertTrue(dialog.isShowing)
            drag(dialog,"Daily opacity slider");drag(dialog,"Daily blur slider")
            val saved=FoldedLayerAppearancePreferences(activity).load(CalendarAppearanceMode.DAILY)
            assertTrue(saved.dailyOpacity in .4f.. .6f);assertTrue(saved.dailyBlurDp>0f)
            assertEquals(saved.dailyOpacity,current.daily.alpha,.001f)
            assertEquals(saved.dailyBlurDp,current.daily.softwareBlurDp,.001f)
            assertEquals(oldAlpha,retired.daily.alpha,.001f)
            assertEquals(0f,retired.daily.softwareBlurDp,.001f)
            assertEquals(weekBlur,current.overview.softwareBlurDp,.001f)
            assertEquals(1f,current.overview.alpha,.001f)
            // A dialog keeps its opening profile even if a lifecycle/navigation change
            // changes the owner meanwhile; the current canvas still renders its own mode.
            val store=FoldedLayerAppearancePreferences(activity)
            val week=store.load(CalendarAppearanceMode.WEEK)
            current.setDailyInteraction(false)
            drag(dialog,"Daily opacity slider",256f)
            assertEquals(week,store.load(CalendarAppearanceMode.WEEK))
            assertEquals(week.dailyOpacity,current.daily.alpha,.001f)
            current.setDailyInteraction(true)
            assertEquals(store.load(CalendarAppearanceMode.DAILY).dailyOpacity,current.daily.alpha,.001f)
            dialog.dismiss()
        }finally{controller.pause().stop().destroy()}
    }

    @Test fun attachedMainUsesWidePanesAndWideAppearanceAtThePaddedBreakpoint(){
        for(width in listOf(600,608,615)){
            RuntimeEnvironment.setQualifiers("w${width}dp-h800dp-mdpi");reset()
            val controller=Robolectric.buildActivity(MainActivity::class.java).setup().visible()
            val activity=controller.get()
            try{
                settle(activity,width)
                val linked=mainField(activity,"linkedWeekLayout") as LinkedWeekLayout
                assertEquals(ControlViewMode.WEEK,mainField(activity,"viewMode"))
                assertTrue(linked.isAttachedToWindow);assertEquals(true,linked.wideLayoutOverride)
                assertEquals(width-16,linked.width)
                assertEquals(linked.width/2,linked.overview.width)
                assertEquals(linked.overview.width,linked.getChildAt(1).left)
                val count=WeekCalendarView::class.java.getDeclaredMethod("visibleDayCount").apply{isAccessible=true}
                assertEquals(7,count.invoke(linked.overview))
                assertEquals(1,count.invoke(linked.daily))
                val week=all(activity.window.decorView).single{it.contentDescription=="Week view, selected"}
                assertTrue(week.performLongClick())
                val dialog=ShadowDialog.getLatestDialog()
                assertEquals(setOf("Opacity slider","Blur slider"),descriptions(dialog))
                assertTrue(all(dialog.window!!.decorView).filterIsInstance<TextView>().any{it.text.toString()=="Week appearance"})
                dialog.dismiss()
            }finally{controller.pause().stop().destroy()}
        }
    }

    @Test fun attachedSettingsButtonsEditIndependentCompleteFoldedProfilesAndNewCalendarsLoadThem(){
        reset()
        val controller=Robolectric.buildActivity(SettingsActivity::class.java).setup().visible()
        val activity=controller.get()
        try{
            size(activity.window.decorView,360,800)
            assertTrue(all(activity.window.decorView).filterIsInstance<TextView>().any{it.text.toString()=="Folded mode profiles"})
            val modeStore=CalendarModeAppearancePreferences(activity)
            val wideWeek=CalendarModeStyle(.72f,4f);val wideDaily=CalendarModeStyle(.85f,6f)
            modeStore.save(CalendarAppearanceMode.WEEK,wideWeek);modeStore.save(CalendarAppearanceMode.DAILY,wideDaily)
            val foldedStore=FoldedLayerAppearancePreferences(activity)
            val initialWeek=foldedStore.load(CalendarAppearanceMode.WEEK)

            button(activity,"Daily-mode appearance").performClick()
            val dailyDialog=ShadowDialog.getLatestDialog()
            assertEquals(foldedSliders,descriptions(dailyDialog))
            assertTrue(all(dailyDialog.window!!.decorView).filterIsInstance<TextView>().any{it.text.toString()=="Daily-mode appearance"})
            foldedSliders.forEach{drag(dailyDialog,it)}
            val daily=foldedStore.load(CalendarAppearanceMode.DAILY)
            assertTrue(daily.dailyOpacity in .4f.. .6f);assertTrue(daily.dailyBlurDp>0f)
            assertTrue(daily.weekOpacity in .4f.. .6f);assertTrue(daily.weekBlurDp>initialWeek.weekBlurDp)
            assertEquals(initialWeek,foldedStore.load(CalendarAppearanceMode.WEEK))
            dailyDialog.dismiss()

            button(activity,"Week-mode appearance").performClick()
            val weekDialog=ShadowDialog.getLatestDialog()
            assertEquals(foldedSliders,descriptions(weekDialog))
            assertTrue(all(weekDialog.window!!.decorView).filterIsInstance<TextView>().any{it.text.toString()=="Week-mode appearance"})
            foldedSliders.forEach{drag(weekDialog,it,256f)}
            val week=foldedStore.load(CalendarAppearanceMode.WEEK)
            assertTrue(week.dailyOpacity in .7f.. .9f);assertTrue(week.dailyBlurDp>daily.dailyBlurDp)
            assertTrue(week.weekOpacity in .7f.. .9f);assertTrue(week.weekBlurDp>daily.weekBlurDp)
            assertEquals(daily,foldedStore.load(CalendarAppearanceMode.DAILY))
            weekDialog.dismiss()
            assertEquals(wideWeek,modeStore.load(CalendarAppearanceMode.WEEK))
            assertEquals(wideDaily,modeStore.load(CalendarAppearanceMode.DAILY))

            val reloaded=LinkedWeekLayout(activity);size(reloaded,352)
            assertEquals(week.dailyOpacity,reloaded.daily.alpha,.001f)
            assertEquals(week.dailyBlurDp,reloaded.daily.softwareBlurDp,.001f)
            assertEquals(week.weekOpacity,reloaded.overview.alpha,.001f)
            assertEquals(week.weekBlurDp,reloaded.overview.softwareBlurDp,.001f)
            assertEquals(0,reloaded.getChildAt(1).left)
        }finally{controller.pause().stop().destroy()}
    }

    @Test fun attachedWideSettingsRetainsSideBySidePreferences(){
        RuntimeEnvironment.setQualifiers("w840dp-h800dp-mdpi");reset()
        val controller=Robolectric.buildActivity(SettingsActivity::class.java).setup().visible()
        val activity=controller.get()
        try{
            size(activity.window.decorView,840,800)
            assertTrue(all(activity.window.decorView).filterIsInstance<TextView>().any{it.text.toString()=="Side-by-side panes"})
            val before=CalendarAppearanceMode.entries.associateWith{FoldedLayerAppearancePreferences(activity).load(it)}
            button(activity,"Week appearance").performClick()
            val dialog=ShadowDialog.getLatestDialog()
            assertEquals(setOf("Opacity slider","Blur slider"),descriptions(dialog))
            drag(dialog,"Blur slider")
            assertTrue(CalendarModeAppearancePreferences(activity).load(CalendarAppearanceMode.WEEK).blurDp>0f)
            assertEquals(CalendarModeStyle(),CalendarModeAppearancePreferences(activity).load(CalendarAppearanceMode.DAILY))
            assertEquals(before,CalendarAppearanceMode.entries.associateWith{FoldedLayerAppearancePreferences(activity).load(it)})
            dialog.dismiss()
        }finally{controller.pause().stop().destroy()}
    }

    @Test fun parentWidthOverrideSplitsPaddedCalendarAtEveryWideBoundaryWidth(){
        reset()
        val calendar=LinkedWeekLayout(RuntimeEnvironment.getApplication())
        for(windowWidth in 600..615){
            calendar.wideLayoutOverride=true
            size(calendar,windowWidth-16)
            assertEquals((windowWidth-16)/2,calendar.overview.width)
            assertEquals(calendar.overview.width,calendar.getChildAt(1).left)
        }
        calendar.wideLayoutOverride=false;size(calendar,840)
        assertEquals(840,calendar.overview.width);assertEquals(0,calendar.getChildAt(1).left)
        calendar.wideLayoutOverride=null;size(calendar,599)
        assertEquals(599,calendar.overview.width);assertEquals(0,calendar.getChildAt(1).left)
        size(calendar,600)
        assertEquals(300,calendar.overview.width);assertEquals(300,calendar.getChildAt(1).left)
    }

    @Test fun appearanceOwnerRefreshesReplacementWhileStandaloneStillPreviewsLocally(){
        reset()
        val controller=Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity=controller.get()
        try{
            val retired=LinkedWeekLayout(activity).apply{setDailyInteraction(true)}
            size(retired,360);retired.showAppearance()
            val dialog=ShadowDialog.getLatestDialog()
            val current=LinkedWeekLayout(activity).apply{setDailyInteraction(true)};size(current,360)
            val oldAlpha=retired.daily.alpha
            var updates=0
            retired.onAppearanceChanged={updates++;current.refreshAppearance()}
            drag(dialog,"Daily opacity slider")
            val saved=FoldedLayerAppearancePreferences(activity).load(CalendarAppearanceMode.DAILY)
            assertTrue(updates>0)
            assertEquals(saved.dailyOpacity,current.daily.alpha,.001f)
            assertEquals(oldAlpha,retired.daily.alpha,.001f)
            dialog.dismiss()

            val standalone=LinkedWeekLayout(activity).apply{setDailyInteraction(true)};size(standalone,360)
            standalone.showAppearance();val standaloneDialog=ShadowDialog.getLatestDialog()
            drag(standaloneDialog,"Daily blur slider")
            assertEquals(FoldedLayerAppearancePreferences(activity).load(CalendarAppearanceMode.DAILY).dailyBlurDp,standalone.daily.softwareBlurDp,.001f)
            standaloneDialog.dismiss()
        }finally{controller.pause().stop().destroy()}
    }
}
