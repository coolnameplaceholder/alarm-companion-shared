package com.openai.alarmcompanion.data

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.openai.alarmcompanion.core.*

class SqliteAlarmStore(private val helper: AlarmDatabase) : AlarmStore {

    override fun getAlarm(alarmId: String): AlarmRecord? =
        helper.readableDatabase.query(
            "alarms", null, "alarm_id = ?", arrayOf(alarmId), null, null, null
        ).use { cursor -> if (cursor.moveToFirst()) cursor.toAlarmRecord() else null }

    override fun getHighestRevision(alarmId: String): Long? =
        highestRevision(helper.readableDatabase, alarmId)

    override fun persistSchedule(command: ScheduleAlarmCommand, nowEpochMs: Long): SchedulePersistResult {
        val db = helper.writableDatabase
        return db.transaction {
            val head = highestRevision(this, command.alarmId)
            if (head != null && head > command.revision) {
                return@transaction SchedulePersistResult(SchedulePersistOutcome.STALE, head, queryAlarm(this, command.alarmId))
            }

            val existing = queryAlarm(this, command.alarmId)
            val daily = queryDailyAlarm(this, command.alarmId, command.revision)
            if (daily != null && daily.cycle != command.dailyCycle) {
                return@transaction SchedulePersistResult(SchedulePersistOutcome.CONFLICT, head ?: command.revision, existing)
            }
            if (daily?.suppressed == true || (command.dailyCycle != null && head != command.revision &&
                    hasDailyFire(this, command.alarmId))) {
                return@transaction SchedulePersistResult(SchedulePersistOutcome.TERMINAL_DUPLICATE, head ?: command.revision, existing)
            }
            if (head == command.revision) {
                if (existing == null) {
                    return@transaction SchedulePersistResult(SchedulePersistOutcome.CONFLICT, head, null)
                }
                if (!sameSchedule(existing, command)) {
                    return@transaction SchedulePersistResult(SchedulePersistOutcome.CONFLICT, head, existing)
                }
                return@transaction when (existing.state) {
                    AlarmState.ARMED -> SchedulePersistResult(SchedulePersistOutcome.ALREADY_ARMED, head, existing)
                    AlarmState.FIRED,
                    AlarmState.OUTPUT_STARTED,
                    AlarmState.DISMISSED,
                    AlarmState.CANCELED -> SchedulePersistResult(SchedulePersistOutcome.TERMINAL_DUPLICATE, head, existing)
                    else -> {
                        val values = ContentValues().apply {
                            put("state", AlarmState.PERSISTED.name)
                            put("updated_at_epoch_ms", nowEpochMs)
                            putNull("last_error_code")
                            putNull("last_error_detail")
                        }
                        update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(command.alarmId, command.revision.toString()))
                        appendEvent(this, command.alarmId, command.revision, AlarmEventType.PERSISTED_RETRY, nowEpochMs, null)
                        SchedulePersistResult(SchedulePersistOutcome.RETRY, head, queryAlarm(this, command.alarmId))
                    }
                }
            }

            val assistanceDetail = AlarmAssistanceHistory.scheduleDetail(command, existing,
                if (existing == null) emptyList() else listEvents(command.alarmId, 1000))
            putHead(this, command.alarmId, command.revision)
            val createdAt = existing?.createdAtEpochMs ?: nowEpochMs
            val values = ContentValues().apply {
                put("alarm_id", command.alarmId)
                put("revision", command.revision)
                put("fire_at_epoch_ms", command.fireAtEpochMs)
                put("display_timezone", command.displayTimezone)
                put("label", command.label)
                put("mode", command.mode.name)
                put("entity_kind", command.entityKind.name)
                put("duration_minutes", command.durationMinutes)
                put("all_day", if (command.allDay) 1 else 0)
                if (command.notes == null) putNull("notes") else put("notes", command.notes)
                if (command.noteTitle == null) putNull("note_title") else put("note_title", command.noteTitle)
                put("notes_preview", command.notesPreview)
                if (command.location == null) putNull("location") else put("location", command.location)
                put("priority_level", command.priorityLevel)
                put("state", AlarmState.PERSISTED.name)
                put("created_at_epoch_ms", createdAt)
                put("updated_at_epoch_ms", nowEpochMs)
                putNull("last_error_code")
                putNull("last_error_detail")
                if (command.serverCommandId == null) putNull("server_command_id") else put("server_command_id", command.serverCommandId)
                putNull("dismissed_at_epoch_ms")
                putNull("fired_at_epoch_ms")
                putNull("output_started_at_epoch_ms")
            }
            insertWithOnConflict("alarms", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            command.dailyCycle?.let { insertDailyAlarm(this, command.alarmId, command.revision, it) }
            appendEvent(this, command.alarmId, command.revision, AlarmEventType.PERSISTED, nowEpochMs, assistanceDetail)
            SchedulePersistResult(SchedulePersistOutcome.NEW, command.revision, queryAlarm(this, command.alarmId))
        }
    }

