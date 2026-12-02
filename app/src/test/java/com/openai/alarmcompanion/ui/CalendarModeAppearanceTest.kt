package com.openai.alarmcompanion.ui

import android.app.Application
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "mdpi")
class CalendarModeAppearanceTest {
    @Test fun opacitySliderLabelsMatchItsMinimumMidpointAndMaximum() {
        assertEquals("20%", CalendarModeAppearanceEditor.opacityLabel(0))
        assertEquals("60%", CalendarModeAppearanceEditor.opacityLabel(50))
        assertEquals("100%", CalendarModeAppearanceEditor.opacityLabel(100))
    }

    @Test fun defaultsAreNeutralAndModeSettingsStayIndependentAcrossReloads() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES, 0).edit().clear().commit()
        val preferences = CalendarModeAppearancePreferences(context)

        assertEquals(CalendarModeStyle(1f, 0f), preferences.load(CalendarAppearanceMode.WEEK))
        assertEquals(CalendarModeStyle(1f, 0f), preferences.load(CalendarAppearanceMode.DAILY))

        preferences.save(CalendarAppearanceMode.WEEK, CalendarModeStyle(.42f, 7.5f))
        assertEquals(CalendarModeStyle(.42f, 7.5f), CalendarModeAppearancePreferences(context).load(CalendarAppearanceMode.WEEK))
        assertEquals(CalendarModeStyle(1f, 0f), preferences.load(CalendarAppearanceMode.DAILY))

        preferences.save(CalendarAppearanceMode.DAILY, CalendarModeStyle(.83f, 2.4f))
        assertEquals(CalendarModeStyle(.42f, 7.5f), preferences.load(CalendarAppearanceMode.WEEK))
        assertEquals(CalendarModeStyle(.83f, 2.4f), CalendarModeAppearancePreferences(context).load(CalendarAppearanceMode.DAILY))
    }

    @Test fun savesClampOpacityAndBlurIncludingNonFiniteInputs() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = CalendarModeAppearancePreferences(context)

        preferences.save(CalendarAppearanceMode.WEEK, CalendarModeStyle(-2f, 99f))
        assertEquals(CalendarModeStyle(.2f, 12f), preferences.load(CalendarAppearanceMode.WEEK))
        preferences.save(CalendarAppearanceMode.WEEK, CalendarModeStyle(Float.NaN, Float.POSITIVE_INFINITY))
        assertEquals(CalendarModeStyle(1f, 0f), preferences.load(CalendarAppearanceMode.WEEK))
    }

    @Test fun dailyDialogShowsCurrentModeAndAppliesSliderChangesLive() {
        val controller = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val activity = controller.get()
        val context = activity
        context.getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES, 0).edit().clear().commit()
        val updates = mutableListOf<CalendarModeStyle>()
        val dialog = CalendarModeAppearanceEditor.show(context, CalendarAppearanceMode.DAILY, updates::add)

        val content = dialog.findViewById<View>(android.R.id.content)
        assertNotNull(content)
        val title = findViewWithText(content!!, "Daily appearance")
        assertNotNull("The editor title identifies the edited mode", title)
        val opacity = findViewByDescription(content, "Opacity slider") as SeekBar
        val blur = findViewByDescription(content, "Blur slider") as SeekBar
        assertEquals(100, opacity.progress)
        assertEquals(120, blur.max)
        val history = SettingsHistoryStore(context)
        val historyBefore = history.search("Daily Opacity").count { it.setting == "Daily Opacity" }

        // Drag the opacity thumb from 100% toward 60%, then release. The callback is live,
        // and persistence occurs during movement rather than only on dismissal.
        opacity.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY)
        )
        opacity.layout(0, 0, 320, 48)
        val y = 24f
        opacity.dispatchTouchEvent(event(MotionEvent.ACTION_DOWN, 306f, y))
        opacity.dispatchTouchEvent(event(MotionEvent.ACTION_MOVE, 160f, y))
        val live = CalendarModeAppearancePreferences(context).load(CalendarAppearanceMode.DAILY)
        assertTrue("A user drag emits a live update", updates.isNotEmpty())
        assertEquals(live, updates.last())
        assertTrue(live.opacity in .50f.. .70f)
        assertEquals(0f, live.blurDp)
        opacity.dispatchTouchEvent(event(MotionEvent.ACTION_UP, 160f, y))
        assertEquals("Week remains at its independent default", CalendarModeStyle(1f, 0f), CalendarModeAppearancePreferences(context).load(CalendarAppearanceMode.WEEK))

        val entries = history.search("Daily Opacity").count { it.setting == "Daily Opacity" }
        assertEquals("One history entry is recorded on release", historyBefore + 1, entries)
        dialog.dismiss()
        controller.destroy()
    }

    private fun event(action: Int, x: Float, y: Float) = MotionEvent.obtain(0L, 1L, action, x, y, 0)

    private fun findViewWithText(root: View, text: String): TextView? {
        if (root is TextView && root.text.toString() == text) return root
        if (root is android.view.ViewGroup) for (index in 0 until root.childCount) {
            val found = findViewWithText(root.getChildAt(index), text)
            if (found != null) return found
        }
        return null
    }

    private fun findViewByDescription(root: View, description: String): View? {
        if (root.contentDescription == description) return root
        if (root is android.view.ViewGroup) for (index in 0 until root.childCount) {
            val found = findViewByDescription(root.getChildAt(index), description)
            if (found != null) return found
        }
        return null
    }
}
