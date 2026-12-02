package com.openai.alarmcompanion.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.openai.alarmcompanion.core.*

class SqliteScheduledActionStore(private val helper: AlarmDatabase) : ScheduledActionStore {
    override fun get(actionId: String): ScheduledActionRecord? = query(helper.readableDatabase, actionId)

    override fun applyDesired(desired: DesiredScheduledAction, nowEpochMs: Long): ScheduledActionApplyResult =
        helper.writableDatabase.transaction {
            val existing = query(this, desired.actionId)
            if (existing != null && existing.revision > desired.revision) {
                return@transaction ScheduledActionApplyResult(ScheduledActionApplyOutcome.STALE, existing)
            }
            if (existing != null && existing.revision == desired.revision) {
                val same = existing.type == desired.type &&
                    existing.executeAtEpochMs == desired.executeAtEpochMs &&
                    existing.expiresAtEpochMs == desired.expiresAtEpochMs &&
                    (existing.state == ScheduledActionState.CANCELLED) == desired.cancelled
                return@transaction ScheduledActionApplyResult(
                    if (same) ScheduledActionApplyOutcome.ALREADY_CURRENT else ScheduledActionApplyOutcome.CONFLICT,
                    existing
                )
            }
            val created = existing?.createdAtEpochMs ?: nowEpochMs
            val values = ContentValues().apply {
                put("action_id", desired.actionId)
                put("revision", desired.revision)
                put("action_type", desired.type.name)
                put("execute_at_epoch_ms", desired.executeAtEpochMs)
                put("expires_at_epoch_ms", desired.expiresAtEpochMs)
                put("state", if (desired.cancelled) ScheduledActionState.CANCELLED.name else ScheduledActionState.PENDING.name)
                put("created_at_epoch_ms", created)
                put("updated_at_epoch_ms", nowEpochMs)
                putNull("result_code")
                putNull("result_detail")
                putNull("reported_at_epoch_ms")
            }
            insertWithOnConflict("scheduled_actions", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            ScheduledActionApplyResult(ScheduledActionApplyOutcome.APPLIED, query(this, desired.actionId))
        }

    override fun claim(actionId: String, revision: Long, nowEpochMs: Long): ScheduledActionClaimResult =
        helper.writableDatabase.transaction {
            val record = query(this, actionId) ?: return@transaction ScheduledActionClaimResult(ScheduledActionClaimOutcome.MISSING)
            if (record.revision != revision) return@transaction ScheduledActionClaimResult(ScheduledActionClaimOutcome.STALE, record)
            if (record.state !in setOf(ScheduledActionState.PENDING, ScheduledActionState.EXECUTING)) {
                return@transaction ScheduledActionClaimResult(ScheduledActionClaimOutcome.TERMINAL, record)
            }
            if (nowEpochMs > record.expiresAtEpochMs) {
                updateTerminal(this, actionId, revision, ScheduledActionState.EXPIRED, "expired", "Execution deadline passed", nowEpochMs)
                return@transaction ScheduledActionClaimResult(ScheduledActionClaimOutcome.EXPIRED, query(this, actionId))
            }
            if (nowEpochMs < record.executeAtEpochMs) return@transaction ScheduledActionClaimResult(ScheduledActionClaimOutcome.NOT_DUE, record)
            update("scheduled_actions", ContentValues().apply {
                put("state", ScheduledActionState.EXECUTING.name)
                put("updated_at_epoch_ms", nowEpochMs)
            }, "action_id=? AND revision=?", arrayOf(actionId, revision.toString()))
            ScheduledActionClaimResult(ScheduledActionClaimOutcome.CLAIMED, query(this, actionId))
        }

    override fun markTerminal(actionId: String, revision: Long, state: ScheduledActionState, resultCode: String, resultDetail: String?, nowEpochMs: Long): Boolean {
        require(state in setOf(ScheduledActionState.EXECUTED, ScheduledActionState.FAILED, ScheduledActionState.EXPIRED))
        return helper.writableDatabase.transaction {
            val existing = query(this, actionId) ?: return@transaction false
            if (existing.revision != revision || existing.state != ScheduledActionState.EXECUTING) return@transaction false
            updateTerminal(this, actionId, revision, state, resultCode, resultDetail, nowEpochMs) == 1
        }
    }

    override fun markScheduled(actionId: String, revision: Long, nowEpochMs: Long): Boolean =
        helper.writableDatabase.update("scheduled_actions", ContentValues().apply {
            put("result_code", "scheduled"); putNull("result_detail"); put("updated_at_epoch_ms", nowEpochMs); putNull("reported_at_epoch_ms")
        }, "action_id=? AND revision=? AND state=?", arrayOf(actionId, revision.toString(), ScheduledActionState.PENDING.name)) == 1

    override fun markScheduleFailure(actionId: String, revision: Long, code: String, detail: String?, nowEpochMs: Long): Boolean =
        helper.writableDatabase.update("scheduled_actions", ContentValues().apply {
            put("result_code", code)
            if (detail == null) putNull("result_detail") else put("result_detail", detail)
            put("updated_at_epoch_ms", nowEpochMs)
        }, "action_id=? AND revision=? AND state=?", arrayOf(actionId, revision.toString(), ScheduledActionState.PENDING.name)) == 1

    override fun markReported(actionId: String, revision: Long, state: ScheduledActionState, nowEpochMs: Long): Boolean =
        helper.writableDatabase.update("scheduled_actions", ContentValues().apply { put("reported_at_epoch_ms", nowEpochMs) },
            "action_id=? AND revision=? AND state=?", arrayOf(actionId, revision.toString(), state.name)) == 1

    override fun pendingForRecovery(): List<ScheduledActionRecord> = rows(
        "state IN (?,?)", arrayOf(ScheduledActionState.PENDING.name, ScheduledActionState.EXECUTING.name), "execute_at_epoch_ms ASC", 500
    )

    override fun unreportedReportable(): List<ScheduledActionRecord> = rows(
        "reported_at_epoch_ms IS NULL AND ((state=? AND result_code='scheduled') OR state IN (?,?,?,?))",
        arrayOf(ScheduledActionState.PENDING.name, ScheduledActionState.EXECUTED.name, ScheduledActionState.CANCELLED.name, ScheduledActionState.FAILED.name, ScheduledActionState.EXPIRED.name),
        "updated_at_epoch_ms ASC", 100
    )

    override fun list(limit: Int): List<ScheduledActionRecord> = rows(null, null, "execute_at_epoch_ms DESC", limit.coerceIn(1, 500))

    private fun rows(selection: String?, args: Array<String>?, order: String, limit: Int): List<ScheduledActionRecord> =
        helper.readableDatabase.query("scheduled_actions", null, selection, args, null, null, order, limit.toString()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.record()) }
        }

    private fun query(db: SQLiteDatabase, id: String): ScheduledActionRecord? =
        db.query("scheduled_actions", null, "action_id=?", arrayOf(id), null, null, null).use { if (it.moveToFirst()) it.record() else null }

    private fun updateTerminal(db: SQLiteDatabase, id: String, revision: Long, state: ScheduledActionState, code: String, detail: String?, now: Long): Int =
        db.update("scheduled_actions", ContentValues().apply {
            put("state", state.name); put("result_code", code)
            if (detail == null) putNull("result_detail") else put("result_detail", detail)
            put("updated_at_epoch_ms", now); putNull("reported_at_epoch_ms")
        }, "action_id=? AND revision=?", arrayOf(id, revision.toString()))

    private fun Cursor.record() = ScheduledActionRecord(
        getString(getColumnIndexOrThrow("action_id")), getLong(getColumnIndexOrThrow("revision")),
        ScheduledActionType.valueOf(getString(getColumnIndexOrThrow("action_type"))), getLong(getColumnIndexOrThrow("execute_at_epoch_ms")),
        getLong(getColumnIndexOrThrow("expires_at_epoch_ms")), ScheduledActionState.valueOf(getString(getColumnIndexOrThrow("state"))),
        getLong(getColumnIndexOrThrow("created_at_epoch_ms")), getLong(getColumnIndexOrThrow("updated_at_epoch_ms")),
        getStringOrNull("result_code"), getStringOrNull("result_detail"), getLongOrNull("reported_at_epoch_ms")
    )

    private fun Cursor.getStringOrNull(name: String) = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getString(it) }
    private fun Cursor.getLongOrNull(name: String) = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getLong(it) }
}

private inline fun <T> SQLiteDatabase.transaction(block: SQLiteDatabase.() -> T): T {
    beginTransaction()
    try { return block().also { setTransactionSuccessful() } } finally { endTransaction() }
}
