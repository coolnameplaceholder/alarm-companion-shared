package com.openai.alarmcompanion.ui

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,qualifiers="w360dp-h800dp-mdpi")
class FoldedCalendarChromeTest {
    @Test fun topLeftChangesOnlyOwnershipAndDateLabelWithNoBottomNavigation() {
        val controller=Robolectric.buildActivity(MainActivity::class.java).create()
        val activity=controller.get()
        field(activity,"selectedDate").set(activity,LocalDate.of(2026,10,6))
        call(activity,"renderCurrentLocal")
        val linked=field(activity,"linkedWeekLayout").get(activity) as LinkedWeekLayout
        linked.measure(View.MeasureSpec.makeMeasureSpec(352,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(744,View.MeasureSpec.EXACTLY))
        linked.layout(0,0,352,744)
        val before=linked.daily.visibleWindow()
        val period=field(activity,"period").get(activity) as TextView
        assertTrue(linked.dailyInteractionActive)
        assertEquals("Oct 6",period.text.toString())
        period.performClick()
        assertFalse(linked.dailyInteractionActive)
        assertEquals("Oct 4 – Oct 10",period.text.toString())
        val contextRow=descendants(activity.window.decorView).filterIsInstance<LinearLayout>().first{it.tag=="calendar-date-context"}
        assertEquals(7,contextRow.childCount)
        val main=contextRow.parent as ViewGroup
        assertSame(field(activity,"content").get(activity),main.getChildAt(main.indexOfChild(contextRow)+1))
        assertEquals(0f,linked.daily.foldedHeaderHeightDp!!,.001f)
        assertEquals(0f,linked.overview.foldedHeaderHeightDp!!,.001f)
        assertSame(linked,field(activity,"linkedWeekLayout").get(activity))
        assertEquals(before,linked.daily.visibleWindow())
        period.performClick()
        assertTrue(linked.dailyInteractionActive)
        assertEquals("Oct 6",period.text.toString())
        val views=descendants(activity.window.decorView)
        assertTrue(views.any{it.contentDescription=="Search schedule"})
        assertTrue(views.any{it.contentDescription=="More options"})
        assertFalse(views.any{it.contentDescription=="Create item"})
        assertFalse(views.any{it.contentDescription?.toString()?.matches(Regex("(Agenda|Week|Daily|Month) view.*"))==true})
        controller.destroy()
    }

    @Test fun foldedSettingsPersistTwoCompleteProfilesAndSupportOpacityBlurExtremes() {
        val app=RuntimeEnvironment.getApplication()
        app.getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES,0).edit().clear().commit()
        val store=FoldedLayerAppearancePreferences(app)
        val daily=FoldedLayerStyle(0f,12f,7f,1f)
        val week=FoldedLayerStyle(1f,0f,0f,0f)
        store.save(CalendarAppearanceMode.DAILY,daily)
        store.save(CalendarAppearanceMode.WEEK,week)
        val reloaded=FoldedLayerAppearancePreferences(app)
        assertEquals(daily,reloaded.load(CalendarAppearanceMode.DAILY))
        assertEquals(week,reloaded.load(CalendarAppearanceMode.WEEK))
        store.save(CalendarAppearanceMode.DAILY,daily.copy(dailyOpacity=1f,weekBlurDp=0f,dailyBlurDp=0f,weekOpacity=0f))
        assertEquals(FoldedLayerStyle(1f,0f,0f,0f),store.load(CalendarAppearanceMode.DAILY))
        assertEquals(week,store.load(CalendarAppearanceMode.WEEK))
        assertEquals(.16f,FoldedLayerAppearancePreferences.normalizeOpacity(Float.NaN),.001f)
    }
    private fun field(target:Any,name:String)=target.javaClass.getDeclaredField(name).apply{isAccessible=true}
    private fun call(target:Any,name:String)=target.javaClass.getDeclaredMethod(name).apply{isAccessible=true}.invoke(target)
    private fun descendants(view:View):List<View> = listOf(view)+if(view is ViewGroup)(0 until view.childCount).flatMap{descendants(view.getChildAt(it))}else emptyList()
}
