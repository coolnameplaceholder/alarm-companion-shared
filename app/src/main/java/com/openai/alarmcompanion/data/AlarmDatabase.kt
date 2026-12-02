package com.openai.alarmcompanion.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class AlarmDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        db.execSQL("PRAGMA synchronous=FULL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE revision_heads (
                alarm_id TEXT PRIMARY KEY NOT NULL,
                highest_revision INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE alarms (
                alarm_id TEXT PRIMARY KEY NOT NULL,
                revision INTEGER NOT NULL,
                fire_at_epoch_ms INTEGER NOT NULL,
                display_timezone TEXT NOT NULL,
                label TEXT NOT NULL,
                mode TEXT NOT NULL,
                state TEXT NOT NULL,
                created_at_epoch_ms INTEGER NOT NULL,
                updated_at_epoch_ms INTEGER NOT NULL,
                last_error_code TEXT,
                last_error_detail TEXT,
                server_command_id TEXT,
                dismissed_at_epoch_ms INTEGER,
                fired_at_epoch_ms INTEGER,
                output_started_at_epoch_ms INTEGER
                ,entity_kind TEXT NOT NULL DEFAULT 'REMINDER'
                ,duration_minutes INTEGER NOT NULL DEFAULT 0
                ,all_day INTEGER NOT NULL DEFAULT 0
                ,notes TEXT
                ,note_title TEXT
                ,notes_preview TEXT NOT NULL DEFAULT 'body'
                ,location TEXT
                ,priority_level INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE alarm_events (
                sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                alarm_id TEXT NOT NULL,
                revision INTEGER NOT NULL,
                event_type TEXT NOT NULL,
                at_epoch_ms INTEGER NOT NULL,
                detail TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_alarm_events_alarm ON alarm_events(alarm_id, sequence DESC)")
        db.execSQL("CREATE INDEX idx_alarms_rearm ON alarms(state, fire_at_epoch_ms)")
        createReconciliationTables(db)
        createRecoveryTables(db)
        createSnoozeTables(db)
        createScheduledActionTables(db)
        createDailyCycleTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createReconciliationTables(db)
        else if (oldVersion < 3) upgradeReconciliationTablesV3(db)
        if (oldVersion < 4) createRecoveryTables(db)
        if (oldVersion < 5) createSnoozeTables(db)
        if (oldVersion < 6) {
            // The deployed Worker accepted these reports, but the v5 client rejected its
            // success response shape. Re-send with the same acknowledgement IDs; the
            // Worker deduplicates them. Do not revive unrelated permanent 4xx failures.
            db.execSQL(
                """UPDATE device_report_outbox
                   SET retryable = 1, attempt_count = 0, last_attempt_at_epoch_ms = NULL
                   WHERE delivered_at_epoch_ms IS NULL AND retryable = 0
                     AND last_failure_code = 'malformed_response'"""
            )
        }
        if (oldVersion < 7) upgradeReportOutboxV7(db)
        if (oldVersion < 8) {
            db.execSQL("ALTER TABLE alarms ADD COLUMN entity_kind TEXT NOT NULL DEFAULT 'REMINDER'")
            db.execSQL("ALTER TABLE alarms ADD COLUMN duration_minutes INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE alarms ADD COLUMN all_day INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE alarms ADD COLUMN notes TEXT")
            db.execSQL("ALTER TABLE alarms ADD COLUMN location TEXT")
        }
        if (oldVersion < 9) db.execSQL("ALTER TABLE alarms ADD COLUMN priority_level INTEGER NOT NULL DEFAULT 2")
        if (oldVersion < 10) db.execSQL("UPDATE alarms SET priority_level=CASE priority_level WHEN 4 THEN 3 WHEN 3 THEN 2 WHEN 2 THEN 0 ELSE priority_level END")
        if (oldVersion < 11) db.execSQL("UPDATE alarms SET priority_level=CASE WHEN priority_level>=2 THEN 2 ELSE 1 END")
        if (oldVersion < 12) createScheduledActionTables(db)
        if (oldVersion < 13) {
            db.execSQL("ALTER TABLE alarms ADD COLUMN note_title TEXT")
            db.execSQL("ALTER TABLE alarms ADD COLUMN notes_preview TEXT NOT NULL DEFAULT 'body'")
        }
        if (oldVersion < 14) createDailyCycleTable(db)
        if (newVersion > DATABASE_VERSION) error("Unsupported future schema version: $newVersion")
    }

    private fun createDailyCycleTable(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE daily_cycle_alarms (
            alarm_id TEXT NOT NULL, revision INTEGER NOT NULL,
            routine_id TEXT NOT NULL, cycle_date TEXT NOT NULL, cutoff_at INTEGER NOT NULL,
            qualified_at INTEGER, early_fire_at INTEGER, first_fired_at INTEGER,
            suppressed INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(alarm_id, revision)
        )""")
    }

    private fun createReconciliationTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS device_report_outbox (
                acknowledgement_id TEXT PRIMARY KEY NOT NULL,
                alarm_id TEXT NOT NULL,
                revision INTEGER NOT NULL,
                state TEXT NOT NULL,
                observed_at_epoch_ms INTEGER NOT NULL,
                error_code TEXT,
                error_detail TEXT,
                source_event_sequence INTEGER NOT NULL DEFAULT 0,
                snoozed_until_epoch_ms INTEGER,
                snooze_count INTEGER,
                attempt_count INTEGER NOT NULL DEFAULT 0,
                last_attempt_at_epoch_ms INTEGER,
                last_failure_code TEXT,
                last_failure_detail TEXT,
                retryable INTEGER NOT NULL DEFAULT 1,
                delivered_at_epoch_ms INTEGER,
                UNIQUE(alarm_id, revision, state, source_event_sequence)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_device_report_outbox_pending ON device_report_outbox(delivered_at_epoch_ms, observed_at_epoch_ms)"
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_device_report_outbox_non_snooze ON device_report_outbox(alarm_id,revision,state) WHERE state <> 'SNOOZED'")
    }

    private fun upgradeReportOutboxV7(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE device_report_outbox RENAME TO device_report_outbox_v6")
        createReconciliationTables(db)
        db.execSQL("""
            INSERT INTO device_report_outbox(
                acknowledgement_id,alarm_id,revision,state,observed_at_epoch_ms,error_code,error_detail,
                attempt_count,last_attempt_at_epoch_ms,last_failure_code,last_failure_detail,retryable,delivered_at_epoch_ms)
            SELECT acknowledgement_id,alarm_id,revision,state,observed_at_epoch_ms,error_code,error_detail,
                attempt_count,last_attempt_at_epoch_ms,last_failure_code,last_failure_detail,retryable,delivered_at_epoch_ms
            FROM device_report_outbox_v6
        """.trimIndent())
        db.execSQL("DROP TABLE device_report_outbox_v6")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_device_report_outbox_pending ON device_report_outbox(delivered_at_epoch_ms, observed_at_epoch_ms)")
    }

    private fun createRecoveryTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS alarm_recovery_marks (
                alarm_id TEXT NOT NULL,
                revision INTEGER NOT NULL,
                recovery_key TEXT NOT NULL,
                outcome TEXT NOT NULL,
                at_epoch_ms INTEGER NOT NULL,
                detail TEXT,
                PRIMARY KEY(alarm_id, revision, recovery_key)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_alarm_recovery_marks_key ON alarm_recovery_marks(recovery_key, at_epoch_ms)"
        )
    }

    private fun createSnoozeTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS pending_snoozes (
                alarm_id TEXT PRIMARY KEY NOT NULL,
                revision INTEGER NOT NULL,
                fire_at_epoch_ms INTEGER NOT NULL,
                minutes INTEGER NOT NULL,
                created_at_epoch_ms INTEGER NOT NULL
            )
        """.trimIndent())
    }

    private fun createScheduledActionTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS scheduled_actions (
                action_id TEXT PRIMARY KEY NOT NULL,
                revision INTEGER NOT NULL,
                action_type TEXT NOT NULL,
                execute_at_epoch_ms INTEGER NOT NULL,
                expires_at_epoch_ms INTEGER NOT NULL,
                state TEXT NOT NULL,
                created_at_epoch_ms INTEGER NOT NULL,
                updated_at_epoch_ms INTEGER NOT NULL,
                result_code TEXT,
                result_detail TEXT,
                reported_at_epoch_ms INTEGER
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_scheduled_actions_recovery ON scheduled_actions(state, execute_at_epoch_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_scheduled_actions_reporting ON scheduled_actions(reported_at_epoch_ms, state)")
    }

    private fun upgradeReconciliationTablesV3(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE device_report_outbox ADD COLUMN last_failure_code TEXT")
        db.execSQL("ALTER TABLE device_report_outbox ADD COLUMN last_failure_detail TEXT")
        db.execSQL("ALTER TABLE device_report_outbox ADD COLUMN retryable INTEGER NOT NULL DEFAULT 1")
    }

    companion object {
        private const val DATABASE_NAME = "alarm_companion.db"
        private const val DATABASE_VERSION = 14

        @Volatile private var instance: AlarmDatabase? = null

        fun get(context: Context): AlarmDatabase {
            val deviceContext = context.applicationContext.createDeviceProtectedStorageContext()
            return instance ?: synchronized(this) {
                instance ?: AlarmDatabase(deviceContext).also { instance = it }
            }
        }
    }
}
