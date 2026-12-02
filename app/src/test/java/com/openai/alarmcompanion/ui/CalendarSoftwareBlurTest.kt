package com.openai.alarmcompanion.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk=[30],application=Application::class,qualifiers="w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CalendarSoftwareBlurTest {
    @Test fun api30UsesCachedSoftwareBlurPixelsForTheCalendarCanvas(){
        val view=WeekCalendarView(RuntimeEnvironment.getApplication()).apply{weekStart=java.time.LocalDate.of(2026,10,4);selectedDate=weekStart.plusDays(2)}
        view.measure(View.MeasureSpec.makeMeasureSpec(360,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY))
        view.layout(0,0,360,800)
        fun render():IntArray{
            val bitmap=Bitmap.createBitmap(360,800,Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap));val pixels=IntArray(360*800);bitmap.getPixels(pixels,0,360,0,0,360,800);bitmap.recycle();return pixels
        }
        val sharp=render()
        view.softwareBlurDp=8f
        val blurred=render()
        val cache=WeekCalendarView::class.java.getDeclaredField("blurredBitmap").apply{isAccessible=true}.get(view) as? Bitmap
        assertNotNull("API 30 must render through a reusable blurred bitmap",cache)
        assertTrue("Blur must change rendered pixels rather than lowering opacity",sharp.indices.any{sharp[it]!=blurred[it]})
    }
}
