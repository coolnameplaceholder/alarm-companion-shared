package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.context.ContextCursor
import com.openai.alarmcompanion.data.SqliteConditionalStore.StoredPlan
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class ContextRoutinePresentationTest {
    private val start = Instant.parse("2026-11-30T23:00:00Z").toEpochMilli()
    private val cutoff = Instant.parse("2026-12-01T05:00:00Z").toEpochMilli()
    private fun row(id: String, routine: String? = "routine", shift: Long = 0, consumed: Boolean = false, canceled: Boolean = false): StoredPlan {
        val definition = JSONObject().put("timezone", "America/New_York")
        if (routine != null) definition.put("daily_cycle", JSONObject().put("routine_id", routine).put("cycle_date", "2026-11-30")
            .put("window_start_epoch_ms", start + shift).put("cutoff_epoch_ms", cutoff + shift).put("alarm_id", "alarm-$id").put("alarm_revision", 1))
        return StoredPlan(id, 1, "hash", "grant", "device", definition.toString(), ContextCursor(activationEpochMs = start,
            activationElapsedMs = 0, generation = 1, bootId = "boot"), "live", canceled, consumed)
    }

    @Test fun thirtyChildrenRenderOneRoutineAndPreserveOrdinaryPlans() {
        val rows = (0..29).map { row("night-$it", shift = it * 86_400_000L) } + row("ordinary", routine = null)
        assertEquals(listOf("ordinary", "night-0"), ContextRoutinePresentation.visible(rows, start + 60_000).map { it.planId })
    }
    @Test fun todaysCompletedCycleDoesNotMasqueradeAsTomorrowsReminder() {
        val rows = listOf(row("today", consumed = true), row("tomorrow", shift = 86_400_000L))
        assertEquals("today", ContextRoutinePresentation.visible(rows, cutoff - 1).single().planId)
        assertEquals("tomorrow", ContextRoutinePresentation.visible(rows, cutoff).single().planId)
    }
    @Test fun eachRoutineRemainsIndependentAndCanceledHistoryRetained() {
        val rows = listOf(row("night", canceled = true), row("morning", routine = "other"))
        assertEquals(2, ContextRoutinePresentation.visible(rows, start + 1).size)
        assertTrue(ContextRoutinePresentation.visible(rows, start + 1).first().canceled)
    }
    @Test fun midnightCutoffIsDisplayedInRoutineTimezoneWithFollowingDate() {
        assertEquals("Every day · 6:00 PM–12:00 AM", ContextRoutinePresentation.window(row("night")))
        assertEquals("Dec 1 · 12:00 AM", ContextRoutinePresentation.cutoff(row("night")))
    }
    @Test fun malformedOptionalMetadataDoesNotHideAnOrdinaryPlan() {
        val old = row("old", routine = null)
        assertNull(ContextRoutinePresentation.cycle(old))
        assertEquals(listOf(old), ContextRoutinePresentation.visible(listOf(old), start))
    }
}
