package com.openai.alarmcompanion.ui

import android.app.Application
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class,qualifiers="mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CalendarHistoryUiTest {
    private val date=LocalDate.of(2026,10,25)
    private fun field(target:Any,name:String)=target.javaClass.getDeclaredField(name).apply{isAccessible=true}
    private fun descendants(view:View):List<View> = listOf(view)+if(view is ViewGroup)
        (0 until view.childCount).flatMap{descendants(view.getChildAt(it))}else emptyList()
    private fun snapshot():ControlCenterSnapshot {
        val context=RuntimeEnvironment.getApplication()
        val store=SqliteAlarmStore(AlarmDatabase.get(context))
        for((index,kind) in ScheduleEntityKind.entries.withIndex()){
            val at=date.atTime(12+index,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val id="history-ui-${kind.name}"
            store.persistSchedule(ScheduleAlarmCommand(id,1,at,"UTC",if(kind==ScheduleEntityKind.EVENT)"Past planning session" else "Past reminder to review notes",
                AlarmMode.SILENT,null,entityKind=kind,durationMinutes=if(kind==ScheduleEntityKind.EVENT)60 else 0),at-100_000)
            store.markArmed(id,1,at-1000);store.markFiredIfCurrent(id,1,at);store.markDismissedIfCurrent(id,1,at+1000)
        }
        val start=date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        return ControlCenterLoader(context,store){null}.localSnapshot(start+86_400_000,start,start+86_400_000).copy(updating=false)
    }
    private fun capture(view:View,width:Int,height:Int,name:String){
        descendants(view).forEach{it.jumpDrawablesToCurrentState()}
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        view.layout(0,0,width,height)
        val image=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        val file=File("build/reports/calendar-history/$name.png");file.parentFile!!.mkdirs()
        file.outputStream().use{image.compress(Bitmap.CompressFormat.PNG,100,it)};image.recycle()
    }

    @Test fun retainedDismissedRowsReachAgendaDailyWeekAndMonthAtBothWidths(){
        val snapshot=snapshot();assertEquals(2,snapshot.items.size)
        for(width in listOf(360,840)){
            RuntimeEnvironment.setQualifiers("w${width}dp-h800dp-mdpi")
            val controller=Robolectric.buildActivity(MainActivity::class.java).create()
            try{
                val activity=controller.get();field(activity,"destroyedForRefresh").set(activity,true)
                field(activity,"selectedDate").set(activity,date)
                for(mode in ControlViewMode.entries){
                    field(activity,"viewMode").set(activity,mode)
                    val root=activity.javaClass.getDeclaredMethod("buildScreen").apply{isAccessible=true}.invoke(activity) as View
                    activity.setContentView(root)
                    activity.javaClass.getDeclaredMethod("render",ControlCenterSnapshot::class.java).apply{isAccessible=true}.invoke(activity,snapshot)
                    capture(root,width,800,"${mode.name.lowercase()}-$width")
                    when(mode){
                        ControlViewMode.AGENDA->assertTrue(snapshot.items.all{item->descendants(root).any{it.tag==item.stableId}})
                        ControlViewMode.MONTH->assertEquals(snapshot.items,(field(activity,"monthCalendarView").get(activity) as MonthCalendarView).items)
                        else->{val linked=field(activity,"linkedWeekLayout").get(activity) as? LinkedWeekLayout
                            if(linked!=null){assertEquals(snapshot.items,linked.overview.items);assertEquals(snapshot.items,linked.daily.items)}
                            else assertEquals(snapshot.items,(field(activity,"dailyCalendarView").get(activity) as DailyCalendarView).items)}
                    }
                    assertTrue(descendants(root).filterIsInstance<TextView>().none{it.paintFlags and Paint.STRIKE_THRU_TEXT_FLAG!=0})
                }
            }finally{controller.destroy()}
        }
    }

    @Test fun pastItemDetailsExplainDismissalWithoutClaimingTaskCompletion(){
        RuntimeEnvironment.setQualifiers("w360dp-h800dp-mdpi")
        val item=snapshot().items.first()
        val controller=Robolectric.buildActivity(MainActivity::class.java).create()
        try{
            val activity=controller.get();field(activity,"destroyedForRefresh").set(activity,true)
            activity.javaClass.getDeclaredMethod("showItem",ControlCenterItem::class.java).apply{isAccessible=true}.invoke(activity,item)
            val dialog=field(activity,"itemDialog").get(activity) as Dialog
            val text=descendants(dialog.window!!.decorView).filterIsInstance<TextView>().map{it.text.toString()}
            assertTrue(text.contains("Alarm dismissed · kept in your calendar"))
            assertTrue(text.contains(item.title))
            assertFalse(text.any{it.contains("Completed")})
            capture(dialog.window!!.decorView,360,800,"dismissed-details")
            dialog.dismiss()
        }finally{controller.destroy()}
    }
}
