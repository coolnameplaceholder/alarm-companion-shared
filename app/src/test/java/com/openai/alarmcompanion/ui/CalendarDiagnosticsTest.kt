package com.openai.alarmcompanion.ui

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class CalendarDiagnosticsTest {
    @Test fun diagnosticShapeHasOnlyEnumsAndBoundedNumbers() {
        val sample = CalendarDiagnosticSample.bounded(CalendarDiagnosticEvent.RANGE_REFRESH, CalendarDiagnosticResult.FAILED,
            Int.MAX_VALUE, Long.MAX_VALUE, -1)
        assertEquals(CalendarDiagnosticSample.MAX_COUNT, sample.count)
        assertEquals(CalendarDiagnosticSample.MAX_ELAPSED_MS, sample.elapsedMs)
        assertEquals(0L, sample.atEpochMs)
        assertFalse(CalendarDiagnosticSample::class.java.declaredFields.any { it.type == String::class.java })
    }

    @Test fun privateJournalKeepsOnlyNewestBoundedEventsAndNoFreeTextColumns() {
        val context = RuntimeEnvironment.getApplication() as Context
        repeat(260) { CalendarDiagnostics.record(context, CalendarDiagnosticEvent.CACHE_HIT, CalendarDiagnosticResult.OK, it) }
        val recent = CalendarDiagnostics.recent(context, 200)
        assertEquals(200, recent.size)
        assertEquals(259, recent.first().count)
        val db = SQLiteDatabase.openDatabase(context.getDatabasePath("calendar_diagnostics_v1.db").path, null, SQLiteDatabase.OPEN_READONLY)
        db.use {
            it.rawQuery("SELECT COUNT(*) FROM diagnostic_events", null).use { cursor -> assertTrue(cursor.moveToFirst()); assertEquals(256, cursor.getInt(0)) }
            it.rawQuery("PRAGMA table_info(diagnostic_events)", null).use { cursor ->
                val names = buildList { while (cursor.moveToNext()) add(cursor.getString(1)) }
                assertEquals(listOf("id", "event_type", "result_code", "item_count", "elapsed_ms", "at_epoch_ms"), names)
            }
        }
    }
}
