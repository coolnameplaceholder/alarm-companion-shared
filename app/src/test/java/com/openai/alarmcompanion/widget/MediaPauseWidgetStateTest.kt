package com.openai.alarmcompanion.widget

import android.content.Context
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import com.openai.alarmcompanion.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class MediaPauseWidgetStateTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("media_pause_widget", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun presetsAreIndependentAndNewWidgetUsesLastSavedMinutes() {
        val state = MediaPauseWidgetState(context)
        assertEquals(30, state.minutes(1))
        state.saveMinutes(1, 17)
        state.saveMinutes(2, 45)
        assertEquals(17, state.minutes(1))
        assertEquals(45, state.minutes(2))
        assertEquals(45, state.minutes(3))
        assertFalse(state.isConfigured(3))
        state.remove(2)
        assertEquals(17, state.minutes(1))
        assertFalse(state.isConfigured(2))
    }

    @Test fun ownershipAcceptsOnlyThisWidgetProvider() {
        val shadow = Shadows.shadowOf(AppWidgetManager.getInstance(context))
        val owned = shadow.createWidget(MediaPauseWidgetProvider::class.java, R.layout.widget_media_pause)
        val foreign = shadow.createWidget(AlarmDashboardWidgetProvider::class.java, R.layout.widget_dashboard_compact)
        shadow.addBoundWidget(owned, AppWidgetProviderInfo().apply {
            provider = ComponentName(context, MediaPauseWidgetProvider::class.java)
        })
        shadow.addBoundWidget(foreign, AppWidgetProviderInfo().apply {
            provider = ComponentName(context, AlarmDashboardWidgetProvider::class.java)
        })
        assertTrue(MediaPauseWidgetOwnership.isOwned(context, owned))
        assertFalse(MediaPauseWidgetOwnership.isOwned(context, foreign))
        assertFalse(MediaPauseWidgetOwnership.isOwned(context, AppWidgetManager.INVALID_APPWIDGET_ID))
    }

    @Test fun numericPolicyRejectsInvalidAndOutOfRangeValues() {
        assertEquals(12, MediaPauseWidgetPolicy.minutes(" 12 "))
        assertNull(MediaPauseWidgetPolicy.minutes("0"))
        assertNull(MediaPauseWidgetPolicy.minutes("10081"))
        assertNull(MediaPauseWidgetPolicy.minutes("1.5"))
        assertNull(MediaPauseWidgetPolicy.minutes("minutes"))
        assertEquals("30 min", MediaPauseWidgetPolicy.delayLabel(30))
        assertEquals("2h 30m", MediaPauseWidgetPolicy.delayLabel(150))
        assertEquals("7d", MediaPauseWidgetPolicy.delayLabel(10_080))
        assertEquals("1d\n1h 30m", MediaPauseWidgetPolicy.delayLabel(1_530))
    }

    @Test fun presetEditClearsHistoricalStatusButPreservesUncertainRequest() {
        val state = MediaPauseWidgetState(context)
        state.saveMinutes(4, 30)
        state.setStatus(4, "Last set · 1:20 AM")
        state.saveMinutes(4, 45)
        assertEquals("Tap to schedule", state.status(4))
        val request = state.begin(4, 1_000_000L)!!
        state.finish(4, request.requestId, "Connection failed · retry", true)
        state.saveMinutes(4, 60)
        assertEquals("Connection failed · retry", state.status(4))
        assertEquals(request, state.pendingRequest(4))
    }

    @Test fun debounceAndRetryKeepTheSameCanonicalRequestPerWidget() {
        val state = MediaPauseWidgetState(context)
        state.saveMinutes(1, 10)
        state.saveMinutes(2, 20)
        val first = state.begin(1, 1_000_000L)!!
        assertEquals(1_600_000L, first.executeAtEpochMs)
        assertNull(state.begin(1, 1_001_000L))
        val secondWidget = state.begin(2, 1_001_000L)!!
        assertNotEquals(first.requestId, secondWidget.requestId)
        state.finish(1, first.requestId, "Connection failed · retry", true)
        assertEquals(first, state.begin(1, 1_004_000L))
        state.finish(1, first.requestId, "Set", false)
        val next = state.begin(1, 1_008_000L)!!
        assertNotEquals(first.requestId, next.requestId)
        state.saveMinutes(1, 5)
        assertEquals(next, state.pendingRequest(1))
        assertEquals(next, state.begin(1, 1_009_000L))
        state.finish(1, next.requestId, "Set", false)
        assertEquals(1_013_000L + 5 * 60_000L, state.begin(1, 1_013_000L)!!.executeAtEpochMs)
        assertTrue(MediaPauseWidgetPolicy.acceptsTap(10_000L, 1_000L))
    }
}
