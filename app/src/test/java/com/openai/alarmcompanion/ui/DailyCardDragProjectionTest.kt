package com.openai.alarmcompanion.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Local calendar fixtures only; no alarm scheduling or device output. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DailyCardDragProjectionTest {
    private val sunday = LocalDate.of(2026, 9, 27)
    private val zone = ZoneId.systemDefault()

    private fun fixture(date: LocalDate, minute: Int = 12 * 60 + 17): ControlCenterItem {
        val start = date.atTime(minute / 60, minute % 60).atZone(zone).toInstant().toEpochMilli()
        return ControlCenterItem("drag-event", "Team review", start, start + 75 * 60_000L,
            ControlItemSource.CALENDAR, notes = "Bring the agenda")
    }

    private fun draw(view: View, width: Int = 400, height: Int = 850) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, width, height)
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            view.draw(Canvas(it)); it.recycle()
        }
    }

    private fun hit(view: WeekCalendarView): Pair<RectF, ControlCenterItem> {
        val hits = WeekCalendarView::class.java.getDeclaredField("hits").apply { isAccessible = true }
            .get(view) as List<*>
        val first = requireNotNull(hits.firstOrNull())
        val rect = first.javaClass.getDeclaredField("rect").apply { isAccessible = true }.get(first) as RectF
        val item = first.javaClass.getDeclaredField("item").apply { isAccessible = true }.get(first) as ControlCenterItem
        return RectF(rect) to item
    }

    private fun send(view: View, action: Int, x: Float, y: Float, down: Long, at: Long) {
        val event = MotionEvent.obtain(down, at, action, x, y, 0)
        try { view.onTouchEvent(event) } finally { event.recycle() }
    }

    private fun daily(item: ControlCenterItem, day: Int): DailyCalendarView {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE)
            .edit().putFloat("hour_dp", 144f).putFloat("scroll_px", 9f * 144f)
            .putInt("day_offset", day).putBoolean("magnifier_zoom_v2", true).commit()
        return DailyCalendarView(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday; items = listOf(item)
            draw(this); moveWindow(day, 540f); draw(this)
        }
    }

    private fun hold(view: DailyCalendarView, rect: RectF): Triple<Long, Float, Float> {
        val down = SystemClock.uptimeMillis()
        val x = rect.centerX(); val y = rect.centerY()
        send(view, MotionEvent.ACTION_DOWN, x, y, down, down)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(650))
        assertEquals(CalendarGestureOwner.EVENT_DRAG, view.gestureOwner)
        return Triple(down, x, y)
    }

    private fun dwellAtEdge(view: DailyCalendarView, down: Long, y: Float, before: LocalDate) {
        // These tests draw an unattached View. Its postDelayed auto-scroll tick
        // does not run under Robolectric, so deliver the continued pointer stream.
        send(view, MotionEvent.ACTION_MOVE, 390f, y, down, SystemClock.uptimeMillis())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        send(view, MotionEvent.ACTION_MOVE, 390f, y, down, SystemClock.uptimeMillis())
        assertEquals(before, view.weekStart.plusDays(view.visibleWindow().day.toLong()))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60))
        send(view, MotionEvent.ACTION_MOVE, 390f, y, down, SystemClock.uptimeMillis())
    }

    @Test fun edgeDwellMovesOneDayAndProjectsSameCardInDailyAndWeekUntilCancel() {
        val original = fixture(sunday.plusDays(3))
        val daily = daily(original, 3)
        val week = WeekCalendarView(RuntimeEnvironment.getApplication()).apply {
            overviewMode = true; weekStart = sunday; items = listOf(original)
        }
        draw(week, 700, 850)
        val originalWeekRect = hit(week).first
        var proposal: CalendarDragPreview? = null
        var commits = 0
        daily.onDragPreview = { proposal = it; week.externalDragPreview = it }
        daily.onMove = { _, _, _ -> commits++ }
        val (down, _, y) = hold(daily, hit(daily).first)
        assertEquals(sunday.plusDays(3), proposal?.date)
        assertEquals(12 * 60 + 17f, proposal?.startMinute ?: -1f, .01f)
        dwellAtEdge(daily, down, y, sunday.plusDays(3))
        assertEquals(sunday.plusDays(4), proposal?.date)
        assertEquals(4, daily.visibleWindow().day)
        draw(daily)
        draw(week, 700, 850)
        assertEquals(original.startEpochMs, hit(daily).second.startEpochMs)
        assertEquals(original.startEpochMs, hit(week).second.startEpochMs)
        assertTrue(hit(week).first.left > originalWeekRect.left + 50f)
        assertEquals(listOf(original), daily.items)

        // An edge held continuously cannot race through the rest of the week.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1800))
        assertEquals(sunday.plusDays(4), proposal?.date)
        val retreatAt = SystemClock.uptimeMillis()
        send(daily, MotionEvent.ACTION_MOVE, 200f, y, down, retreatAt)
        dwellAtEdge(daily, down, y, sunday.plusDays(4))
        assertEquals(sunday.plusDays(5), proposal?.date)
        send(daily, MotionEvent.ACTION_CANCEL, 390f, y, down, SystemClock.uptimeMillis())
        assertNull(proposal)
        assertEquals(3, daily.visibleWindow().day)
        assertEquals(CalendarGestureOwner.IDLE, daily.gestureOwner)
        assertEquals(0, commits)
        draw(week, 700, 850)
        assertEquals(originalWeekRect.left, hit(week).first.left, .01f)
    }

    @Test fun saturdayCanCrossWeekAndCancelRestoresOriginWithoutMutatingEvent() {
        val original = fixture(sunday.plusDays(6))
        val view = daily(original, 6)
        var preview: CalendarDragPreview? = null
        var finishes = 0
        view.onDragPreview = { preview = it }
        view.onDragFinished = { committed -> assertFalse(committed); finishes++ }
        val (down, _, y) = hold(view, hit(view).first)
        dwellAtEdge(view, down, y, sunday.plusDays(6))
        assertEquals(sunday.plusWeeks(1), view.weekStart)
        assertEquals(sunday.plusWeeks(1), preview?.date)
        assertEquals(0, view.visibleWindow().day)
        draw(view)
        assertEquals(original.stableId, hit(view).second.stableId)
        send(view, MotionEvent.ACTION_CANCEL, 390f, y, down, down + 1400)
        assertEquals(sunday, view.weekStart)
        assertEquals(6, view.visibleWindow().day)
        assertNull(preview)
        assertEquals(1, finishes)
        assertEquals(original.startEpochMs, view.items.single().startEpochMs)
    }

    @Test fun committedDropReportsCompletionBeforeMoveAndKeepsElapsedDuration() {
        val original = fixture(sunday.plusDays(3))
        val view = daily(original, 3)
        val order = mutableListOf<String>()
        var preview: CalendarDragPreview? = null
        var moved: Triple<ControlCenterItem, LocalDate, LocalTime>? = null
        view.onDragPreview = { preview = it }
        view.onDragFinished = { committed -> assertTrue(committed); order += "finished" }
        view.onMove = { item, date, time -> order += "move"; moved = Triple(item, date, time) }
        val (down, x, y) = hold(view, hit(view).first)
        send(view, MotionEvent.ACTION_MOVE, x, y + 60f, down, down + 700)
        val proposed = requireNotNull(preview)
        val projected = WeekCalendarView::class.java.getDeclaredMethod("projectedItem", CalendarDragPreview::class.java)
            .apply { isAccessible = true }.invoke(view, proposed) as ControlCenterItem
        assertEquals(original.endEpochMs - original.startEpochMs, projected.endEpochMs - projected.startEpochMs)
        assertEquals(original.startEpochMs, view.items.single().startEpochMs)
        send(view, MotionEvent.ACTION_UP, x, y + 60f, down, down + 730)
        assertEquals(listOf("finished", "move"), order)
        assertEquals(original, moved?.first)
        assertEquals(sunday.plusDays(3), moved?.second)
        assertNotNull(preview)
        assertEquals(CalendarGestureOwner.IDLE, view.gestureOwner)
    }

    @Test fun weekCardsCannotStartMoveEvenAfterLongHold() {
        val original = fixture(sunday.plusDays(3))
        RuntimeEnvironment.getApplication().getSharedPreferences("week_view_v15", android.content.Context.MODE_PRIVATE)
            .edit().putFloat("hour_dp", 80f).putFloat("scroll_px", 6f * 80f).putInt("day_offset", 0).commit()
        val week = WeekCalendarView(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday; items = listOf(original)
        }
        draw(week, 840, 760)
        var proposed = 0
        var moved = 0
        week.onDragPreview = { if (it != null) proposed++ }
        week.onMove = { _, _, _ -> moved++ }
        val rect = hit(week).first
        val down = SystemClock.uptimeMillis()
        send(week, MotionEvent.ACTION_DOWN, rect.centerX(), rect.centerY(), down, down)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        assertTrue(week.gestureOwner != CalendarGestureOwner.EVENT_DRAG)
        send(week, MotionEvent.ACTION_UP, rect.centerX(), rect.centerY(), down, down + 730)
        assertEquals(0, proposed)
        assertEquals(0, moved)
    }
}
