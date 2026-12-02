package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.TextView
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.reconcile.MutationScope
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Integration checks for the restored linked Week/Daily layout and its three small additions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "mdpi")
class RestoredSteerIntegrationTest {
    private val sunday = LocalDate.of(2026, 9, 27)

    private fun item(date: LocalDate = sunday.plusDays(2), time: LocalTime = LocalTime.NOON): ControlCenterItem {
        val start = date.atTime(time).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        return ControlCenterItem(
            stableId = "restored-steer-fixture",
            title = "Restored steer fixture",
            startEpochMs = start,
            endEpochMs = start + 60 * 60_000L,
            source = ControlItemSource.CALENDAR,
            entityKind = ScheduleEntityKind.EVENT
        )
    }

    private fun resetPreferences(context: Context) {
        context.getSharedPreferences("calendar_layer_v1", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("week_lens_v1", Context.MODE_PRIVATE).edit().clear()
            .putFloat("hour_dp", 144f).putFloat("scroll_px", 9f * 144f)
            .putInt("day_offset", 0).putBoolean("magnifier_zoom_v2", true).commit()
        context.getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun linked(context: Context): LinkedWeekLayout = LinkedWeekLayout(context).apply {
        weekStart = sunday
        selectedDate = sunday.plusDays(2)
    }

    private fun size(view: View, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
    }

    private fun detail(layout: LinkedWeekLayout) = layout.getChildAt(1) as ViewGroup

    @Test fun widePanesStayEqualAndBothFoldedLayersFillTheSameArea() {
        val context = RuntimeEnvironment.getApplication()
        resetPreferences(context)
        val layout = linked(context)

        size(layout, 840, 760)
        assertSame(layout.overview, layout.getChildAt(0))
        assertSame(layout.daily, detail(layout).getChildAt(0))
        assertEquals(420, layout.overview.width)
        assertEquals(420, detail(layout).width)
        assertEquals(760, detail(layout).height)

        size(layout, 360, 720)
        assertEquals(360, layout.overview.width)
        assertEquals(360, detail(layout).width)
        assertEquals(720, detail(layout).height)
        assertEquals(0, detail(layout).top)

        layout.setDailyInteraction(true)
        size(layout, 360, 720)
        assertEquals(720, detail(layout).height)
        assertEquals(0, detail(layout).top)
        assertSame(layout.overview, layout.getChildAt(0))
        assertSame(layout.daily, detail(layout).getChildAt(0))
    }

    @Test fun appearanceEditsAllFourPropertiesOfTheActiveModeProfile() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        resetPreferences(activity)
        val layout = linked(activity)
        size(layout, 360, 720)
        for (mode in CalendarAppearanceMode.entries) {
            layout.setDailyInteraction(mode == CalendarAppearanceMode.DAILY)
            layout.showAppearance()
            val dialog = ShadowDialog.getLatestDialog()
            val title = if (mode == CalendarAppearanceMode.DAILY) "Daily-mode appearance" else "Week-mode appearance"
            assertNotNull(findText(dialog.findViewById(android.R.id.content), title))
            for (description in listOf("Daily opacity slider", "Daily blur slider", "Week opacity slider", "Week blur slider")) {
                assertNotNull(findDescription(dialog.findViewById(android.R.id.content), description))
            }
            dialog.dismiss()
        }
        controller.destroy()
    }

    @Test fun appearanceSliderChangesOnlyActiveProfileAndSwitchingAppliesTheWholeSavedProfile() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        resetPreferences(activity)
        val store = FoldedLayerAppearancePreferences(activity)
        val week = FoldedLayerStyle(.23f, 8f, 2f, .81f)
        store.save(CalendarAppearanceMode.WEEK, week)
        val layout = linked(activity)
        size(layout, 360, 720)
        val overview = layout.overview
        val daily = layout.daily
        layout.setDailyInteraction(true)
        layout.showAppearance()
        val dialog = ShadowDialog.getLatestDialog()
        for (description in listOf("Daily opacity slider", "Daily blur slider", "Week opacity slider", "Week blur slider")) {
            moveSlider(dialog, description, 18f, 160f)
        }
        val style = store.load(CalendarAppearanceMode.DAILY)
        assertTrue(style.dailyOpacity in .40f.. .60f)
        assertTrue(style.weekOpacity in .40f.. .60f)
        assertTrue(style.dailyBlurDp > 0f)
        assertTrue(style.weekBlurDp > 3f)
        fun assertRendered(expected: FoldedLayerStyle) {
            assertEquals(expected.dailyOpacity, layout.daily.alpha, .001f)
            assertEquals(expected.dailyBlurDp, layout.daily.softwareBlurDp, .001f)
            assertEquals(expected.weekOpacity, layout.overview.alpha, .001f)
            assertEquals(expected.weekBlurDp, layout.overview.softwareBlurDp, .001f)
        }
        assertRendered(style)
        assertEquals(week, store.load(CalendarAppearanceMode.WEEK))
        dialog.dismiss()
        layout.setDailyInteraction(false)
        assertRendered(week)
        layout.setDailyInteraction(true)
        assertRendered(style)
        val reloaded = linked(activity).apply { setDailyInteraction(true) }
        size(reloaded, 360, 720)
        assertEquals(style.dailyOpacity, reloaded.daily.alpha, .001f)
        assertEquals(style.dailyBlurDp, reloaded.daily.softwareBlurDp, .001f)
        assertEquals(style.weekOpacity, reloaded.overview.alpha, .001f)
        assertEquals(style.weekBlurDp, reloaded.overview.softwareBlurDp, .001f)
        assertSame(overview, layout.getChildAt(0))
        assertSame(daily, detail(layout).getChildAt(0))
        controller.destroy()
    }

