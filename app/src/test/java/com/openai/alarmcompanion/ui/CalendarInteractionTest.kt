package com.openai.alarmcompanion.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import com.openai.alarmcompanion.core.ScheduleEntityKind
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Deterministic UI-level interaction checks; all schedules are local fixtures. */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CalendarInteractionTest {
    private val sunday = LocalDate.of(2026, 9, 27)
    private val zone = ZoneId.systemDefault()

    private fun item(
        date: LocalDate = sunday,
        time: LocalTime = LocalTime.NOON,
        durationMinutes: Int = 60,
        kind: ScheduleEntityKind = ScheduleEntityKind.EVENT,
        id: String = "fixture"
    ): ControlCenterItem {
        val start = date.atTime(time).atZone(zone).toInstant().toEpochMilli()
        return ControlCenterItem(
            stableId = id,
            title = "Interaction fixture",
            startEpochMs = start,
            endEpochMs = start + durationMinutes * 60_000L,
            source = ControlItemSource.CALENDAR,
            entityKind = kind
        )
    }

    private fun resetDailyViewport(hourDp: Float = 80f) {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE)
            .edit().putFloat("hour_dp", hourDp).putFloat("scroll_px", 9f * hourDp)
            .putInt("day_offset", 0).putBoolean("magnifier_zoom_v2", true).commit()
    }

    private fun resetLinkedPreferences() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("calendar_layer_v1", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("daily_interaction", false).commit()
        context.getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE)
            .edit().putFloat("hour_dp", 144f).putFloat("scroll_px", 9f * 144f).putInt("day_offset", 0).commit()
    }

    private fun size(view: View, width: Int = 840, height: Int = 760) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        bitmap.recycle()
    }

    private fun send(view: View, action: Int, x: Float, y: Float, down: Long, at: Long) {
        val event = MotionEvent.obtain(down, at, action, x, y, 0)
        try {
            view.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun sendThroughDispatch(view: View, action: Int, x: Float, y: Float, down: Long, at: Long) {
        val event = MotionEvent.obtain(down, at, action, x, y, 0)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun sendTwoPointers(view: View, action: Int, firstX: Float, firstY: Float, secondX: Float, secondY: Float, down: Long, at: Long) {
        val properties = Array(2) { index ->
            MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coordinates = arrayOf(firstX to firstY, secondX to secondY).map { (x, y) ->
            MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
        }.toTypedArray()
        val event = MotionEvent.obtain(down, at, action, 2, properties, coordinates, 0, 0, 1f, 1f, 0, 0, 0, 0)
        try {
            view.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    @Test fun overviewStartsAtTenToEightAndExpandsForEarlierOrLaterItems() {
        val empty = WeekCalendarView(RuntimeEnvironment.getApplication()).apply {
            overviewMode = true
            weekStart = sunday
        }
        assertEquals(600f to 1200f, empty.overviewRange())

        val expanded = WeekCalendarView(RuntimeEnvironment.getApplication()).apply {
            overviewMode = true
            weekStart = sunday
            items = listOf(
                item(time = LocalTime.of(6, 25), durationMinutes = 50, id = "early"),
                item(time = LocalTime.of(23, 10), durationMinutes = 20, id = "late")
            )
        }
        assertEquals(360f, expanded.overviewRange().first)
        assertEquals(1440f, expanded.overviewRange().second)

        val reminder = CalendarInteractionPolicy.durationMinutes(
            item(time = LocalTime.of(8, 0), durationMinutes = 45, kind = ScheduleEntityKind.REMINDER)
        )
        assertEquals(1f, reminder)
    }

    @Test fun crowdedReminderHeightIsBoundedByPopulatedTextNotLegacyDuration() {
        val view=DailyCalendarView(RuntimeEnvironment.getApplication())
        val reminder=item(kind=ScheduleEntityKind.REMINDER,durationMinutes=60).copy(title="A very long reminder title in a crowded overlap lane")
        val measure=WeekCalendarView::class.java.getDeclaredMethod("reminderHeight",ControlCenterItem::class.java,Float::class.javaPrimitiveType).apply{isAccessible=true}
        val height=measure.invoke(view,reminder,80f) as Float
        assertTrue("A narrow reminder should ellipsize after two lines, not grow into an hour",height in 40f..68f)
        assertEquals(1f,CalendarInteractionPolicy.durationMinutes(reminder))
    }

    @Test fun dailyHorizontalDaySwipeNavigatesOnceAndDoesNotMutateTheSchedule() {
        val daily = DailyCalendarView(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            selectedDate = sunday.plusDays(3)
        }
        size(daily)
        var navigation = 0
        daily.onDayNavigate = { navigation += it }

        val down = android.os.SystemClock.uptimeMillis()
        send(daily, MotionEvent.ACTION_DOWN, 500f, 360f, down, down)
        send(daily, MotionEvent.ACTION_MOVE, 350f, 360f, down, down + 100)
        send(daily, MotionEvent.ACTION_UP, 350f, 360f, down, down + 120)

        assertEquals(1, navigation)
        assertEquals(sunday, daily.weekStart)
        assertEquals(sunday.plusDays(3), daily.selectedDate)
    }

    @Test fun foldedDailySwipeCrossesWeekAndRetainsMinuteOffsetAndZoom() {
        resetLinkedPreferences()
        val linked=LinkedWeekLayout(RuntimeEnvironment.getApplication()).apply{
            weekStart=LocalDate.of(2026,10,4)
            selectedDate=LocalDate.of(2026,10,4)
            setDailyInteraction(true)
        }
        size(linked,360,800)
        linked.daily.moveWindow(0,510f)
        linked.daily.changeZoom(1.1f)
        val minute=linked.daily.visibleWindow().startMinute
        val hour=WeekCalendarView::class.java.getDeclaredField("hourDp").apply{isAccessible=true}.getFloat(linked.daily)
        var callbacks=0;linked.onDayNavigate={callbacks++}
        val down=android.os.SystemClock.uptimeMillis()
        send(linked.daily,MotionEvent.ACTION_DOWN,250f,360f,down,down)
        send(linked.daily,MotionEvent.ACTION_MOVE,330f,365f,down,down+100)
        send(linked.daily,MotionEvent.ACTION_UP,330f,365f,down,down+120)
        assertEquals(1,callbacks)
        assertEquals(LocalDate.of(2026,10,3),linked.selectedDate)
        assertEquals(LocalDate.of(2026,9,27),linked.weekStart)
        assertEquals(minute,linked.daily.visibleWindow().startMinute,2f)
        assertEquals(hour,WeekCalendarView::class.java.getDeclaredField("hourDp").apply{isAccessible=true}.getFloat(linked.daily),.001f)
    }

    @Test fun overviewRangeIncludesReminderAtMinimalDurationAndPreservesWeekBaseline() {
        val view = WeekCalendarView(RuntimeEnvironment.getApplication()).apply {
            overviewMode = true
            weekStart = sunday
            items = listOf(item(time = LocalTime.of(8, 1), durationMinutes = 90, kind = ScheduleEntityKind.REMINDER))
        }
        assertEquals(480f, view.overviewRange().first)
        assertEquals(1200f, view.overviewRange().second)
    }

    @Test fun cancelledEventMoveClearsPreviewWithoutCommitting() {
        resetDailyViewport()
        val event = item()
        val view = DailyCalendarView(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            items = listOf(event)
        }
        size(view)
        var commits = 0
        var lastPreview: CalendarDragPreview? = null
        view.onMove = { _, _, _ -> commits++ }
        view.onDragPreview = { lastPreview = it }

        val hitsField = WeekCalendarView::class.java.getDeclaredField("hits").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val hits = hitsField.get(view) as List<Any>
        assertTrue("Fixture event should be rendered and hittable", hits.isNotEmpty())
        val hit = hits.first()
        val rect = hit.javaClass.getDeclaredField("rect").apply { isAccessible = true }.get(hit) as android.graphics.RectF
        val x = rect.centerX()
        val y = rect.centerY()
        val down = android.os.SystemClock.uptimeMillis()
        send(view, MotionEvent.ACTION_DOWN, x, y, down, down)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(800, TimeUnit.MILLISECONDS)
        assertEquals(CalendarGestureOwner.EVENT_DRAG, view.gestureOwner)
        assertTrue(lastPreview != null)

        send(view, MotionEvent.ACTION_MOVE, x + 35f, y + 80f, down, down + 850)
        send(view, MotionEvent.ACTION_CANCEL, x + 35f, y + 80f, down, down + 900)

        assertEquals(0, commits)
        assertNull(lastPreview)
        assertEquals(CalendarGestureOwner.IDLE, view.gestureOwner)
    }

    @Test fun stationaryLongPressOnOddMinuteDoesNotCommitOrSnapTheOriginalTime() {
        resetDailyViewport()
        val event = item(time = LocalTime.of(12, 17), durationMinutes = 35)
        val view = DailyCalendarView(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            items = listOf(event)
        }
        size(view)
        var commits = 0
        var preview: CalendarDragPreview? = null
        view.onMove = { _, _, _ -> commits++ }
        view.onDragPreview = { preview = it }

        val hits = WeekCalendarView::class.java.getDeclaredField("hits").apply { isAccessible = true }
            .get(view) as List<*>
        val hit = hits.single()!!
        val rect = hit.javaClass.getDeclaredField("rect").apply { isAccessible = true }.get(hit) as android.graphics.RectF
        val x = rect.centerX()
        val y = rect.centerY()
        val down = android.os.SystemClock.uptimeMillis()
        send(view, MotionEvent.ACTION_DOWN, x, y, down, down)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(800, TimeUnit.MILLISECONDS)

        assertEquals(CalendarGestureOwner.EVENT_DRAG, view.gestureOwner)
        assertEquals(12 * 60 + 17f, preview?.startMinute ?: -1f, .01f)
        assertEquals(35f, (preview?.endMinute ?: 0f) - (preview?.startMinute ?: 0f), .01f)
        send(view, MotionEvent.ACTION_UP, x, y, down, down + 850)

        assertEquals(0, commits)
        assertEquals(LocalTime.of(12, 17), LocalTime.ofInstant(java.time.Instant.ofEpochMilli(event.startEpochMs), zone))
        assertNull(preview)
        assertEquals(CalendarGestureOwner.IDLE, view.gestureOwner)
    }

    @Test fun activeMoveExposesDurationGuidesAndCommitsExactlyOnce() {
        resetDailyViewport()
        val event = item(durationMinutes = 75)
        val view = DailyCalendarView(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            items = listOf(event)
        }
        size(view)
        var commits = 0
        var committed: Triple<ControlCenterItem, LocalDate, LocalTime>? = null
        var preview: CalendarDragPreview? = null
        view.onMove = { item, date, time -> commits++; committed = Triple(item, date, time) }
        view.onDragPreview = { preview = it }

        val hits = WeekCalendarView::class.java.getDeclaredField("hits").apply { isAccessible = true }
            .get(view) as List<*>
        val hit = hits.first()!!
        val rect = hit.javaClass.getDeclaredField("rect").apply { isAccessible = true }.get(hit) as android.graphics.RectF
        val x = rect.centerX()
        val y = rect.centerY()
        val down = android.os.SystemClock.uptimeMillis()
        send(view, MotionEvent.ACTION_DOWN, x, y, down, down)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(800, TimeUnit.MILLISECONDS)
        assertEquals(CalendarGestureOwner.EVENT_DRAG, view.gestureOwner)
        val initial = preview ?: error("Long press must publish its drag guides")
        assertEquals(event, initial.item)
        assertEquals(75f, initial.endMinute - initial.startMinute, .01f)

        send(view, MotionEvent.ACTION_MOVE, x, y + 90f, down, down + 850)
        val moved = preview ?: error("Active drag must continue publishing proposed guides")
        assertEquals(75f, moved.endMinute - moved.startMinute, .01f)
        send(view, MotionEvent.ACTION_UP, x, y + 90f, down, down + 900)

        assertEquals(1, commits)
        assertEquals(event, committed?.first)
        assertEquals(sunday, committed?.second)
        assertEquals(CalendarGestureOwner.IDLE, view.gestureOwner)
        assertEquals(sunday, preview?.date)
    }

    @Test fun activeMoveOwnsSecondPointerAndCannotNavigateOrZoom() {
        val event = item(durationMinutes = 45)
        val context = RuntimeEnvironment.getApplication()
        resetDailyViewport(96f)
        context.getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE)
            .edit().putFloat("hour_dp", 96f).commit()
        val view = DailyCalendarView(context).apply {
            weekStart = sunday
            selectedDate = sunday.plusDays(3)
            items = listOf(event)
        }
        size(view)
        var moveCommits = 0
        var navigation = 0
        var previews = 0
        view.onMove = { _, _, _ -> moveCommits++ }
        view.onNavigate = { navigation += it }
        view.onDragPreview = { if (it != null) previews++ }

        val hits = WeekCalendarView::class.java.getDeclaredField("hits").apply { isAccessible = true }
            .get(view) as List<*>
        val hit = hits.first()!!
        val rect = hit.javaClass.getDeclaredField("rect").apply { isAccessible = true }.get(hit) as android.graphics.RectF
        val x = rect.centerX()
        val y = rect.centerY()
        val down = android.os.SystemClock.uptimeMillis()
        send(view, MotionEvent.ACTION_DOWN, x, y, down, down)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(800, TimeUnit.MILLISECONDS)
        assertEquals(CalendarGestureOwner.EVENT_DRAG, view.gestureOwner)

        // A second pointer and a pinch-like move are deliberately routed while
        // the long-press move owns the stream.
        sendTwoPointers(view, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), x, y, x + 120f, y, down, down + 820)
        sendTwoPointers(view, MotionEvent.ACTION_MOVE, x + 100f, y + 100f, x + 180f, y + 120f, down, down + 860)
        sendTwoPointers(view, MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), x + 100f, y + 100f, x + 180f, y + 120f, down, down + 880)
        send(view, MotionEvent.ACTION_UP, x + 100f, y + 100f, down, down + 900)

        assertEquals(1, moveCommits)
        assertEquals(0, navigation)
        assertEquals(sunday, view.weekStart)
        assertEquals(sunday.plusDays(3), view.selectedDate)
        assertEquals(96f, context.getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE).getFloat("hour_dp", 0f))
        assertTrue("The drag preview should remain active through the second-pointer sequence", previews >= 2)
    }

    @Test fun liftingPrimaryPointerCancelsMoveAndSwallowsRemainingPointerTail() {
        resetDailyViewport()
        val event = item()
        val view = DailyCalendarView(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            selectedDate = sunday.plusDays(3)
            items = listOf(event)
        }
        size(view)
        var commits = 0
        var navigation = 0
        view.onMove = { _, _, _ -> commits++ }
        view.onNavigate = { navigation += it }

        val hits = WeekCalendarView::class.java.getDeclaredField("hits").apply { isAccessible = true }
            .get(view) as List<*>
        val hit = hits.single()!!
        val rect = hit.javaClass.getDeclaredField("rect").apply { isAccessible = true }.get(hit) as android.graphics.RectF
        val x = rect.centerX()
        val y = rect.centerY()
        val down = android.os.SystemClock.uptimeMillis()
        send(view, MotionEvent.ACTION_DOWN, x, y, down, down)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(800, TimeUnit.MILLISECONDS)
        assertEquals(CalendarGestureOwner.EVENT_DRAG, view.gestureOwner)

        sendTwoPointers(view, MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), x, y, x + 20f, y, down, down + 820)
        // Pointer index zero is the original long-press owner. Losing it cancels
        // the preview and must not promote the secondary pointer into a move.
        sendTwoPointers(view, MotionEvent.ACTION_POINTER_UP, x, y, x + 20f, y, down, down + 840)
        assertEquals(CalendarGestureOwner.IDLE, view.gestureOwner)
        send(view, MotionEvent.ACTION_MOVE, x + 120f, y + 100f, down, down + 860)
        send(view, MotionEvent.ACTION_UP, x + 120f, y + 100f, down, down + 880)

        assertEquals(0, commits)
        assertEquals(0, navigation)
        assertEquals(sunday.plusDays(3), view.selectedDate)
    }

    @Test fun linkedWeekKeepsSaturdayAndSundayOnOppositeWeekEdges() {
        resetLinkedPreferences()
        val linked = LinkedWeekLayout(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            selectedDate = sunday.plusDays(3)
        }
        val changed = mutableListOf<LocalDate>()
        linked.onWeekChange = { changed += it }

        linked.overview.onWeekEdge(1)
        assertEquals(sunday.plusWeeks(1), linked.overview.weekStart)
        assertEquals(sunday.plusWeeks(1).plusDays(6), linked.selectedDate)
        assertEquals(sunday.plusWeeks(1).plusDays(6), linked.overview.selectedDate)

        linked.overview.onWeekEdge(-1)
        assertEquals(sunday, linked.overview.weekStart)
        assertEquals(sunday, linked.selectedDate)
        assertEquals(sunday, linked.overview.selectedDate)
        assertEquals(listOf(sunday.plusWeeks(1).plusDays(6), sunday), changed)
    }

    @Test fun linkedItemAssignmentIsAtomicAndResizeRetainsDailyZoomAndDate() {
        resetLinkedPreferences()
        val linked = LinkedWeekLayout(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            selectedDate = sunday.plusDays(4)
        }
        val sharedItems = listOf(item(id = "first"), item(time = LocalTime.of(15, 0), id = "second"))
        linked.items = sharedItems
        assertTrue(linked.overview.items === sharedItems)
        assertTrue(linked.daily.items === sharedItems)

        size(linked, width = 840, height = 760)
        linked.daily.changeZoom(1.5f)
        linked.daily.saveViewport()
        val savedZoom = RuntimeEnvironment.getApplication()
            .getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE)
            .getFloat("hour_dp", 0f)
        assertTrue(savedZoom > 0f)
        linked.setDailyInteraction(true)
        assertTrue(linked.dailyInteractionActive)
        size(linked, width = 360, height = 720)
        assertEquals(sunday.plusDays(4), linked.selectedDate)
        assertEquals(sunday.plusDays(4), linked.daily.selectedDate)
        assertEquals(savedZoom, RuntimeEnvironment.getApplication()
            .getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE)
            .getFloat("hour_dp", 0f))
        linked.setDailyInteraction(false)
        assertFalse(linked.dailyInteractionActive)
    }

    @Test fun staleMinimumLensZoomMigratesOnceToARealMagnifierWithoutLosingTimeAnchor() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("week_lens_v1", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().putFloat("hour_dp", 40f).putFloat("scroll_px", 360f).commit()

        val daily = DailyCalendarView(context)
        val hour = WeekCalendarView::class.java.getDeclaredField("hourDp").apply { isAccessible = true }.getFloat(daily)
        val scroll = WeekCalendarView::class.java.getDeclaredField("verticalScrollPx").apply { isAccessible = true }.getFloat(daily)

        assertEquals(144f, hour, .001f)
        assertEquals(1296f, scroll, .001f)
        assertTrue(prefs.getBoolean("magnifier_zoom_v2", false))

        // Once migrated, an intentional user zoom-out is retained.
        prefs.edit().putFloat("hour_dp", 64f).putFloat("scroll_px", 576f).commit()
        val restored = DailyCalendarView(context)
        assertEquals(64f, WeekCalendarView::class.java.getDeclaredField("hourDp").apply { isAccessible = true }.getFloat(restored), .001f)
    }

    @Test fun foldedWeekHasFullHeightLayersAndExplicitDailyOwnership() {
        resetLinkedPreferences()
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("calendar_layer_v1", android.content.Context.MODE_PRIVATE).edit()
            .clear().putBoolean("daily_interaction", true).commit()
        val linked = LinkedWeekLayout(context).apply { weekStart = sunday; selectedDate = sunday.plusDays(3) }

        size(linked, width = 400, height = 880)
        val detail = linked.getChildAt(1) as android.widget.FrameLayout
        assertFalse(linked.dailyInteractionActive)
        assertEquals(880, detail.height)
        assertEquals(400, detail.width)
        assertEquals(1f, linked.daily.surfaceOpacity, .001f)
        val opacity = linked.daily.alpha

        linked.setDailyInteraction(true)
        size(linked, width = 400, height = 880)
        assertEquals(880, detail.height)
        assertEquals(1f, linked.daily.surfaceOpacity, .001f)
        assertEquals(opacity, linked.daily.alpha, .001f)
    }

    @Test fun foldedNavigationModeRoutesDailyOverlayTouchToWeekLens() {
        resetLinkedPreferences()
        val linked = LinkedWeekLayout(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            selectedDate = sunday.plusDays(3)
        }
        size(linked, width = 360, height = 800)
        val x = 32f + (360f - 32f) / 14f // center of the first Sunday column
        val y = 640f // within the translucent Daily foreground, away from its mode button
        val down = android.os.SystemClock.uptimeMillis()

        sendThroughDispatch(linked, MotionEvent.ACTION_DOWN, x, y, down, down)
        assertEquals(CalendarGestureOwner.WEEK_LENS, linked.overview.gestureOwner)
        assertEquals(sunday, linked.selectedDate)
        sendThroughDispatch(linked, MotionEvent.ACTION_UP, x, y, down, down + 80)

        assertEquals(sunday, linked.overview.selectedDate)
        assertEquals(sunday, linked.daily.selectedDate)
    }

    @Test fun foldedDailyHorizontalSwipeNavigatesTheSelectedDateWithoutMovingTheWeekLens() {
        resetLinkedPreferences()
        val linked = LinkedWeekLayout(RuntimeEnvironment.getApplication()).apply {
            weekStart = sunday
            selectedDate = sunday.plusDays(3)
        }
        size(linked, width = 360, height = 800)
        linked.setDailyInteraction(true)
        size(linked, width = 360, height = 800)
        assertTrue(linked.dailyInteractionActive)
        var navigations=0;var moves=0
        linked.onDayNavigate={navigations++};linked.onMove={_,_,_->moves++}

        val down = android.os.SystemClock.uptimeMillis()
        sendThroughDispatch(linked, MotionEvent.ACTION_DOWN, 230f, 560f, down, down)
        sendThroughDispatch(linked, MotionEvent.ACTION_MOVE, 90f, 560f, down, down + 100)
        sendThroughDispatch(linked, MotionEvent.ACTION_UP, 90f, 560f, down, down + 120)

        assertEquals(1,navigations)
        assertEquals(0,moves)
        assertEquals(sunday.plusDays(4), linked.selectedDate)
        assertEquals(sunday.plusDays(4), linked.overview.selectedDate)
        assertEquals(sunday.plusDays(4), linked.daily.selectedDate)
    }
}
