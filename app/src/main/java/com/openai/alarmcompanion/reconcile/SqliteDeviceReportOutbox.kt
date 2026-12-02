package com.openai.alarmcompanion.reconcile

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.openai.alarmcompanion.data.AlarmDatabase

class SqliteDeviceReportOutbox(private val helper: AlarmDatabase) : DeviceReportOutbox {
    override fun enqueueIfAbsent(report: DeviceReportEnvelope): PendingDeviceReport {
        val db = helper.writableDatabase
        return db.transaction {
            val values = ContentValues().apply {
                put("acknowledgement_id", report.acknowledgementId)
                put("alarm_id", report.alarmId)
                put("revision", report.revision)
                put("state", report.state.name)
                put("observed_at_epoch_ms", report.observedAtEpochMs)
                put("source_event_sequence", report.sourceEventSequence)
                if (report.snoozedUntilEpochMs == null) putNull("snoozed_until_epoch_ms") else put("snoozed_until_epoch_ms", report.snoozedUntilEpochMs)
                if (report.snoozeCount == null) putNull("snooze_count") else put("snooze_count", report.snoozeCount)
                if (report.errorCode == null) putNull("error_code") else put("error_code", report.errorCode)
                if (report.errorDetail == null) putNull("error_detail") else put("error_detail", report.errorDetail)
                put("attempt_count", 0)
                putNull("last_attempt_at_epoch_ms")
                putNull("last_failure_code")
                putNull("last_failure_detail")
                put("retryable", 1)
                putNull("delivered_at_epoch_ms")
            }
            insertWithOnConflict("device_report_outbox", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            queryByIdentity(this, report.alarmId, report.revision, report.state, report.sourceEventSequence)
                ?: error("device report outbox insert/query failed")
        }
    }

    override fun pending(limit: Int): List<PendingDeviceReport> {
        val safeLimit = limit.coerceIn(1, 1000)
        return helper.readableDatabase.query(
            "device_report_outbox",
            null,
            "delivered_at_epoch_ms IS NULL",
            null,
            null,
            null,
            "observed_at_epoch_ms ASC, acknowledgement_id ASC",
            safeLimit.toString()
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toPendingReport()) } }
    }

    override fun hasReport(alarmId: String, revision: Long, state: DeviceReportState): Boolean =
        queryByIdentity(helper.readableDatabase, alarmId, revision, state, 0) != null

    override fun stats(): DeviceReportOutboxStats {
        val db = helper.readableDatabase
        val pendingCount = db.rawQuery(
            "SELECT COUNT(*) FROM device_report_outbox WHERE delivered_at_epoch_ms IS NULL", null
        ).use { c -> c.moveToFirst(); c.getInt(0) }
        val permanentFailureCount = db.rawQuery(
            "SELECT COUNT(*) FROM device_report_outbox WHERE delivered_at_epoch_ms IS NULL AND retryable = 0", null
        ).use { c -> c.moveToFirst(); c.getInt(0) }
        val oldest = db.rawQuery(
            "SELECT MIN(observed_at_epoch_ms) FROM device_report_outbox WHERE delivered_at_epoch_ms IS NULL", null
        ).use { c ->
            if (!c.moveToFirst() || c.isNull(0)) null else c.getLong(0)
        }
        return DeviceReportOutboxStats(pendingCount, permanentFailureCount, oldest)
    }

    override fun markAttempt(acknowledgementId: String, atEpochMs: Long) {
        val db = helper.writableDatabase
        db.execSQL(
            "UPDATE device_report_outbox SET attempt_count = attempt_count + 1, last_attempt_at_epoch_ms = ? WHERE acknowledgement_id = ? AND delivered_at_epoch_ms IS NULL",
            arrayOf(atEpochMs, acknowledgementId)
        )
    }

    override fun markFailure(
        acknowledgementId: String,
        atEpochMs: Long,
        errorCode: String,
        errorDetail: String?,
        retryable: Boolean
    ) {
        val values = ContentValues().apply {
            put("last_attempt_at_epoch_ms", atEpochMs)
            put("last_failure_code", errorCode)
            if (errorDetail == null) putNull("last_failure_detail") else put("last_failure_detail", errorDetail)
            put("retryable", if (retryable) 1 else 0)
        }
        helper.writableDatabase.update(
            "device_report_outbox",
            values,
            "acknowledgement_id = ? AND delivered_at_epoch_ms IS NULL",
            arrayOf(acknowledgementId)
        )
    }

    override fun markDelivered(acknowledgementId: String, atEpochMs: Long) {
        val values = ContentValues().apply { put("delivered_at_epoch_ms", atEpochMs) }
        helper.writableDatabase.update(
            "device_report_outbox",
            values,
            "acknowledgement_id = ? AND delivered_at_epoch_ms IS NULL",
            arrayOf(acknowledgementId)
        )
    }

    private fun queryByIdentity(
        db: SQLiteDatabase,
        alarmId: String,
        revision: Long,
        state: DeviceReportState,
        sourceEventSequence: Long
    ): PendingDeviceReport? = db.query(
        "device_report_outbox",
        null,
        if (state == DeviceReportState.SNOOZED) "alarm_id = ? AND revision = ? AND state = ? AND source_event_sequence = ?" else "alarm_id = ? AND revision = ? AND state = ?",
        if (state == DeviceReportState.SNOOZED) arrayOf(alarmId, revision.toString(), state.name, sourceEventSequence.toString()) else arrayOf(alarmId, revision.toString(), state.name),
        null,
        null,
        null,
        "1"
    ).use { cursor -> if (cursor.moveToFirst()) cursor.toPendingReport() else null }

    private fun Cursor.toPendingReport(): PendingDeviceReport = PendingDeviceReport(
        report = DeviceReportEnvelope(
            acknowledgementId = string("acknowledgement_id"),
            alarmId = string("alarm_id"),
            revision = long("revision"),
            state = DeviceReportState.valueOf(string("state")),
            observedAtEpochMs = long("observed_at_epoch_ms"),
            errorCode = nullableString("error_code"),
            errorDetail = nullableString("error_detail"),
            sourceEventSequence = long("source_event_sequence"),
            snoozedUntilEpochMs = nullableLong("snoozed_until_epoch_ms"),
            snoozeCount = nullableLong("snooze_count")?.toInt()
        ),
        deliveredAtEpochMs = nullableLong("delivered_at_epoch_ms"),
        attemptCount = long("attempt_count").toInt(),
        lastAttemptAtEpochMs = nullableLong("last_attempt_at_epoch_ms"),
        lastFailureCode = nullableString("last_failure_code"),
        lastFailureDetail = nullableString("last_failure_detail"),
        retryable = long("retryable") != 0L
    )

    private fun Cursor.string(name: String): String = getString(getColumnIndexOrThrow(name))
    private fun Cursor.long(name: String): Long = getLong(getColumnIndexOrThrow(name))
    private fun Cursor.nullableString(name: String): String? {
        val i = getColumnIndexOrThrow(name)
        return if (isNull(i)) null else getString(i)
    }
    private fun Cursor.nullableLong(name: String): Long? {
        val i = getColumnIndexOrThrow(name)
        return if (isNull(i)) null else getLong(i)
    }

    private inline fun <T> SQLiteDatabase.transaction(block: SQLiteDatabase.() -> T): T {
        beginTransaction()
        return try {
            val result = block()
            setTransactionSuccessful()
            result
        } finally {
            endTransaction()
        }
    }
}