    @Test fun transparentForegroundStaysRenderedAndOnlyTheOwnerReceivesTouches() {
        val context=RuntimeEnvironment.getApplication()
        resetPreferences(context)
        CalendarAppearanceMode.entries.forEach { FoldedLayerAppearancePreferences(context).save(it, FoldedLayerStyle(0f,8f)) }
        val layout=linked(context);size(layout,360,720)
        assertEquals(View.VISIBLE,layout.daily.visibility)
        assertEquals(0f,layout.daily.alpha,.001f)
        val down=android.os.SystemClock.uptimeMillis()
        fun touch(action:Int){val e=MotionEvent.obtain(down,down+1,action,220f,340f,0);layout.dispatchTouchEvent(e);e.recycle()}
        touch(MotionEvent.ACTION_DOWN)
        assertEquals(CalendarGestureOwner.WEEK_LENS,layout.overview.gestureOwner)
        assertEquals(CalendarGestureOwner.IDLE,layout.daily.gestureOwner)
        touch(MotionEvent.ACTION_CANCEL)
        layout.setDailyInteraction(true)
        touch(MotionEvent.ACTION_DOWN)
        assertEquals(CalendarGestureOwner.LONG_PRESS_PENDING,layout.daily.gestureOwner)
        assertEquals(CalendarGestureOwner.IDLE,layout.overview.gestureOwner)
        touch(MotionEvent.ACTION_CANCEL)
        assertEquals(0f,FoldedLayerAppearancePreferences(context).load(CalendarAppearanceMode.DAILY).dailyOpacity,.001f)
    }

    @Test fun gluedWeekEdgesKeepSameSideAndHaveShorterDwell() {
        val context=RuntimeEnvironment.getApplication();resetPreferences(context)
        val layout=linked(context);size(layout,360,720)
        val initial=layout.weekStart
        val minute=layout.daily.visibleWindow().startMinute
        layout.overview.onWeekEdge(1)
        assertEquals(initial.plusWeeks(1),layout.weekStart)
        assertEquals(6,layout.daily.visibleWindow().day)
        assertEquals(minute,layout.daily.visibleWindow().startMinute,.01f)
        layout.overview.onWeekEdge(-1)
        assertEquals(initial,layout.weekStart)
        assertEquals(0,layout.daily.visibleWindow().day)
        assertEquals(280L,WeekCalendarView.WEEK_EDGE_DWELL_MS)
    }