    override fun markArmed(alarmId: String, revision: Long, nowEpochMs: Long): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            val record = queryAlarm(this, alarmId) ?: return@transaction false
            if (record.state !in setOf(AlarmState.PERSISTED, AlarmState.ERROR, AlarmState.ARMED)) return@transaction false
            val values = ContentValues().apply {
                put("state", AlarmState.ARMED.name)
                put("updated_at_epoch_ms", nowEpochMs)
                putNull("last_error_code")
                putNull("last_error_detail")
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(alarmId, revision.toString()))
            appendEvent(this, alarmId, revision, AlarmEventType.ARMED, nowEpochMs, null)
            true
        }
    }

    override fun markDeferredIfCurrent(alarmId:String,revision:Long,nowEpochMs:Long,detail:String):Boolean{
        val db=helper.writableDatabase
        return db.transaction{
            if(!isCurrent(this,alarmId,revision))return@transaction false
            val record=queryAlarm(this,alarmId)?:return@transaction false
            if(record.state !in setOf(AlarmState.PERSISTED,AlarmState.ERROR,AlarmState.ARMED,AlarmState.DEFERRED))return@transaction false
            update("alarms",ContentValues().apply{put("state",AlarmState.DEFERRED.name);put("updated_at_epoch_ms",nowEpochMs);putNull("last_error_code");putNull("last_error_detail")},"alarm_id = ? AND revision = ?",arrayOf(alarmId,revision.toString()))
            appendEvent(this,alarmId,revision,AlarmEventType.PERSISTED,nowEpochMs,detail);true
        }
    }

    override fun markErrorIfCurrent(
        alarmId: String,
        revision: Long,
        code: String,
        detail: String?,
        nowEpochMs: Long
    ): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            val record = queryAlarm(this, alarmId) ?: return@transaction false
            if (record.state in setOf(AlarmState.CANCELED, AlarmState.DISMISSED)) return@transaction false
            val values = ContentValues().apply {
                put("state", AlarmState.ERROR.name)
                put("updated_at_epoch_ms", nowEpochMs)
                put("last_error_code", code)
                if (detail == null) putNull("last_error_detail") else put("last_error_detail", detail)
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(alarmId, revision.toString()))
            appendEvent(this, alarmId, revision, AlarmEventType.ERROR, nowEpochMs, "$code${detail?.let { ": $it" } ?: ""}")
            true
        }
    }

    override fun persistCancel(command: CancelAlarmCommand, nowEpochMs: Long): CancelPersistResult {
        val db = helper.writableDatabase
        return db.transaction {
            val head = highestRevision(this, command.alarmId)
            if (head != null && head > command.revision) {
                return@transaction CancelPersistResult(CancelPersistOutcome.STALE, head)
            }
            val existing = queryAlarm(this, command.alarmId)
            if (head == command.revision) {
                return@transaction if (existing?.state == AlarmState.CANCELED) {
                    CancelPersistResult(CancelPersistOutcome.ALREADY_CANCELED, head)
                } else {
                    CancelPersistResult(CancelPersistOutcome.CONFLICT, head)
                }
            }

            putHead(this, command.alarmId, command.revision)
            if (existing != null) {
                val values = ContentValues().apply {
                    put("revision", command.revision)
                    put("state", AlarmState.CANCELED.name)
                    put("updated_at_epoch_ms", nowEpochMs)
                    putNull("last_error_code")
                    putNull("last_error_detail")
                    if (command.serverCommandId != null) put("server_command_id", command.serverCommandId)
                }
                update("alarms", values, "alarm_id = ?", arrayOf(command.alarmId))
            }
            // A remote cancellation supersedes any pre-scheduled local snooze replay.
            delete("pending_snoozes", "alarm_id = ?", arrayOf(command.alarmId))
            appendEvent(this, command.alarmId, command.revision, AlarmEventType.PERSISTED, nowEpochMs, "cancel_received")
            CancelPersistResult(CancelPersistOutcome.APPLIED, command.revision)
        }
    }

    override fun dailyAlarm(alarmId: String, revision: Long): DailyAlarmCheckpoint? =
        queryDailyAlarm(helper.readableDatabase, alarmId, revision)

    override fun qualifyDailyArrival(
        alarmId: String, revision: Long, cycle: DailyCycleAlarm, qualifiedAt: Long, earlyFireAt: Long
    ): DailyAlarmCheckpoint? = helper.writableDatabase.transaction {
        val daily = queryDailyAlarm(this, alarmId, revision) ?: return@transaction null
        val alarm = queryAlarm(this, alarmId) ?: return@transaction null
        if (daily.suppressed || daily.firstFiredAtEpochMs != null || daily.cycle != cycle ||
            !isCurrent(this, alarmId, revision) || alarm.state != AlarmState.ARMED || alarm.mode != AlarmMode.VIBRATE ||
            alarm.fireAtEpochMs != cycle.cutoffAtEpochMs || qualifiedAt > earlyFireAt ||
            earlyFireAt >= cycle.cutoffAtEpochMs) return@transaction null
        if (daily.earlyFireAtEpochMs != null) return@transaction daily
        update("daily_cycle_alarms", ContentValues().apply {
            put("qualified_at", qualifiedAt)
            put("early_fire_at", earlyFireAt)
        }, "alarm_id=? AND revision=?", arrayOf(alarmId, revision.toString()))
        daily.copy(qualifiedAtEpochMs = qualifiedAt, earlyFireAtEpochMs = earlyFireAt)
    }

    override fun suppressDailyAlarm(alarmId: String, revision: Long, cycle: DailyCycleAlarm) {
        helper.writableDatabase.transaction {
            val daily = queryDailyAlarm(this, alarmId, revision)
            if (daily == null) insertDailyAlarm(this, alarmId, revision, cycle, suppressed = true)
            else if (daily.cycle == cycle) update("daily_cycle_alarms", ContentValues().apply {
                put("suppressed", 1)
            }, "alarm_id=? AND revision=?", arrayOf(alarmId, revision.toString()))
        }
    }

    override fun pendingDailyArrivalIds(): List<String> = helper.readableDatabase.rawQuery(
        "SELECT DISTINCT alarm_id FROM daily_cycle_alarms WHERE first_fired_at IS NULL AND early_fire_at IS NOT NULL",
        null
    ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getString(0)) } }

    override fun invalidatePendingDailyArrival(alarmId: String): Boolean = helper.writableDatabase.update(
        "daily_cycle_alarms", ContentValues().apply { putNull("qualified_at"); putNull("early_fire_at") },
        "alarm_id=? AND first_fired_at IS NULL AND early_fire_at IS NOT NULL", arrayOf(alarmId)
    ) > 0

    override fun markFiredIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long): FireDecision =
        markScheduledFireIfCurrent(alarmId, revision, nowEpochMs, null)

    override fun markScheduledFireIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long, expectedAt: Long?): FireDecision =
        markFire(alarmId, revision, nowEpochMs, expectedAt, earlyArrival = false)

    override fun markDailyArrivalFiredIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long, expectedAt: Long): FireDecision =
        markFire(alarmId, revision, nowEpochMs, expectedAt, earlyArrival = true)

    private fun markFire(alarmId: String, revision: Long, nowEpochMs: Long, expectedAt: Long?, earlyArrival: Boolean): FireDecision {
        val db = helper.writableDatabase
        return db.transaction {
            val head = highestRevision(this, alarmId)
            val record = queryAlarm(this, alarmId)
            val policy = AlarmFirePolicy.evaluate(head, revision, record?.state, record?.mode)
            when (policy.decision) {
                FireDecision.REJECT_STALE -> {
                    if (head != null) appendEvent(this, alarmId, revision, AlarmEventType.STALE_FIRE_SUPPRESSED, nowEpochMs, "current_revision=$head")
                    return@transaction FireDecision.REJECT_STALE
                }
                FireDecision.REJECT_STATE -> {
                    appendEvent(this, alarmId, revision, AlarmEventType.STALE_FIRE_SUPPRESSED, nowEpochMs, "state=${record?.state}")
                    return@transaction FireDecision.REJECT_STATE
                }
                FireDecision.MISSING -> return@transaction FireDecision.MISSING
                FireDecision.ALLOW -> Unit
            }
            requireNotNull(record)
            val daily = queryDailyAlarm(this, alarmId, revision)
            if (earlyArrival && daily == null) return@transaction FireDecision.REJECT_STATE
            if (daily != null) {
                val cutoff = daily.cycle.cutoffAtEpochMs
                val valid = !daily.suppressed && record.mode == AlarmMode.VIBRATE && if (earlyArrival) {
                    record.state == AlarmState.ARMED && record.fireAtEpochMs == cutoff &&
                        daily.firstFiredAtEpochMs == null && expectedAt != null && daily.earlyFireAtEpochMs == expectedAt &&
                        nowEpochMs in expectedAt until cutoff &&
                        daily.qualifiedAtEpochMs?.let { nowEpochMs-it in 0 until DailyAlarmCheckpoint.MAX_EARLY_DELIVERY_AGE_MS } == true
                } else {
                    (expectedAt == null || expectedAt == record.fireAtEpochMs) && nowEpochMs >= record.fireAtEpochMs &&
                        (daily.firstFiredAtEpochMs != null || nowEpochMs >= cutoff)
                }
                if (!valid) {
                    appendEvent(this, alarmId, revision, AlarmEventType.STALE_FIRE_SUPPRESSED, nowEpochMs, "daily_cycle_fire_guard")
                    return@transaction FireDecision.REJECT_STATE
                }
                if (daily.firstFiredAtEpochMs == null) update("daily_cycle_alarms", ContentValues().apply {
                    put("first_fired_at", nowEpochMs)
                }, "alarm_id=? AND revision=?", arrayOf(alarmId, revision.toString()))
            }
            if (policy.inferArmedFromDelivery) {
                // Delivery of this exact current PendingIntent proves registration succeeded even if
                // the process died between AlarmManager.setAlarmClock and the ARMED DB commit.
                appendEvent(this, alarmId, revision, AlarmEventType.ARMED_INFERRED_FROM_FIRE, nowEpochMs, "recovered_from_persisted")
            }
            val values = ContentValues().apply {
                put("state", AlarmState.FIRED.name)
                put("updated_at_epoch_ms", nowEpochMs)
                put("fired_at_epoch_ms", nowEpochMs)
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(alarmId, revision.toString()))
            appendEvent(this, alarmId, revision, AlarmEventType.FIRED, nowEpochMs, null)
            FireDecision.ALLOW
        }
    }

    private fun queryDailyAlarm(db: SQLiteDatabase, id: String, revision: Long): DailyAlarmCheckpoint? =
        db.query("daily_cycle_alarms", null, "alarm_id=? AND revision=?", arrayOf(id, revision.toString()),
            null, null, null).use { row ->
            if (!row.moveToFirst()) null else DailyAlarmCheckpoint(id, revision,
                DailyCycleAlarm(row.string("routine_id"), row.string("cycle_date"), row.long("cutoff_at")),
                row.nullableLong("qualified_at"), row.nullableLong("early_fire_at"), row.nullableLong("first_fired_at"),
                row.int("suppressed") != 0)
        }

    private fun insertDailyAlarm(db: SQLiteDatabase, id: String, revision: Long, cycle: DailyCycleAlarm, suppressed: Boolean = false) {
        db.insertOrThrow("daily_cycle_alarms", null, ContentValues().apply {
            put("alarm_id", id)
            put("revision", revision)
            put("routine_id", cycle.routineId)
            put("cycle_date", cycle.cycleDate)
            put("cutoff_at", cycle.cutoffAtEpochMs)
            put("suppressed", if (suppressed) 1 else 0)
        })
    }

    private fun hasDailyFire(db: SQLiteDatabase, id: String): Boolean =
        db.rawQuery("SELECT 1 FROM daily_cycle_alarms WHERE alarm_id=? AND first_fired_at IS NOT NULL LIMIT 1",
            arrayOf(id)).use { it.moveToFirst() }

    override fun markOutputStartedIfCurrent(
        alarmId: String,
        revision: Long,
        eventType: AlarmEventType,
        detail: String?,
        nowEpochMs: Long
    ): Boolean {
        require(eventType in setOf(AlarmEventType.SOUND_STARTED, AlarmEventType.VIBRATION_STARTED, AlarmEventType.OUTPUT_STARTED))
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            val record = queryAlarm(this, alarmId) ?: return@transaction false
            if (record.state !in setOf(AlarmState.FIRED, AlarmState.OUTPUT_STARTED)) return@transaction false
            val values = ContentValues().apply {
                put("state", AlarmState.OUTPUT_STARTED.name)
                put("updated_at_epoch_ms", nowEpochMs)
                if (record.outputStartedAtEpochMs == null) put("output_started_at_epoch_ms", nowEpochMs)
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(alarmId, revision.toString()))
            appendEvent(this, alarmId, revision, eventType, nowEpochMs, detail)
            if (eventType != AlarmEventType.OUTPUT_STARTED) {
                appendEvent(this, alarmId, revision, AlarmEventType.OUTPUT_STARTED, nowEpochMs, detail)
            }
            true
        }
    }

    override fun markDismissedIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            val record = queryAlarm(this, alarmId) ?: return@transaction false
            if (record.state == AlarmState.DISMISSED) return@transaction true
            if (record.state !in setOf(AlarmState.FIRED, AlarmState.OUTPUT_STARTED)) return@transaction false
            val values = ContentValues().apply {
                put("state", AlarmState.DISMISSED.name)
                put("updated_at_epoch_ms", nowEpochMs)
                put("dismissed_at_epoch_ms", nowEpochMs)
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(alarmId, revision.toString()))
            // The cumulative count is read from accepted snooze events in this transaction.
            // An immediate dismissal records an explicit zero; older dismissal rows remain unknown.
            val finalSnoozeCount = rawQuery(
                "SELECT COUNT(*) FROM alarm_events WHERE alarm_id = ? AND revision = ? AND event_type = ?",
                arrayOf(alarmId, revision.toString(), AlarmEventType.SNOOZED.name)
            ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
            // Do not allow a previously failed snooze attempt to resurrect a dismissed alarm at boot.
            delete("pending_snoozes", "alarm_id = ?", arrayOf(alarmId))
            appendEvent(this, alarmId, revision, AlarmEventType.DISMISSED, nowEpochMs,
                "snooze_count=$finalSnoozeCount")
            true
        }
    }

    override fun beginSnoozeIfCurrent(pending: PendingSnooze): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, pending.alarmId, pending.revision)) return@transaction false
            val record = queryAlarm(this, pending.alarmId) ?: return@transaction false
            if (record.state !in setOf(AlarmState.FIRED, AlarmState.OUTPUT_STARTED)) return@transaction false
            val values = ContentValues().apply {
                put("alarm_id", pending.alarmId); put("revision", pending.revision)
                put("fire_at_epoch_ms", pending.fireAtEpochMs); put("minutes", pending.minutes)
                put("created_at_epoch_ms", pending.createdAtEpochMs)
            }
            insertWithOnConflict("pending_snoozes", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
        }
    }

    override fun commitSnoozeIfCurrent(pending: PendingSnooze, nowEpochMs: Long): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, pending.alarmId, pending.revision)) return@transaction false
            val queued = query("pending_snoozes", null, "alarm_id = ? AND revision = ? AND fire_at_epoch_ms = ?",
                arrayOf(pending.alarmId, pending.revision.toString(), pending.fireAtEpochMs.toString()), null, null, null).use { it.moveToFirst() }
            if (!queued) return@transaction false
            val values = ContentValues().apply {
                put("state", AlarmState.ARMED.name); put("fire_at_epoch_ms", pending.fireAtEpochMs)
                put("updated_at_epoch_ms", nowEpochMs); putNull("fired_at_epoch_ms"); putNull("output_started_at_epoch_ms")
                putNull("last_error_code"); putNull("last_error_detail")
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(pending.alarmId, pending.revision.toString()))
            delete("pending_snoozes", "alarm_id = ?", arrayOf(pending.alarmId))
            val priorSnoozes = rawQuery(
                "SELECT COUNT(*) FROM alarm_events WHERE alarm_id = ? AND revision = ? AND event_type = ?",
                arrayOf(pending.alarmId, pending.revision.toString(), AlarmEventType.SNOOZED.name)
            ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
            appendEvent(this, pending.alarmId, pending.revision, AlarmEventType.SNOOZED, nowEpochMs,
                "minutes=${pending.minutes}; fire_at_epoch_ms=${pending.fireAtEpochMs}; snooze_count=${priorSnoozes + 1}")
            appendEvent(this, pending.alarmId, pending.revision, AlarmEventType.ARMED, nowEpochMs, "snooze_verified")
            true
        }
    }

    override fun listPendingSnoozes(): List<PendingSnooze> = helper.readableDatabase.query(
        "pending_snoozes", null, null, null, null, null, "created_at_epoch_ms ASC"
    ).use { c -> buildList { while (c.moveToNext()) add(PendingSnooze(
        c.string("alarm_id"), c.long("revision"), c.long("fire_at_epoch_ms"), c.int("minutes"), c.long("created_at_epoch_ms")
    )) } }

    override fun markRearmedIfCurrent(alarmId: String, revision: Long, nowEpochMs: Long, detail: String?): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            val record = queryAlarm(this, alarmId) ?: return@transaction false
            if (record.state !in setOf(AlarmState.ARMED, AlarmState.PERSISTED, AlarmState.ERROR)) return@transaction false
            val values = ContentValues().apply {
                put("state", AlarmState.ARMED.name)
                put("updated_at_epoch_ms", nowEpochMs)
                putNull("last_error_code")
                putNull("last_error_detail")
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(alarmId, revision.toString()))
            appendEvent(this, alarmId, revision, AlarmEventType.REARMED_AFTER_BOOT, nowEpochMs, detail)
            true
        }
    }

    override fun recordEventIfCurrent(
        alarmId: String,
        revision: Long,
        type: AlarmEventType,
        nowEpochMs: Long,
        detail: String?
    ): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            appendEvent(this, alarmId, revision, type, nowEpochMs, detail)
            true
        }
    }

    override fun listFutureRearmCandidates(nowEpochMs: Long): List<AlarmRecord> {
        val states = arrayOf(AlarmState.ARMED.name, AlarmState.PERSISTED.name, AlarmState.ERROR.name)
        val sql = """
            SELECT a.* FROM alarms a
            JOIN revision_heads h ON h.alarm_id = a.alarm_id AND h.highest_revision = a.revision
            WHERE a.fire_at_epoch_ms > ? AND a.state IN (?, ?, ?)
            ORDER BY a.fire_at_epoch_ms ASC
        """.trimIndent()
        return helper.readableDatabase.rawQuery(sql, arrayOf(nowEpochMs.toString(), *states)).use { c ->
            buildList { while (c.moveToNext()) add(c.toAlarmRecord()) }
        }
    }

    override fun listVisibleFuture(nowEpochMs:Long):List<AlarmRecord>{
        val states=arrayOf(AlarmState.ARMED.name,AlarmState.PERSISTED.name,AlarmState.ERROR.name,AlarmState.DEFERRED.name)
        val sql="""
            SELECT a.* FROM alarms a
            JOIN revision_heads h ON h.alarm_id = a.alarm_id AND h.highest_revision = a.revision
            WHERE a.fire_at_epoch_ms > ? AND a.state IN (?, ?, ?, ?)
            ORDER BY a.fire_at_epoch_ms ASC
        """.trimIndent()
        return helper.readableDatabase.rawQuery(sql,arrayOf(nowEpochMs.toString(),*states)).use{cursor->
            buildList{while(cursor.moveToNext())add(cursor.toAlarmRecord())}
        }
    }


    override fun listCalendarRange(fromEpochMs:Long,toEpochMs:Long):List<AlarmRecord>{
        require(toEpochMs>=fromEpochMs&&toEpochMs-fromEpochMs<=93L*86_400_000L)
        // Dismissal ends alarm output, not the calendar entry. Keep actual cancellation
        // and stale revisions excluded without changing widget/recovery candidate queries.
        val sql="""
            SELECT a.* FROM alarms a
            JOIN revision_heads h ON h.alarm_id = a.alarm_id AND h.highest_revision = a.revision
            WHERE a.fire_at_epoch_ms BETWEEN ? AND ? AND a.state != ?
            ORDER BY a.fire_at_epoch_ms ASC, a.alarm_id ASC
        """.trimIndent()
        return helper.readableDatabase.rawQuery(sql,arrayOf(fromEpochMs.toString(),toEpochMs.toString(),AlarmState.CANCELED.name)).use{cursor->
            buildList{while(cursor.moveToNext())add(cursor.toAlarmRecord())}
        }
    }

    override fun listRecoveryCandidates(): List<AlarmRecord> {
        val states = arrayOf(AlarmState.ARMED.name, AlarmState.PERSISTED.name, AlarmState.ERROR.name)
        val sql = """
            SELECT a.* FROM alarms a
            JOIN revision_heads h ON h.alarm_id = a.alarm_id AND h.highest_revision = a.revision
            WHERE a.state IN (?, ?, ?)
            ORDER BY a.fire_at_epoch_ms ASC, a.alarm_id ASC
        """.trimIndent()
        return helper.readableDatabase.rawQuery(sql, states).use { c ->
            buildList { while (c.moveToNext()) add(c.toAlarmRecord()) }
        }
    }

    override fun listActiveOutputCandidates(): List<AlarmRecord> {
        val states = arrayOf(AlarmState.FIRED.name, AlarmState.OUTPUT_STARTED.name)
        val sql = """
            SELECT a.* FROM alarms a
            JOIN revision_heads h ON h.alarm_id = a.alarm_id AND h.highest_revision = a.revision
            WHERE a.state IN (?, ?)
            ORDER BY a.fired_at_epoch_ms ASC, a.alarm_id ASC
        """.trimIndent()
        return helper.readableDatabase.rawQuery(sql, states).use { c ->
            buildList { while (c.moveToNext()) add(c.toAlarmRecord()) }
        }
    }

    override fun markMissedIfCurrent(
        alarmId: String,
        revision: Long,
        code: String,
        detail: String?,
        nowEpochMs: Long
    ): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            val record = queryAlarm(this, alarmId) ?: return@transaction false
            if (record.state !in setOf(AlarmState.ARMED, AlarmState.PERSISTED, AlarmState.ERROR)) return@transaction false
            if (record.state == AlarmState.ERROR && record.lastErrorCode == code) return@transaction true
            val values = ContentValues().apply {
                put("state", AlarmState.ERROR.name)
                put("updated_at_epoch_ms", nowEpochMs)
                put("last_error_code", code)
                if (detail == null) putNull("last_error_detail") else put("last_error_detail", detail)
            }
            update("alarms", values, "alarm_id = ? AND revision = ?", arrayOf(alarmId, revision.toString()))
            appendEvent(this, alarmId, revision, AlarmEventType.MISSED_DURING_DEVICE_OFFLINE, nowEpochMs, detail)
            true
        }
    }

    override fun hasRecoveryMark(alarmId: String, revision: Long, recoveryKey: String): Boolean =
        helper.readableDatabase.query(
            "alarm_recovery_marks", arrayOf("1"),
            "alarm_id = ? AND revision = ? AND recovery_key = ?",
            arrayOf(alarmId, revision.toString(), recoveryKey), null, null, null, "1"
        ).use { it.moveToFirst() }

    override fun recordRecoveryMarkIfCurrent(
        alarmId: String,
        revision: Long,
        recoveryKey: String,
        outcome: RecoveryOutcome,
        nowEpochMs: Long,
        detail: String?
    ): Boolean {
        val db = helper.writableDatabase
        return db.transaction {
            if (!isCurrent(this, alarmId, revision)) return@transaction false
            val values = ContentValues().apply {
                put("alarm_id", alarmId)
                put("revision", revision)
                put("recovery_key", recoveryKey)
                put("outcome", outcome.name)
                put("at_epoch_ms", nowEpochMs)
                if (detail == null) putNull("detail") else put("detail", detail)
            }
            insertWithOnConflict("alarm_recovery_marks", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            true
        }
    }

    override fun listEvents(alarmId: String, limit: Int): List<AlarmEvent> {
        val safeLimit = limit.coerceIn(1, 1000)
        return helper.readableDatabase.query(
            "alarm_events", null, "alarm_id = ?", arrayOf(alarmId), null, null,
            "sequence DESC", safeLimit.toString()
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        AlarmEvent(
                            sequence = c.long("sequence"),
                            alarmId = c.string("alarm_id"),
                            revision = c.long("revision"),
                            type = AlarmEventType.valueOf(c.string("event_type")),
                            atEpochMs = c.long("at_epoch_ms"),
                            detail = c.nullableString("detail")
                        )
                    )
                }
            }
        }
    }

    private fun sameSchedule(record: AlarmRecord, command: ScheduleAlarmCommand): Boolean =
        record.revision == command.revision &&
            record.fireAtEpochMs == command.fireAtEpochMs &&
            record.displayTimezone == command.displayTimezone &&
            record.label == command.label &&
            record.mode == command.mode &&
            record.entityKind == command.entityKind &&
            record.durationMinutes == command.durationMinutes &&
            record.allDay == command.allDay &&
            record.notes == command.notes &&
            record.noteTitle == command.noteTitle &&
            record.notesPreview == command.notesPreview &&
            record.location == command.location
            && record.priorityLevel == command.priorityLevel

    private fun highestRevision(db: SQLiteDatabase, alarmId: String): Long? =
        db.query("revision_heads", arrayOf("highest_revision"), "alarm_id = ?", arrayOf(alarmId), null, null, null)
            .use { if (it.moveToFirst()) it.getLong(0) else null }

    private fun putHead(db: SQLiteDatabase, alarmId: String, revision: Long) {
        val values = ContentValues().apply {
            put("alarm_id", alarmId)
            put("highest_revision", revision)
        }
        db.insertWithOnConflict("revision_heads", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun isCurrent(db: SQLiteDatabase, alarmId: String, revision: Long): Boolean =
        highestRevision(db, alarmId) == revision

    private fun queryAlarm(db: SQLiteDatabase, alarmId: String): AlarmRecord? =
        db.query("alarms", null, "alarm_id = ?", arrayOf(alarmId), null, null, null)
            .use { if (it.moveToFirst()) it.toAlarmRecord() else null }

    private fun appendEvent(
        db: SQLiteDatabase,
        alarmId: String,
        revision: Long,
        type: AlarmEventType,
        atEpochMs: Long,
        detail: String?
    ) {
        val values = ContentValues().apply {
            put("alarm_id", alarmId)
            put("revision", revision)
            put("event_type", type.name)
            put("at_epoch_ms", atEpochMs)
            if (detail == null) putNull("detail") else put("detail", detail)
        }
        db.insertOrThrow("alarm_events", null, values)
    }

    private fun Cursor.toAlarmRecord(): AlarmRecord = AlarmRecord(
        alarmId = string("alarm_id"),
        revision = long("revision"),
        fireAtEpochMs = long("fire_at_epoch_ms"),
        displayTimezone = string("display_timezone"),
        label = string("label"),
        mode = AlarmMode.valueOf(string("mode")),
        state = AlarmState.valueOf(string("state")),
        createdAtEpochMs = long("created_at_epoch_ms"),
        updatedAtEpochMs = long("updated_at_epoch_ms"),
        lastErrorCode = nullableString("last_error_code"),
        lastErrorDetail = nullableString("last_error_detail"),
        serverCommandId = nullableString("server_command_id"),
        dismissedAtEpochMs = nullableLong("dismissed_at_epoch_ms"),
        firedAtEpochMs = nullableLong("fired_at_epoch_ms"),
        outputStartedAtEpochMs = nullableLong("output_started_at_epoch_ms"),
        entityKind = ScheduleEntityKind.valueOf(string("entity_kind")),
        durationMinutes = int("duration_minutes"),
        allDay = int("all_day") != 0,
        notes = nullableString("notes"),
        noteTitle = nullableString("note_title"),
        notesPreview = string("notes_preview"),
        location = nullableString("location"),
        priorityLevel = int("priority_level")
    )

    private fun Cursor.string(name: String): String = getString(getColumnIndexOrThrow(name))
    private fun Cursor.long(name: String): Long = getLong(getColumnIndexOrThrow(name))
    private fun Cursor.int(name: String): Int = getInt(getColumnIndexOrThrow(name))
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
