package com.openai.alarmcompanion.data

import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class AlarmDatabaseMigrationTest {
    @Test fun upgradeFromV12KeepsAlarmAndLifecycleData() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("""
                CREATE TABLE alarms (
                    alarm_id TEXT PRIMARY KEY NOT NULL, revision INTEGER NOT NULL,
                    fire_at_epoch_ms INTEGER NOT NULL, display_timezone TEXT NOT NULL,
                    label TEXT NOT NULL, mode TEXT NOT NULL, state TEXT NOT NULL,
                    created_at_epoch_ms INTEGER NOT NULL, updated_at_epoch_ms INTEGER NOT NULL,
                    last_error_code TEXT, last_error_detail TEXT, server_command_id TEXT,
                    dismissed_at_epoch_ms INTEGER, fired_at_epoch_ms INTEGER,
                    output_started_at_epoch_ms INTEGER, entity_kind TEXT NOT NULL DEFAULT 'REMINDER',
                    duration_minutes INTEGER NOT NULL DEFAULT 0, all_day INTEGER NOT NULL DEFAULT 0,
                    notes TEXT, location TEXT, priority_level INTEGER NOT NULL DEFAULT 1
                )
            """.trimIndent())
            db.execSQL("CREATE TABLE revision_heads (alarm_id TEXT PRIMARY KEY NOT NULL, highest_revision INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE pending_snoozes (alarm_id TEXT PRIMARY KEY NOT NULL, revision INTEGER NOT NULL, fire_at_epoch_ms INTEGER NOT NULL, minutes INTEGER NOT NULL, created_at_epoch_ms INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE alarm_events (sequence INTEGER PRIMARY KEY AUTOINCREMENT, alarm_id TEXT NOT NULL, revision INTEGER NOT NULL, event_type TEXT NOT NULL, at_epoch_ms INTEGER NOT NULL, detail TEXT)")
            db.execSQL("CREATE TABLE device_report_outbox (acknowledgement_id TEXT PRIMARY KEY NOT NULL, alarm_id TEXT NOT NULL, revision INTEGER NOT NULL, state TEXT NOT NULL, observed_at_epoch_ms INTEGER NOT NULL, source_event_sequence INTEGER NOT NULL, snoozed_until_epoch_ms INTEGER)")

            val originalNotes = "  Exact body\nsecond line  "
            db.execSQL("INSERT INTO alarms (alarm_id, revision, fire_at_epoch_ms, display_timezone, label, mode, state, created_at_epoch_ms, updated_at_epoch_ms, notes, location) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf("alarm-old", 7, 123456L, "UTC", "Old alarm", "AUDIBLE", "SNOOZED", 100L, 200L, originalNotes, "  Studio  "))
            db.execSQL("INSERT INTO alarms (alarm_id, revision, fire_at_epoch_ms, display_timezone, label, mode, state, created_at_epoch_ms, updated_at_epoch_ms, notes) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf("alarm-null", 4, 223456L, "UTC", "No body", "AUDIBLE", "SCHEDULED", 101L, 201L, null))
            db.execSQL("INSERT INTO revision_heads VALUES ('alarm-old', 7)")
            db.execSQL("INSERT INTO revision_heads VALUES ('alarm-null', 4)")
            db.execSQL("INSERT INTO pending_snoozes VALUES ('alarm-old', 7, 124456, 5, 300)")
            db.execSQL("INSERT INTO alarm_events (sequence, alarm_id, revision, event_type, at_epoch_ms, detail) VALUES (8, 'alarm-old', 7, 'SNOOZED', 300, '  exact detail  ')")
            db.execSQL("INSERT INTO device_report_outbox VALUES ('ack-old', 'alarm-old', 7, 'SNOOZED', 300, 8, 124456)")

            AlarmDatabase.get(RuntimeEnvironment.getApplication()).onUpgrade(db, 12, 13)

            db.rawQuery("SELECT alarm_id, revision, fire_at_epoch_ms, notes, note_title, notes_preview, location FROM alarms WHERE alarm_id='alarm-old'", null).use { row ->
                row.moveToFirst()
                assertEquals("alarm-old", row.getString(0))
                assertEquals(7, row.getInt(1))
                assertEquals(123456L, row.getLong(2))
                assertEquals(originalNotes, row.getString(3))
                assertNull(row.getString(4))
                assertEquals("body", row.getString(5))
                assertEquals("  Studio  ", row.getString(6))
            }
            db.rawQuery("SELECT revision, notes, note_title, notes_preview FROM alarms WHERE alarm_id='alarm-null'", null).use { row ->
                row.moveToFirst()
                assertEquals(4, row.getInt(0))
                assertNull(row.getString(1))
                assertNull(row.getString(2))
                assertEquals("body", row.getString(3))
            }
            db.rawQuery("SELECT highest_revision FROM revision_heads WHERE alarm_id='alarm-old'", null).use { row ->
                row.moveToFirst()
                assertEquals(7, row.getInt(0))
            }
            db.rawQuery("SELECT revision, fire_at_epoch_ms, minutes FROM pending_snoozes WHERE alarm_id='alarm-old'", null).use { row ->
                row.moveToFirst()
                assertEquals(7, row.getInt(0))
                assertEquals(124456L, row.getLong(1))
                assertEquals(5, row.getInt(2))
            }
            db.rawQuery("SELECT sequence, revision, event_type, detail FROM alarm_events WHERE alarm_id='alarm-old'", null).use { row ->
                row.moveToFirst()
                assertEquals(8L, row.getLong(0))
                assertEquals(7, row.getInt(1))
                assertEquals("SNOOZED", row.getString(2))
                assertEquals("  exact detail  ", row.getString(3))
            }
            db.rawQuery("SELECT acknowledgement_id, revision, source_event_sequence, snoozed_until_epoch_ms FROM device_report_outbox WHERE alarm_id='alarm-old'", null).use { row ->
                row.moveToFirst()
                assertEquals("ack-old", row.getString(0))
                assertEquals(7, row.getInt(1))
                assertEquals(8L, row.getLong(2))
                assertEquals(124456L, row.getLong(3))
            }
        }
    }
}