    @Test fun crossWeekDropKeepsOneLiveProposalInBothPanesUntilFailureRestoresOrigin() {
        val context = RuntimeEnvironment.getApplication()
        resetPreferences(context)
        val layout = linked(context)
        val original = item()
        val originalItems = listOf(original)
        layout.items = originalItems
        size(layout, 360, 720)
        layout.setDailyInteraction(true)
        size(layout, 360, 720)
        val originWindow = layout.daily.visibleWindow()
        val destination = sunday.plusWeeks(1).plusDays(3)
        val preview = CalendarDragPreview(original, 3, 14f * 60f, 15f * 60f, destination)

        layout.daily.onDragPreview(preview)
        layout.daily.onDragWeekEdge(1)
        layout.daily.onDragFinished(true)
        assertTrue(layout.dragBusy)
        assertEquals(sunday.plusWeeks(1), layout.weekStart)
        assertEquals(preview, layout.overview.externalDragPreview)
        assertEquals(preview, layout.daily.externalDragPreview)
        assertSame(originalItems, layout.overview.items)
        assertSame(originalItems, layout.daily.items)

        layout.finishMove(false)
        assertFalse(layout.dragBusy)
        assertEquals(sunday, layout.weekStart)
        assertEquals(originWindow.day, layout.daily.visibleWindow().day)
        assertEquals(originWindow.startMinute, layout.daily.visibleWindow().startMinute, .01f)
        assertNull(layout.overview.externalDragPreview)
        assertNull(layout.daily.externalDragPreview)
        assertSame(originalItems, layout.overview.items)
        assertSame(originalItems, layout.daily.items)

        // An abandoned drag uses the same rollback path before any canonical call.
        layout.daily.onDragPreview(preview)
        layout.daily.onDragWeekEdge(1)
        layout.daily.onDragFinished(false)
        assertFalse(layout.dragBusy)
        assertEquals(sunday, layout.weekStart)
        assertEquals(originWindow.day, layout.daily.visibleWindow().day)
        assertNull(layout.overview.externalDragPreview)
        assertNull(layout.daily.externalDragPreview)
        assertSame(originalItems, layout.overview.items)
        assertSame(originalItems, layout.daily.items)
    }

    @Test fun resizingDuringActiveCrossDayDragCancelsBackToOriginWindow() {
        val context = RuntimeEnvironment.getApplication()
        resetPreferences(context)
        val layout = linked(context)
        val original = item()
        layout.items = listOf(original)
        size(layout, 840, 760)
        val originWindow = layout.daily.visibleWindow()
        val destination = sunday.plusWeeks(1).plusDays(4)
        val preview = CalendarDragPreview(original, 4, 16f * 60f, 17f * 60f, destination)

        // Represent the long-press owner directly so resize invokes the same
        // cancelGesture path as a finger-held drag, without a timed gesture.
        field(layout.daily, "dragged", original)
        field(layout.daily, "gestureOwner", CalendarGestureOwner.EVENT_DRAG)
        field(layout.daily, "dragOriginWeek", sunday)
        field(layout.daily, "dragOriginDayOffset", originWindow.day)
        field(layout.daily, "dragOriginSelectedDate", layout.selectedDate)
        layout.daily.onDragPreview(preview)
        layout.daily.onDragWeekEdge(1)
        layout.daily.moveWindow(4, 16f * 60f)
        assertEquals(sunday.plusWeeks(1), layout.weekStart)
        assertTrue(layout.daily.visibleWindow().startMinute > originWindow.startMinute)

        size(layout, 360, 720)

        assertEquals(CalendarGestureOwner.IDLE, layout.daily.gestureOwner)
        assertEquals(sunday, layout.weekStart)
        assertEquals(originWindow.day, layout.daily.visibleWindow().day)
        assertEquals(originWindow.startMinute, layout.daily.visibleWindow().startMinute, .01f)
        assertFalse(layout.dragBusy)
        assertNull(layout.overview.externalDragPreview)
        assertNull(layout.daily.externalDragPreview)
        assertEquals(listOf(original), layout.overview.items)
        assertEquals(listOf(original), layout.daily.items)
    }

    @Test fun dismissingRecurringMoveScopeCallsCancellationAndKeepsOriginalItem() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val original = item().copy(seriesId = "fixture-series")
        var cancellations = 0
        var acceptedScopes = 0
        val chooseScope = MainActivity::class.java.getDeclaredMethod(
            "chooseScope", ControlCenterItem::class.java,
            kotlin.jvm.functions.Function0::class.java, kotlin.jvm.functions.Function1::class.java
        ).apply { isAccessible = true }

