package com.openai.alarmcompanion.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ScheduleEntityKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/** Actual Android Canvas rendering with isolated fixtures; no production/device IO. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,qualifiers="mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CalendarRenderTest {
    private val sunday=LocalDate.of(2026,9,27)
    private fun fixture():List<ControlCenterItem> = (0..6).flatMap { day ->
        (0..4).map { row ->
            val start=sunday.plusDays(day.toLong()).atTime(9+row,if(row==1)15 else 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val event=row%2==0
            ControlCenterItem("fixture:$day:$row",listOf("Design review","Call the pharmacy about prescription renewal","Focus time","Prepare tomorrow's notes","Team planning")[row],start,start+if(event)3_600_000 else 0,ControlItemSource.ALARM_COMPANION,
                entityKind=if(event)ScheduleEntityKind.EVENT else ScheduleEntityKind.REMINDER,alarmId="fixture:$day:$row",mode=if(event)AlarmMode.NONE else if(row==1)AlarmMode.URGENT else AlarmMode.GENTLE,priorityLevel=1)
        }
    }
    private fun capture(view:View,width:Int,height:Int,name:String,wrapHeight:Boolean=false){
        fun settle(current:View){current.jumpDrawablesToCurrentState();if(current is android.view.ViewGroup)for(index in 0 until current.childCount)settle(current.getChildAt(index))}
        settle(view)
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,if(wrapHeight)View.MeasureSpec.AT_MOST else View.MeasureSpec.EXACTLY))
        val measuredHeight=view.measuredHeight
        view.layout(0,0,width,measuredHeight)
        if(wrapHeight)assertTrue(measuredHeight in 1..height) else assertEquals(height,measuredHeight)
        val bitmap=Bitmap.createBitmap(width,measuredHeight,Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val output=File("build/reports/calendar-render/$name.png");output.parentFile?.mkdirs()
        output.outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        bitmap.recycle()
    }
    @Test fun foldedModeProfilesRenderTheirOwnCompositionAndCompleteEditor() {
        val context=RuntimeEnvironment.getApplication()
        context.getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES,0).edit().clear().commit()
        val preferences=FoldedLayerAppearancePreferences(context)
        preferences.save(CalendarAppearanceMode.DAILY,FoldedLayerStyle(dailyOpacity=.88f,weekBlurDp=6f,dailyBlurDp=0f,weekOpacity=.7f))
        preferences.save(CalendarAppearanceMode.WEEK,FoldedLayerStyle(dailyOpacity=.12f,weekBlurDp=0f,dailyBlurDp=3f,weekOpacity=1f))
        for((night,font,name) in listOf(Triple(false,1f,"light"),Triple(true,1.3f,"dark-large-font"))){
            RuntimeEnvironment.setQualifiers("w360dp-h800dp"+(if(night)"-night" else "")+"-mdpi")
            RuntimeEnvironment.setFontScale(font)
            val controller=Robolectric.buildActivity(android.app.Activity::class.java).setup().visible()
            val activity=controller.get()
            try {
                val layout=LinkedWeekLayout(activity).apply {weekStart=sunday;items=fixture();selectedDate=sunday.plusDays(2)}
                activity.setContentView(layout)
                for(mode in listOf(CalendarAppearanceMode.DAILY,CalendarAppearanceMode.WEEK)){
                    layout.setDailyInteraction(mode==CalendarAppearanceMode.DAILY)
                    capture(layout,360,700,"profile-${mode.name.lowercase()}-$name")
                    val dialog=FoldedLayerAppearanceEditor.show(activity,mode){layout.refreshAppearance()}
                    assertTrue(dialog.window!!.attributes.height<=680)
                    capture(dialog.window!!.decorView,336,dialog.window!!.attributes.height,"profile-editor-${mode.name.lowercase()}-$name")
                    dialog.dismiss()
                }
            }finally{controller.pause().stop().destroy()}
        }
    }

    @Test fun calendarCanvasesAtNarrowWideAndShortWindowSizes(){
        val context=RuntimeEnvironment.getApplication()
        for((width,height,name) in listOf(Triple(360,640,"narrow"),Triple(840,700,"wide"),Triple(500,280,"short"))){
            capture(MonthCalendarView(context).apply{month=java.time.YearMonth.from(sunday);items=fixture()},width,height,"month-$name")
            if(height>=360)capture(WeekCalendarView(context).apply{weekStart=sunday;items=fixture()},width,height,"week-$name")
        }
    }
    @Test @Config(qualifiers="night-mdpi") fun darkCalendarCanvas(){
        capture(MonthCalendarView(RuntimeEnvironment.getApplication()).apply{month=java.time.YearMonth.from(sunday);items=fixture()},360,640,"month-dark")
    }
    @Test fun todayNavigationRevealsFocusedDateAfterPersistedNarrowDayScroll(){
        val context=RuntimeEnvironment.getApplication()
        val prefs=context.getSharedPreferences("week_view_v15",android.content.Context.MODE_PRIVATE)
        prefs.edit().putInt("day_offset",0).commit()
        val narrow=WeekCalendarView(context).apply{weekStart=sunday}
        narrow.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(640,View.MeasureSpec.EXACTLY))
        narrow.layout(0,0,360,640)
        narrow.focusDate(sunday.plusDays(5))
        assertEquals(4,prefs.getInt("day_offset",-1))
        val wide=WeekCalendarView(context).apply{overviewMode=true;weekStart=sunday}
        wide.measure(View.MeasureSpec.makeMeasureSpec(840,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(700,View.MeasureSpec.EXACTLY))
        wide.layout(0,0,840,700)
        wide.focusDate(sunday.plusDays(5))
        // A wide overview must not erase the narrow viewport during unfolding.
        assertEquals(4,prefs.getInt("day_offset",-1))
    }
    @Test fun controlCenterScreensWithLocalFixtures(){
        for((width,height,name) in listOf(Triple(360,800,"narrow"),Triple(840,900,"wide"))){
            RuntimeEnvironment.setQualifiers("w${width}dp-h${height}dp-mdpi")
            for(mode in ControlViewMode.entries){
                val controller=Robolectric.buildActivity(MainActivity::class.java).create()
                val activity=controller.get()
                fun set(name:String,value:Any){MainActivity::class.java.getDeclaredField(name).apply{isAccessible=true}.set(activity,value)}
                set("selectedDate",sunday);set("viewMode",mode)
                val build=MainActivity::class.java.getDeclaredMethod("buildScreen").apply{isAccessible=true}
                val root=build.invoke(activity) as View;activity.setContentView(root)
                MainActivity::class.java.getDeclaredMethod("render",ControlCenterSnapshot::class.java).apply{isAccessible=true}
                    .invoke(activity,ControlCenterSnapshot(fixture(),true,true,false))
                capture(root,width,height,"app-${mode.name.lowercase()}-$name")
                if(mode==ControlViewMode.AGENDA){
                    MainActivity::class.java.getDeclaredMethod("showItem",ControlCenterItem::class.java).apply{isAccessible=true}.invoke(activity,fixture()[1])
                    val dialog=MainActivity::class.java.getDeclaredField("itemDialog").apply{isAccessible=true}.get(activity) as android.app.Dialog
                    capture(dialog.window!!.decorView,width.coerceAtMost(520),700,"item-detail-$name",wrapHeight=true)
                    dialog.dismiss()
                }
                controller.destroy()
            }
        }
    }
    @Test fun settingsFiltersAndSearchSurfaces(){
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi")
        val settings=Robolectric.buildActivity(SettingsActivity::class.java).create()
        capture(settings.get().findViewById(android.R.id.content),360,800,"settings-narrow")
        for((method,name) in listOf("showSettingsSearch" to "settings-results","showHistory" to "settings-history")){
            SettingsActivity::class.java.getDeclaredMethod(method,String::class.java).apply{isAccessible=true}.invoke(settings.get(),"")
            val dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog()
            capture(dialog.window!!.decorView,360,760,name,wrapHeight=true)
            dialog.dismiss()
        }
        settings.destroy()
        val main=Robolectric.buildActivity(MainActivity::class.java).create()
        for((method,name) in listOf("showFilters" to "filters-narrow","showSearch" to "search-narrow")){
            MainActivity::class.java.getDeclaredMethod(method).apply{isAccessible=true}.invoke(main.get())
            val dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog()
            if(method=="showFilters"){
                fun checked(view:View):List<Boolean> = when(view){
                    is android.widget.CheckBox->listOf(view.isChecked)
                    is android.view.ViewGroup->(0 until view.childCount).flatMap{checked(view.getChildAt(it))}
                    else->emptyList()
                }
                assertEquals(List(8){true},checked(dialog.window!!.decorView))
            }
            capture(dialog.window!!.decorView,360,760,name,wrapHeight=true)
            dialog.dismiss()
        }
        main.destroy()
    }
    @Test fun titleEditorExplainsOccurrenceScopeAndRejectsEmptyTitle(){
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi")
        val controller=Robolectric.buildActivity(MainActivity::class.java).create()
        val item=fixture()[1].copy(revision=1,seriesId="test-series",occurrenceLocalDate="2026-09-27")
        MainActivity::class.java.getDeclaredMethod("showTitleEditor",ControlCenterItem::class.java).apply{isAccessible=true}.invoke(controller.get(),item)
        val dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog()
        fun all(view:View):List<View> = listOf(view)+if(view is android.view.ViewGroup)(0 until view.childCount).flatMap{all(view.getChildAt(it))}else emptyList()
        val controls=all(dialog.window!!.decorView)
        assertTrue(controls.filterIsInstance<android.widget.TextView>().any{it.text.toString().contains("This occurrence only")})
        capture(dialog.window!!.decorView,360,760,"title-editor-narrow",wrapHeight=true)
        val editor=controls.filterIsInstance<android.widget.EditText>().single();editor.setText("  ")
        controls.filterIsInstance<android.widget.Button>().single{it.text.toString()=="Save title"}.performClick()
        assertTrue(dialog.isShowing);assertEquals("Enter a title",editor.error.toString())
        dialog.dismiss();controller.destroy()
    }

    @Test fun overviewUsesNineToTwentyTwoBaselineExpandedByEventsAndDoesNotConsumeNarrowZoom(){
        val context=RuntimeEnvironment.getApplication()
        val prefs=context.getSharedPreferences("week_view_v15",android.content.Context.MODE_PRIVATE)
        prefs.edit().putFloat("hour_dp",480f).putFloat("scroll_px",4800f).commit()
        val late=fixture().first().copy(stableId="late-event",startEpochMs=sunday.atTime(23,30).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),endEpochMs=sunday.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
        val view=WeekCalendarView(context).apply{overviewMode=true;weekStart=sunday;items=fixture()+late}
        capture(view,460,700,"overview-high-saved-zoom")
        assertEquals(540f to 1440f,view.overviewRange())
        val minute=WeekCalendarView::class.java.getDeclaredMethod("minuteAt",Float::class.javaPrimitiveType).apply{isAccessible=true}
        assertEquals(540,minute.invoke(view,60f));assertEquals(990,minute.invoke(view,380f));assertEquals(1439,minute.invoke(view,700f))
        view.changeZoom(2f);assertEquals(480f,prefs.getFloat("hour_dp",0f))
    }

    @Test fun narrowZoomKeepsTimeAnchorAndGainsReadableHeight(){
        val context=RuntimeEnvironment.getApplication()
        val prefs=context.getSharedPreferences("week_view_v15",android.content.Context.MODE_PRIVATE)
        prefs.edit().putFloat("hour_dp",80f).putFloat("scroll_px",720f).putInt("day_offset",0).commit()
        val view=WeekCalendarView(context).apply{weekStart=sunday;items=fixture()}
        capture(view,360,700,"week-default-anchor")
        val minute=WeekCalendarView::class.java.getDeclaredMethod("minuteAt",Float::class.javaPrimitiveType).apply{isAccessible=true}
        val before=minute.invoke(view,60f)
        view.changeZoom(6f)
        assertEquals(before,minute.invoke(view,60f));assertEquals(480f,prefs.getFloat("hour_dp",0f))
        capture(view,360,700,"week-max-zoom")
        val restored=WeekCalendarView(context).apply{weekStart=sunday;items=fixture()}
        capture(restored,360,700,"week-restored-zoom")
        assertEquals(before,minute.invoke(restored,60f))
    }

    @Test fun creationHasCompactEventDurationAndNoReminderDuration(){
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi")
        val controller=Robolectric.buildActivity(MainActivity::class.java).create()
        for(kind in listOf(CreationKind.EVENT,CreationKind.REMINDER)){
            ScheduleCreationDialog.show(controller.get(),kind,LocalDate.now().plusDays(2),java.time.LocalTime.of(14,30),emptyList()){error("No mutation allowed in rendering test")}
            val dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog()
            val controls=allViews(dialog.window!!.decorView).filterIsInstance<android.widget.TextView>()
            assertEquals(kind==CreationKind.EVENT,controls.any{it.text.startsWith("Duration")})
            capture(dialog.window!!.decorView,360,760,"create-${kind.name.lowercase()}",wrapHeight=true)
            dialog.dismiss()
        }
        controller.destroy()
    }

    @Test fun removalClosesNestedSheetsAndClearsSelection(){
        val controller=Robolectric.buildActivity(MainActivity::class.java).create();val activity=controller.get();val item=fixture()[1]
        MainActivity::class.java.getDeclaredMethod("render",ControlCenterSnapshot::class.java).apply{isAccessible=true}.invoke(activity,ControlCenterSnapshot(listOf(item),true,true,false))
        MainActivity::class.java.getDeclaredMethod("showItem",ControlCenterItem::class.java).apply{isAccessible=true}.invoke(activity,item)
        MainActivity::class.java.getDeclaredMethod("confirmCancel",ControlCenterItem::class.java).apply{isAccessible=true}.invoke(activity,item)
        val confirmation=org.robolectric.shadows.ShadowDialog.getLatestDialog()
        MainActivity::class.java.getDeclaredMethod("mutationFailure",String::class.java).apply{isAccessible=true}.invoke(activity,"Connection unavailable. Retry.")
        assertTrue(confirmation.isShowing)
        assertTrue(allViews(confirmation.window!!.decorView).filterIsInstance<android.widget.TextView>().any{it.text.toString().contains("Connection unavailable")})
        MainActivity::class.java.getDeclaredMethod("completeRemoval",ControlCenterItem::class.java,String::class.java).apply{isAccessible=true}.invoke(activity,item,"Canceled")
        assertTrue(!confirmation.isShowing)
        assertEquals(null,MainActivity::class.java.getDeclaredField("itemDialog").apply{isAccessible=true}.get(activity))
        controller.destroy()
    }

    @Test fun moveSheetHasExplicitActionAndAdvisoryContext(){
        val controller=Robolectric.buildActivity(MainActivity::class.java).create();val activity=controller.get()
        MainActivity::class.java.getDeclaredMethod("showReschedule",ControlCenterItem::class.java).apply{isAccessible=true}.invoke(activity,fixture()[1])
        val dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog()
        val texts=allViews(dialog.window!!.decorView).filterIsInstance<android.widget.TextView>().map{it.text.toString()}
        assertTrue("Move reminder" in texts);assertTrue("Reschedule" in texts);assertTrue("Continue" !in texts)
        capture(dialog.window!!.decorView,360,760,"move-reminder",wrapHeight=true)
        dialog.dismiss();controller.destroy()
    }

    @Test @Config(qualifiers="w840dp-h900dp-night-mdpi") fun darkWideAndOverlappingSchedule(){
        val extra=fixture().filter{it.entityKind==ScheduleEntityKind.EVENT}.take(3).mapIndexed{index,item->item.copy(stableId="overlap:$index",startEpochMs=fixture().first().startEpochMs+index*15*60_000,endEpochMs=fixture().first().startEpochMs+120*60_000)}
        val activity=Robolectric.buildActivity(MainActivity::class.java).create()
        MainActivity::class.java.getDeclaredField("selectedDate").apply{isAccessible=true}.set(activity.get(),sunday)
        MainActivity::class.java.getDeclaredField("viewMode").apply{isAccessible=true}.set(activity.get(),ControlViewMode.WEEK)
        val root=MainActivity::class.java.getDeclaredMethod("buildScreen").apply{isAccessible=true}.invoke(activity.get()) as View
        activity.get().setContentView(root)
        MainActivity::class.java.getDeclaredMethod("render",ControlCenterSnapshot::class.java).apply{isAccessible=true}.invoke(activity.get(),ControlCenterSnapshot(fixture()+extra,true,true,false))
        capture(root,840,900,"week-wide-dark-overlap");activity.destroy()
    }

    @Test fun itemControlsRemainScrollableAtLargerFont(){
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi")
        val controller=Robolectric.buildActivity(MainActivity::class.java).create();val activity=controller.get()
        val original=android.content.res.Configuration(activity.resources.configuration)
        val enlarged=android.content.res.Configuration(original).apply{fontScale=1.3f}
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(enlarged,activity.resources.displayMetrics)
        MainActivity::class.java.getDeclaredMethod("showItem",ControlCenterItem::class.java).apply{isAccessible=true}.invoke(activity,fixture()[1])
        val dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog()
        capture(dialog.window!!.decorView,360,760,"item-large-font",wrapHeight=true)
        assertTrue(allViews(dialog.window!!.decorView).any{it is android.widget.ScrollView})
        assertTrue(allViews(dialog.window!!.decorView).any{it.isSelected&&it.contentDescription?.contains("High urgency")==true})
        dialog.dismiss()
        @Suppress("DEPRECATION")
        activity.resources.updateConfiguration(original,activity.resources.displayMetrics)
        controller.destroy()
    }

    @Test fun switchingToNarrowWeekRevealsSelectedDate(){
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi")
        val controller=Robolectric.buildActivity(MainActivity::class.java).create();val activity=controller.get()
        val saturday=sunday.plusDays(6)
        MainActivity::class.java.getDeclaredField("selectedDate").apply{isAccessible=true}.set(activity,saturday)
        MainActivity::class.java.getDeclaredMethod("selectView",ControlViewMode::class.java).apply{isAccessible=true}.invoke(activity,ControlViewMode.WEEK)
        val linked=MainActivity::class.java.getDeclaredField("linkedWeekLayout").apply{isAccessible=true}.get(activity) as LinkedWeekLayout
        linked.measure(View.MeasureSpec.makeMeasureSpec(400,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY))
        linked.layout(0,0,400,800)
        assertEquals(saturday,linked.selectedDate)
        assertEquals(6,linked.daily.visibleWindow().day)
        assertEquals(saturday,linked.weekStart.plusDays(linked.daily.visibleWindow().day.toLong()))
        assertEquals(7,WeekCalendarView::class.java.getDeclaredMethod("visibleDayCount").apply{isAccessible=true}.invoke(linked.overview))
        assertEquals(6,linked.overview.lensWindow!!.day)
        assertEquals(saturday,linked.weekStart.plusDays(linked.overview.lensWindow!!.day.toLong()))
        controller.destroy()
    }

    private fun allViews(view:View):List<View> = listOf(view)+if(view is android.view.ViewGroup)(0 until view.childCount).flatMap{allViews(view.getChildAt(it))}else emptyList()

    @Test fun routineRefreshDoesNotShowStatusOrReplaceOrMoveCalendar(){
        for(mode in ControlViewMode.entries){
            val controller=Robolectric.buildActivity(MainActivity::class.java).create();val activity=controller.get()
            MainActivity::class.java.getDeclaredField("selectedDate").apply{isAccessible=true}.set(activity,sunday)
            MainActivity::class.java.getDeclaredField("viewMode").apply{isAccessible=true}.set(activity,mode)
            val root=MainActivity::class.java.getDeclaredMethod("buildScreen").apply{isAccessible=true}.invoke(activity) as View;activity.setContentView(root)
            val snapshot=ControlCenterSnapshot(fixture(),true,true,false)
            MainActivity::class.java.getDeclaredMethod("render",ControlCenterSnapshot::class.java).apply{isAccessible=true}.invoke(activity,snapshot)
            capture(root,360,800,"stable-${mode.name.lowercase()}")
            val content=MainActivity::class.java.getDeclaredField("content").apply{isAccessible=true}.get(activity) as android.view.ViewGroup
            val original=content.getChildAt(0);val top=content.top;val height=content.height
            val refresh=MainActivity::class.java.getDeclaredMethod("renderRefresh",ControlCenterSnapshot::class.java).apply{isAccessible=true}
            val refreshes=listOf(snapshot.copy(updating=true),snapshot,snapshot.copy(error="offline"),snapshot)+
                if(mode==ControlViewMode.AGENDA)emptyList() else listOf(snapshot.copy(items=snapshot.items.map{it.copy(title=it.title+" updated")}))
            for(next in refreshes){
                refresh.invoke(activity,next);capture(root,360,800,"stable-${mode.name.lowercase()}")
                org.junit.Assert.assertSame(original,content.getChildAt(0));assertEquals(top,content.top);assertEquals(height,content.height)
            }
            val texts=allViews(root).filterIsInstance<android.widget.TextView>().filter{it.visibility==View.VISIBLE}.map{it.text.toString()}
            assertTrue(texts.none{it.contains("Updating")||it.contains("Pinch")||it.contains("swipe for days")})
            controller.destroy()
        }
    }

    @Test fun magnifierTracksBothDirectionsAndCannotMoveAnAlarm(){
        val context=RuntimeEnvironment.getApplication()
        val overview=WeekCalendarView(context).apply{overviewMode=true;weekStart=sunday;items=fixture()}
        val detail=WeekCalendarView(context,"week_lens_v1").apply{magnifiedMode=true;weekStart=sunday;items=fixture()}
        val dragPreview=WeekCalendarView(context).apply{overviewMode=true;weekStart=sunday;items=fixture();externalDragPreview=CalendarDragPreview(fixture().first(),2,840f,900f)}
        capture(dragPreview,420,700,"week-external-drag-preview")
        var mutations=0;overview.onMove={_,_,_->mutations++}
        overview.onLensMove={day,minute->detail.moveWindow(day,minute)}
        detail.onVisibleWindowChanged={overview.lensWindow=it}
        capture(overview,420,700,"lens-overview");capture(detail,340,700,"lens-detail")
        detail.moveWindow(3,600f)
        assertEquals(detail.visibleWindow(),overview.lensWindow);assertEquals(3,overview.lensWindow!!.day)
        val previousSpan=detail.visibleWindow().let{it.endMinute-it.startMinute};detail.changeZoom(2f)
        assertEquals(previousSpan/2f,detail.visibleWindow().let{it.endMinute-it.startMinute},.01f)
        assertEquals(detail.visibleWindow(),overview.lensWindow)
        // Actual overview pointer stream, including a long hold, moves the lens only.
        val now=android.os.SystemClock.uptimeMillis()
        fun pointer(action:Int,x:Float,y:Float,time:Long){val e=android.view.MotionEvent.obtain(now,time,action,x,y,0);overview.onTouchEvent(e);e.recycle()}
        pointer(android.view.MotionEvent.ACTION_DOWN,115f,340f,now)
        pointer(android.view.MotionEvent.ACTION_MOVE,290f,410f,now+700)
        pointer(android.view.MotionEvent.ACTION_UP,290f,410f,now+800)
        assertEquals(4,detail.visibleWindow().day);assertEquals(detail.visibleWindow(),overview.lensWindow);assertEquals(0,mutations)
        val before=detail.visibleWindow();detail.saveViewport()
        val restored=WeekCalendarView(context,"week_lens_v1").apply{magnifiedMode=true;weekStart=sunday}
        capture(restored,340,700,"lens-restored");assertEquals(before,restored.visibleWindow())
        capture(overview,420,700,"lens-overview");capture(detail,340,700,"lens-detail")
    }

    @Test fun linkedWeekLayoutRendersWideAndBothFoldedModes(){
        val context=RuntimeEnvironment.getApplication()
        val preferences=context.getSharedPreferences("calendar_layer_v1",android.content.Context.MODE_PRIVATE)
        val originalDailyMode=preferences.getBoolean("daily_interaction",false)
        fun linked(width:Int,height:Int,name:String,daily:Boolean){
            RuntimeEnvironment.setQualifiers("w${width}dp-h${height}dp-mdpi")
            val layout=LinkedWeekLayout(context).apply{
                weekStart=sunday;items=fixture();selectedDate=sunday.plusDays(4);setDailyInteraction(daily)
            }
            layout.daily.moveWindow(4,540f)
            capture(layout,width,height,name)
            if(name=="linked-week-wide"){
                val hits=WeekCalendarView::class.java.getDeclaredField("hits").apply{isAccessible=true}.get(layout.daily) as List<*>
                val hit=hits.first()!!
                val rect=hit.javaClass.getDeclaredField("rect").apply{isAccessible=true}.get(hit) as android.graphics.RectF
                val down=android.os.SystemClock.uptimeMillis()
                fun pointer(action:Int,y:Float,at:Long){val event=MotionEvent.obtain(down,at,action,rect.centerX(),y,0);layout.daily.onTouchEvent(event);event.recycle()}
                pointer(MotionEvent.ACTION_DOWN,rect.centerY(),down)
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(650,java.util.concurrent.TimeUnit.MILLISECONDS)
                assertEquals(CalendarGestureOwner.EVENT_DRAG,layout.daily.gestureOwner)
                pointer(MotionEvent.ACTION_MOVE,rect.centerY()+216,down+700)
                assertTrue(layout.overview.externalDragPreview!=null)
                capture(layout,width,height,"linked-week-drag-preview")
                pointer(MotionEvent.ACTION_CANCEL,rect.centerY()+216,down+750)
            }
        }
        try{
            linked(900,880,"linked-week-wide",false)
            linked(400,880,"linked-folded-week",false)
            linked(400,880,"linked-folded-daily",true)
        }finally{preferences.edit().putBoolean("daily_interaction",originalDailyMode).commit()}
    }

    @Test fun unifiedUrgencyLabelsAndIndependentCalendarOnlyFilter(){
        assertEquals("High",ControlCenterLogic.policyLabel(AlarmMode.LOUD));assertEquals("High",ControlCenterLogic.policyLabel(AlarmMode.URGENT))
        assertEquals("Low",ControlCenterLogic.policyLabel(AlarmMode.GENTLE));assertEquals("No urgency",ControlCenterLogic.policyLabel(AlarmMode.VIBRATE))
        val item=fixture().first().copy(mode=AlarmMode.NONE)
        assertTrue(ControlCenterLogic.visible(item,VisibilityFilters(urgencyNone=false,vibrate=false)))
        assertTrue(!ControlCenterLogic.visible(item.copy(mode=AlarmMode.VIBRATE),VisibilityFilters(urgencyNone=false,vibrate=false)))
        assertEquals("Silent (legacy)",ControlCenterLogic.policyLabel(AlarmMode.SILENT))
    }

    @Test fun monthDateAndChipTapsBothOpenTheirDayAgenda(){
        RuntimeEnvironment.setQualifiers("w840dp-h700dp-mdpi")
        val view=MonthCalendarView(RuntimeEnvironment.getApplication()).apply{month=java.time.YearMonth.from(sunday);items=fixture()}
        view.measure(View.MeasureSpec.makeMeasureSpec(840,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(700,View.MeasureSpec.EXACTLY))
        view.layout(0,0,840,700)
        view.draw(Canvas(Bitmap.createBitmap(840,700,Bitmap.Config.ARGB_8888)))
        val opened=mutableListOf<LocalDate>();var itemOpened=false
        view.onDay={opened+=it};view.onItem={itemOpened=true}
        fun tap(x:Float,y:Float){
            val down=android.os.SystemClock.uptimeMillis()
            val first=MotionEvent.obtain(down,down,MotionEvent.ACTION_DOWN,x,y,0)
            val last=MotionEvent.obtain(down,down+80,MotionEvent.ACTION_UP,x,y,0)
            view.onTouchEvent(first);view.onTouchEvent(last);first.recycle();last.recycle()
        }
        val grid=CalendarWindows.monthGrid(java.time.YearMonth.from(sunday))
        val cellWidth=840f/7f;val cellHeight=(700f-36f)/6f
        fun dateCellTop(date:LocalDate):Float=36f+(grid.indexOf(date)/7)*cellHeight
        tap(cellWidth*.5f,dateCellTop(sunday)+8f) // Empty portion of Sunday, Sep 27.
        tap(cellWidth*1.5f,dateCellTop(sunday.plusDays(1))+44f) // Monday fixture chip, Sep 28.
        assertEquals(listOf(sunday,sunday.plusDays(1)),opened)
        assertEquals(false,itemOpened)
    }

    @Test fun monthHorizontalSwipeFromHeaderNavigatesMonthWithoutChangingView(){
        val view=MonthCalendarView(RuntimeEnvironment.getApplication())
        view.measure(View.MeasureSpec.makeMeasureSpec(840,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(700,View.MeasureSpec.EXACTLY))
        view.layout(0,0,840,700)
        var navigation=0;var viewSwipe=0
        view.onNavigate={navigation=it};view.onViewSwipe={viewSwipe++}
        val downTime=android.os.SystemClock.uptimeMillis()
        fun event(action:Int,x:Float,time:Long){val e=MotionEvent.obtain(downTime,time,action,x,20f,0);view.onTouchEvent(e);e.recycle()}
        event(MotionEvent.ACTION_DOWN,500f,downTime)
        event(MotionEvent.ACTION_MOVE,350f,downTime+100)
        event(MotionEvent.ACTION_UP,350f,downTime+110)
        assertEquals(1,navigation)
        assertEquals(0,viewSwipe)
    }
}
