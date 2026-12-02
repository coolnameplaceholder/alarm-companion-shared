package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.reconcile.MutationScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CalendarActivityHistoryTest {
    private val first = ControlCenterItem("alarm:secret-id", "Doctor visit", 1_800_000_000_000, 1_800_000_060_000,
        ControlItemSource.ALARM_COMPANION, mode = AlarmMode.VIBRATE, notes = "private note")

    @Test fun acceptedChangesDescribeOldAndNewStateWithoutTechnicalIdentity() {
        val later = first.copy(startEpochMs = first.startEpochMs + 3_600_000, endEpochMs = first.endEpochMs + 3_600_000)
        val move = CalendarHistoryText.build(CalendarHistoryAction.MOVED, first, later, MutationScope.THIS_OCCURRENCE, 1234)!!
        assertTrue(move.detail.contains("→"))
        assertEquals(first.title, move.title)
        assertEquals(1234L, move.changedAt)
        assertFalse(move.toString().contains("secret-id"))
        assertFalse(move.toString().contains("private note"))

        val urgency = CalendarHistoryText.build(CalendarHistoryAction.URGENCY_CHANGED, first, first.copy(mode = AlarmMode.URGENT))!!
        assertEquals("Delivery: No urgency → High", urgency.detail)
    }

    @Test fun editsCaptureMeaningfulFieldsAndIgnoreNoOps() {
        assertNull(CalendarHistoryText.build(CalendarHistoryAction.EDITED, first, first.copy()))
        assertNull(CalendarHistoryText.build(CalendarHistoryAction.MOVED, first, first.copy()))
        val edited = CalendarHistoryText.build(CalendarHistoryAction.EDITED, first, first.copy(title = "Follow-up", notes = "new private note"))!!
        assertTrue(edited.detail.contains("Title: Doctor visit → Follow-up"))
        assertTrue(edited.detail.contains("Notes changed"))
        assertFalse(edited.detail.contains("new private note"))
        val noteMetadata = CalendarHistoryText.build(CalendarHistoryAction.EDITED, first, first.copy(noteTitle = "Private heading", notesPreview = "title"))!!
        assertTrue(noteMetadata.detail.contains("Note title changed")); assertTrue(noteMetadata.detail.contains("Notes preview changed"))
        assertFalse(noteMetadata.detail.contains("Private heading"))
    }

    @Test fun creationAndCancellationRequireTheirRespectiveSnapshot() {
        assertNull(CalendarHistoryText.build(CalendarHistoryAction.CREATED, first, null))
        assertNull(CalendarHistoryText.build(CalendarHistoryAction.CANCELED, null, first))
        assertTrue(CalendarHistoryText.build(CalendarHistoryAction.CREATED, null, first)!!.detail.startsWith("Scheduled"))
        assertTrue(CalendarHistoryText.build(CalendarHistoryAction.CANCELED, first, null)!!.detail.startsWith("Was scheduled"))
    }

    @Test fun legacyRowsKeepStableIdsAndHistoryBeyondFormer500RowLimit() {
        val context = RuntimeEnvironment.getApplication()
        val initial = CalendarActivityHistory.recent(context, 1).firstOrNull()?.localId
        repeat(520) { index ->
            val item = first.copy(stableId = "retained-$index", title = "Retained row $index", startEpochMs = 1_700_000_000_000L + index, endEpochMs = 1_700_000_060_000L + index)
            CalendarActivityHistory.record(context, CalendarHistoryAction.CREATED, null, item)
        }
        var beforeTime: Long? = null
        var beforeId: Long? = null
        val ids = mutableListOf<Long>()
        while (true) {
            val page = CalendarActivityHistory.page(context, beforeTime, beforeId, 100, 0, Long.MAX_VALUE)
            if (page.isEmpty()) break
            ids += page.mapNotNull { it.localId }
            if (page.size < 100) break
            page.last().also { beforeTime = it.changedAt; beforeId = it.localId }
        }
        assertTrue("all newly added entries should survive", ids.size >= 520)
        assertEquals("primary keys remain unique across pages", ids.size, ids.distinct().size)
        assertTrue("legacy rows remain reachable through older keyset pages", initial == null || ids.contains(initial))
    }
}