        chooseScope.invoke(activity, original, { cancellations++ }, { _: MutationScope -> acceptedScopes++ })
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.isShowing)
        dialog.dismiss()

        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(1, cancellations)
        assertEquals(0, acceptedScopes)
        assertEquals("fixture-series", original.seriesId)
        assertEquals(item().startEpochMs, original.startEpochMs)
    }

    @Test fun acceptedDropShowsTheCanonicalCardInBothExistingPanes() {
        val context = RuntimeEnvironment.getApplication()
        resetPreferences(context)
        val layout = linked(context)
        val original = item()
        layout.items = listOf(original)
        size(layout, 840, 760)
        val overview = layout.overview
        val daily = layout.daily
        val destination = sunday.plusDays(4)
        val preview = CalendarDragPreview(original, 4, 15f * 60f, 16f * 60f, destination)

        layout.daily.onDragPreview(preview)
        layout.daily.onDragFinished(true)
        assertTrue(layout.dragBusy)
        assertEquals(preview, layout.overview.externalDragPreview)
        assertEquals(preview, layout.daily.externalDragPreview)

        val canonical = item(destination, LocalTime.of(15, 0)).copy(title = "Canonical card")
        val committed = CommittedCalendarMove.apply(layout.items, original, canonical, following = false)
        layout.items = committed
        layout.finishMove(true)

        assertFalse(layout.dragBusy)
        assertEquals(listOf(canonical), layout.overview.items)
        assertEquals(listOf(canonical), layout.daily.items)
        assertNull(layout.overview.externalDragPreview)
        assertNull(layout.daily.externalDragPreview)
        assertSame(overview, layout.getChildAt(0))
        assertSame(daily, detail(layout).getChildAt(0))
    }

    @Test fun displayZoneDropKeepsItsInstantWhenAlarmZoneCrossesMidnightAndDst() {
        val newYork = ZoneId.of("America/New_York")
        val tokyo = ZoneId.of("Asia/Tokyo")
        val dropTime = LocalTime.of(23, 30)

        val spring = CalendarInteractionPolicy.moveCandidate(
            LocalDate.of(2026, 3, 8), dropTime, newYork, tokyo
        )
        assertEquals(tokyo, spring.timezone)
        assertEquals(LocalDate.of(2026, 3, 9), spring.localDate)
        assertEquals(LocalTime.of(12, 30), spring.localTime)
        assertEquals(Instant.parse("2026-03-09T03:30:00Z"), spring.instant)

        val fall = CalendarInteractionPolicy.moveCandidate(
            LocalDate.of(2026, 11, 1), dropTime, newYork, tokyo
        )
        assertEquals(tokyo, fall.timezone)
        assertEquals(LocalDate.of(2026, 11, 2), fall.localDate)
        assertEquals(LocalTime.of(13, 30), fall.localTime)
        assertEquals(Instant.parse("2026-11-02T04:30:00Z"), fall.instant)
    }

    private fun moveSlider(dialog: Dialog, description: String, startX: Float, endX: Float) {
        val slider = findDescription(dialog.findViewById(android.R.id.content), description) as SeekBar
        slider.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(48, View.MeasureSpec.EXACTLY))
        slider.layout(0, 0, 320, 48)
        for ((action, x) in listOf(MotionEvent.ACTION_DOWN to startX, MotionEvent.ACTION_MOVE to endX,
            MotionEvent.ACTION_UP to endX)) {
            val event = MotionEvent.obtain(0L, 1L, action, x, 24f, 0)
            try { slider.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    private fun findText(root: View?, text: String): TextView? {
        if (root is TextView && root.text.toString() == text) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            findText(root.getChildAt(index), text)?.let { return it }
        }
        return null
    }

    private fun findDescription(root: View?, description: String): View? {
        if (root?.contentDescription == description) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            findDescription(root.getChildAt(index), description)?.let { return it }
        }
        return null
    }

    private fun field(target: Any, name: String, value: Any?) {
        WeekCalendarView::class.java.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
}
