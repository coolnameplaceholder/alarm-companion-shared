package com.openai.alarmcompanion.ui

import android.app.Application
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "mdpi")
class FoldedAppearanceProfilesTest {
    private fun preferences() = RuntimeEnvironment.getApplication()
        .getSharedPreferences(CalendarModeAppearancePreferences.PREFERENCES, 0)

    @Test fun legacySharedStyleSeedsBothProfilesOnceWithoutChangingLegacyOrWideKeys() {
        val context = RuntimeEnvironment.getApplication()
        val raw = preferences()
        raw.edit().clear().putFloat("folded_daily_opacity", .37f)
            .putFloat("folded_week_blur", 6.2f).putFloat("folded_daily_blur", 2.8f)
            .putFloat("week_opacity", .61f).putFloat("week_blur_dp", 9f)
            .putFloat("daily_opacity", .92f).putFloat("daily_blur_dp", 1.2f).commit()
        val oldValues = raw.all.toMap()
        val migrated = FoldedLayerStyle(.37f, 6.2f, 2.8f, 1f)
        val store = FoldedLayerAppearancePreferences(context)
        assertEquals(migrated, store.load(CalendarAppearanceMode.DAILY))
        val changed = FoldedLayerStyle(.21f, 11f, 3f, .74f)
        store.save(CalendarAppearanceMode.DAILY, changed)
        // Week must have been seeded before editing Daily, even if Week was never opened.
        assertEquals(migrated, FoldedLayerAppearancePreferences(context).load(CalendarAppearanceMode.WEEK))
        assertEquals(changed, FoldedLayerAppearancePreferences(context).load(CalendarAppearanceMode.DAILY))
        oldValues.forEach { (key, value) -> assertEquals("Legacy/wide key $key is preserved", value, raw.all[key]) }
        assertTrue(raw.all.keys.any { it.startsWith("folded_profile_v2_daily_") })
        assertTrue(raw.all.keys.any { it.startsWith("folded_profile_v2_week_") })
        // Once seeded, the v2 profiles win over later changes to the legacy values.
        raw.edit().putFloat("folded_daily_opacity", .99f).putFloat("folded_week_blur", 0f).commit()
        assertEquals(migrated, FoldedLayerAppearancePreferences(context).load(CalendarAppearanceMode.WEEK))
        assertEquals(changed, FoldedLayerAppearancePreferences(context).load(CalendarAppearanceMode.DAILY))
    }

    @Test fun allFourPropertiesPersistIndependentlyInEitherProfile() {
        preferences().edit().clear().commit()
        val context = RuntimeEnvironment.getApplication()
        val store = FoldedLayerAppearancePreferences(context)
        val daily = FoldedLayerStyle(.17f, 2.3f, 4.7f, .65f)
        val week = FoldedLayerStyle(.83f, 9.1f, 6.4f, .29f)
        store.save(CalendarAppearanceMode.DAILY, daily)
        store.save(CalendarAppearanceMode.WEEK, week)
        val reloaded = FoldedLayerAppearancePreferences(context)
        assertEquals(daily, reloaded.load(CalendarAppearanceMode.DAILY))
        assertEquals(week, reloaded.load(CalendarAppearanceMode.WEEK))
        store.save(CalendarAppearanceMode.WEEK, week.copy(dailyOpacity=.11f, dailyBlurDp=12f, weekOpacity=1f, weekBlurDp=0f))
        assertEquals(daily, reloaded.load(CalendarAppearanceMode.DAILY))
        store.save(CalendarAppearanceMode.DAILY, daily.copy(dailyOpacity=1f, dailyBlurDp=0f, weekOpacity=0f, weekBlurDp=12f))
        assertEquals(week.copy(dailyOpacity=.11f, dailyBlurDp=12f, weekOpacity=1f, weekBlurDp=0f), reloaded.load(CalendarAppearanceMode.WEEK))
    }

    @Test fun foldedModeSwitchAndWideTransitionsApplySavedStylesWithoutMutatingAnyProfile() {
        preferences().edit().clear().commit()
        val context = RuntimeEnvironment.getApplication()
        val folded = FoldedLayerAppearancePreferences(context)
        val daily = FoldedLayerStyle(.24f, 8f, 2f, .91f)
        val week = FoldedLayerStyle(.77f, 1f, 9f, .32f)
        folded.save(CalendarAppearanceMode.DAILY, daily)
        folded.save(CalendarAppearanceMode.WEEK, week)
        val wide = CalendarModeAppearancePreferences(context)
        val wideDaily = CalendarModeStyle(.86f, 4f)
        val wideWeek = CalendarModeStyle(.63f, 6f)
        wide.save(CalendarAppearanceMode.DAILY, wideDaily)
        wide.save(CalendarAppearanceMode.WEEK, wideWeek)
        val layout = LinkedWeekLayout(context)
        fun size(width: Int) {
            layout.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
            layout.layout(0, 0, width, 720)
        }
        fun assertFolded(style: FoldedLayerStyle) {
            assertEquals(style.dailyOpacity, layout.daily.alpha, .001f)
            assertEquals(style.dailyBlurDp, layout.daily.softwareBlurDp, .001f)
            assertEquals(style.weekOpacity, layout.overview.alpha, .001f)
            assertEquals(style.weekBlurDp, layout.overview.softwareBlurDp, .001f)
        }
        size(360)
        assertFolded(week)
        layout.setDailyInteraction(true)
        assertFolded(daily)
        size(840)
        assertEquals(wideDaily.opacity, layout.daily.alpha, .001f)
        // Wide panes use RenderEffect; the folded software blur fallback must be cleared.
        assertEquals(0f, layout.daily.softwareBlurDp, .001f)
        assertEquals(wideWeek.opacity, layout.overview.alpha, .001f)
        assertEquals(0f, layout.overview.softwareBlurDp, .001f)
        layout.setDailyInteraction(false)
        size(360)
        assertFolded(week)
        layout.setDailyInteraction(true)
        assertFolded(daily)
        assertEquals(daily, folded.load(CalendarAppearanceMode.DAILY))
        assertEquals(week, folded.load(CalendarAppearanceMode.WEEK))
        assertEquals(wideDaily, wide.load(CalendarAppearanceMode.DAILY))
        assertEquals(wideWeek, wide.load(CalendarAppearanceMode.WEEK))
    }
}
