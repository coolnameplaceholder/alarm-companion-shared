package com.openai.alarmcompanion.ui

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.reconcile.BridgeTransport
import org.json.JSONObject

data class ActivityFeedResult(
    val events: List<ActivityEvent>,
    val nextCursor: String?,
    val scanned: Int,
    val truncated: Boolean,
    val coverage: ActivityCoverage,
    val stale: Boolean,
    val error: String? = null
)

data class LocalActivityCursor(val historyTime: Long? = null, val historyId: Long? = null, val lifecycleSequence: Long? = null, val lifecycleTime: Long? = null)
data class ActivityFeedPage(val result: ActivityFeedResult, val localCursor: LocalActivityCursor?)

/** Activity data is read-only. Remote cache is owner-private, capped, and never becomes evidence deletion. */
class ActivityRepository(context: Context, private val transport: BridgeTransport?) {
    private val app = context.applicationContext
    private val cache = RemoteCache(app)

    fun load(query: ActivityQuery, localCursor: LocalActivityCursor? = null): ActivityFeedPage {
        val local = loadLocal(query, localCursor)
        var remotePage: ActivityPage? = null
        var cachePage: CachePage? = null
        var failure: String? = null
        if (query.cursor?.startsWith("cache:") == true) {
            cachePage = cache.read(query.fromEpochMs, query.toEpochMs, query.search, query.filters, query.cursor.removePrefix("cache:"))
            failure = "Showing saved activity; server coverage is unavailable."
        } else if (transport != null) {
            try {
                remotePage = parseActivityPage(transport.fetchActivity(query.wire()))
                cache.put(remotePage.events)
            } catch (error: Exception) {
                failure = error.message?.take(120) ?: "Activity refresh failed"
            }
        } else failure = "Activity server is not configured"

        if (remotePage == null && cachePage == null && (query.cursor == null || transport == null)) cachePage = cache.read(query.fromEpochMs, query.toEpochMs, query.search, query.filters, null)
        val remote = remotePage?.events ?: cachePage?.events.orEmpty()
        val all = (remote + local.events).distinctBy { it.eventId }.sortedWith(eventOrder)
        val baseCoverage = remotePage?.coverage ?: ActivityCoverage(
            status = if (remote.isEmpty() && local.events.isEmpty()) "unavailable" else "partial",
            reason = "Saved or local activity only; server coverage is unavailable.", lifecycle = "unknown", mutations = "unknown",
            cacheRetainedFromEpochMs = cache.oldestTimestamp()
        )
        val localScanWarning = "Local scan limit reached; older matching activity may remain. Continue loading."
        val coverage = if (local.truncated) baseCoverage.copy(
            status = "partial", reason = listOfNotNull(baseCoverage.reason, localScanWarning).joinToString(" ")
        ) else baseCoverage
        return ActivityFeedPage(
            ActivityFeedResult(all, remotePage?.nextCursor ?: cachePage?.nextCursor?.let { "cache:$it" }, (remotePage?.scanned ?: remote.size) + local.scanned, remotePage?.truncated == true || local.truncated, coverage, stale = failure != null, error = listOfNotNull(failure, localScanWarning.takeIf { local.truncated }).joinToString(" ").takeIf { it.isNotEmpty() }),
            local.nextCursor
        )
    }

    fun stats(query: ActivityQuery): Pair<ActivityStats?, String?> {
        if (transport == null) return localStats(query) to "Activity server is not configured"
        return try {
            parseActivityStats(transport.fetchActivityStats(query.wire())) to null
        } catch (error: Exception) {
            localStats(query) to (error.message?.take(120) ?: "Stats refresh failed")
        }
    }

    private fun localStats(query: ActivityQuery): ActivityStats? {
        if (query.search.isNotBlank() || query.filters.keys.any { it != "time_range" }) return null
        val rows = AlarmDatabase.get(app).readableDatabase.rawQuery(
            "SELECT alarm_id,revision,event_type,detail,at_epoch_ms FROM alarm_events WHERE at_epoch_ms >= ? AND at_epoch_ms <= ? AND event_type IN ('FIRED','SNOOZED','DISMISSED','ERROR','MISSED_DURING_DEVICE_OFFLINE') ORDER BY sequence DESC LIMIT 50001",
            arrayOf(query.fromEpochMs.toString(), query.toEpochMs.toString())
        ).use { c -> buildList { while (c.moveToNext()) add(LocalStatRow(c.getString(0), c.getLong(1), c.getString(2), c.getString(3), c.getLong(4))) } }
        if (rows.isEmpty()) return null
        val truncated = rows.size > 50_000
        val sample = rows.take(50_000)
        // A recurring alarm may reuse its entity ID across revisions. Count the observed
        // scheduled occurrence identity, never collapse later revisions into the first.
        fun occurrenceKey(row: LocalStatRow) = "${row.alarmId}:${row.revision}"
        val fired = sample.filter { it.type == "FIRED" }.map(::occurrenceKey).toSet()
        val firstFireAt = sample.filter { it.type == "FIRED" }.groupBy(::occurrenceKey)
            .mapValues { (_, events) -> events.minOf { it.atEpochMs } }
        fun finalCount(detail: String?): Int? = detail
            ?.let { Regex("(?:^|; )snooze_count=(\\d+)(?:;|$)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?.takeIf { it in 0..1000 }
        val dismissals = sample.filter { it.type == "DISMISSED" }.groupBy(::occurrenceKey)
            .mapValues { (_, events) -> events.maxBy { it.atEpochMs } }
        val dismissalCounts = dismissals.values.map { finalCount(it.detail) }
        val completedCounts = sample.filter { it.type == "DISMISSED" }.groupBy(::occurrenceKey)
            .mapNotNull { (key, events) ->
                val fireAt = firstFireAt[key] ?: return@mapNotNull null
                finalCount(events.filter { it.atEpochMs >= fireAt }.maxByOrNull { it.atEpochMs }?.detail)
            }.sorted()
        val completedN = completedCounts.size.toLong()
        val unknownN = fired.size.toLong() - completedN
        val completionCoverage = when {
            completedN == 0L -> "unknown"
            unknownN > 0 || truncated -> "partial"
            else -> "complete"
        }
        val meanSnoozes = completedCounts.takeIf { it.isNotEmpty() && !truncated }?.average()
        val medianSnoozes = completedCounts.takeIf { it.isNotEmpty() && !truncated }?.let { values ->
            val midpoint = values.size / 2
            if (values.size % 2 == 1) values[midpoint].toDouble()
            else (values[midpoint - 1].toDouble() + values[midpoint].toDouble()) / 2.0
        }
        val snoozeRows = sample.filter { it.type == "SNOOZED" }
        val snoozeCounts = snoozeRows.mapNotNull { row -> Regex("(?:^|; )snooze_count=(\\d+)").find(row.detail.orEmpty())?.groupValues?.get(1)?.toIntOrNull()?.let { (row.alarmId to row.revision) to it } }
        val knownCountGap = snoozeCounts.groupBy { it.first }.values.sumOf { counts -> (counts.maxOfOrNull { it.second } ?: 0) - counts.map { it.second }.distinct().size }
        // Each retained lifecycle row represents one observed snooze action, including
        // rows whose count is unknown. Keep that count honest instead of merging unknowns.
        val snoozes = snoozeRows.size
        val snoozedAlarms = snoozeRows.map(::occurrenceKey).toSet()
        val failures = sample.filter { it.type == "ERROR" || it.type == "MISSED_DURING_DEVICE_OFFLINE" }.map { "${it.alarmId}:${it.revision}:${it.type}" }.toSet()
        val metrics = linkedMapOf(
            "observed_firings" to ActivityMetric(fired.size.toDouble(), fired.size.toLong(), "local_only"),
            "observed_snoozes" to ActivityMetric(snoozes.toDouble(), snoozes.toLong(), "local_only", knownCountGap = knownCountGap.toLong()),
            "snoozed_occurrences" to ActivityMetric(snoozedAlarms.size.toDouble(), fired.size.toLong(), "local_only", fired.size.toLong(), if (fired.isEmpty()) null else 100.0 * (snoozedAlarms intersect fired).size / fired.size, numeratorN = (snoozedAlarms intersect fired).size.toLong()),
            "mean_snoozes_per_fired" to ActivityMetric(meanSnoozes, completedN, completionCoverage, fired.size.toLong(), unknownN = unknownN),
            "median_snoozes_per_fired" to ActivityMetric(medianSnoozes, completedN, completionCoverage, fired.size.toLong(), unknownN = unknownN),
            "dismissals_immediate" to ActivityMetric(dismissalCounts.count { it == 0 }.toDouble(), dismissals.size.toLong(), "local_only"),
            "dismissals_snoozed" to ActivityMetric(dismissalCounts.count { it != null && it > 0 }.toDouble(), dismissals.size.toLong(), "local_only"),
            "dismissals_unknown" to ActivityMetric(dismissalCounts.count { it == null }.toDouble(), dismissals.size.toLong(), "local_only"),
            "observed_failed_missed" to ActivityMetric(failures.size.toDouble(), failures.size.toLong(), "local_only")
        )
        return ActivityStats(query.fromEpochMs, query.toEpochMs, metrics, sample.size.toLong(), truncated,
            ActivityCoverage("partial", "This phone's known observations only; server reporting and older coverage are unavailable.", "available", "unavailable"))
    }

    private data class LocalRows(val events: List<ActivityEvent>, val nextCursor: LocalActivityCursor?, val scanned: Int, val truncated: Boolean)
    private data class LocalRow(val event: ActivityEvent, val time: Long, val id: Long)
    private data class LocalScan(val events: List<ActivityEvent>, val next: Pair<Long, Long>?, val scanned: Int, val truncated: Boolean)

    /** Bound raw reads, but only matching rows count toward the page. An unreturned
     * lookahead match is never consumed; at the cap the last raw key is resumable. */
    private fun scanLocal(query: ActivityQuery, time: Long?, id: Long?, fetch: (Long?, Long?, Int) -> List<LocalRow>): LocalScan {
        if (id == -1L) return LocalScan(emptyList(), null, 0, false)
        var key = if (time != null && id != null) time to id else null
        var scanned = 0
        val matches = mutableListOf<ActivityEvent>()
        val limit = query.limit.coerceIn(1, 100)
        while (scanned < LOCAL_SCAN_CAP) {
            val chunkSize = minOf(LOCAL_CHUNK_SIZE, LOCAL_SCAN_CAP - scanned)
            val rows = fetch(key?.first, key?.second, chunkSize)
            scanned += rows.size
            for (row in rows) {
                if (matchesQuery(row.event, query.search, query.filters)) {
                    if (matches.size == limit) return LocalScan(matches, key, scanned, false)
                    matches += row.event
                }
                key = row.time to row.id
            }
            if (rows.size < chunkSize) return LocalScan(matches, null, scanned, false)
        }
        return LocalScan(matches, key, scanned, true)
    }
    private data class LocalStatRow(val alarmId: String, val revision: Long, val type: String, val detail: String?, val atEpochMs: Long)
    private data class CachePage(val events: List<ActivityEvent>, val nextCursor: String?)

    private fun loadLocal(query: ActivityQuery, cursor: LocalActivityCursor?): LocalRows {
        val history = scanLocal(query, cursor?.historyTime, cursor?.historyId) { time, id, limit ->
            CalendarActivityHistory.page(app, time, id, limit, query.fromEpochMs, query.toEpochMs)
                .map { LocalRow(ActivityStatsPolicy.localHistoryEvent(it), it.changedAt, requireNotNull(it.localId)) }
        }
        val lifecycle = scanLocal(query, cursor?.lifecycleTime, cursor?.lifecycleSequence) { time, id, limit ->
            loadLifecycleChunk(query, time, id, limit)
        }
        val next = if (history.next != null || lifecycle.next != null) LocalActivityCursor(
            history.next?.first ?: -1L, history.next?.second ?: -1L,
            lifecycle.next?.second ?: -1L, lifecycle.next?.first
        ) else null
        return LocalRows(history.events + lifecycle.events, next, history.scanned + lifecycle.scanned, history.truncated || lifecycle.truncated)
    }

    private fun loadLifecycleChunk(query: ActivityQuery, beforeTime: Long?, beforeSequence: Long?, limit: Int): List<LocalRow> {
        val db = AlarmDatabase.get(app).readableDatabase
        val selection = buildList {
            add("e.at_epoch_ms >= ?"); add("e.at_epoch_ms <= ?")
            if (beforeSequence != null) {
                if (beforeSequence == -1L) add("e.sequence < ?")
                else add("(e.at_epoch_ms < ? OR (e.at_epoch_ms = ? AND e.sequence < ?))")
            }
            add("e.event_type IN ('FIRED','SNOOZED','DISMISSED','ERROR','MISSED_DURING_DEVICE_OFFLINE')")
        }.joinToString(" AND ")
        val args = mutableListOf(query.fromEpochMs.toString(), query.toEpochMs.toString())
        if (beforeSequence != null) {
            if (beforeSequence == -1L) args += "-1"
            else { val time = beforeTime ?: Long.MAX_VALUE; args += time.toString(); args += time.toString(); args += beforeSequence.toString() }
        }
        return db.rawQuery(
            """SELECT e.sequence,e.alarm_id,e.revision,e.event_type,e.at_epoch_ms,e.detail,a.label,a.entity_kind,a.mode,a.state,o.acknowledgement_id
               FROM alarm_events e LEFT JOIN alarms a ON a.alarm_id=e.alarm_id
               LEFT JOIN device_report_outbox o ON o.alarm_id=e.alarm_id AND o.revision=e.revision AND o.source_event_sequence=e.sequence
               WHERE $selection ORDER BY e.at_epoch_ms DESC,e.sequence DESC LIMIT $limit""".trimIndent(), args.toTypedArray()
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val sequence = c.getLong(0); val alarmId = c.getString(1); val revision = c.getLong(2)
                    val rawType = c.getString(3); val time = c.getLong(4); val detail = c.getString(5)
                    val title = c.getString(6); val entityKind = c.getString(7); val mode = c.getString(8)
                    val acknowledgementId = c.getString(10)?.takeIf(String::isNotBlank)
                    val action = when (rawType) {
                        "FIRED" -> "fire"
                        "SNOOZED" -> "snooze"
                        "DISMISSED" -> "dismiss"
                        "ERROR" -> "failure"
                        "MISSED_DURING_DEVICE_OFFLINE" -> "missed"
                        else -> null
                    } ?: continue
                    val count = Regex("(?:^|; )snooze_count=(\\d+)").find(detail.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                    val until = Regex("(?:^|; )fire_at_epoch_ms=(\\d+)").find(detail.orEmpty())?.groupValues?.get(1)?.toLongOrNull()
                    val detailText = when (action) {
                        "snooze" -> "Snooze recorded"
                        "failure", "missed" -> "${rawType.lowercase().replace('_', ' ')} · ${detail?.substringBefore(':')?.take(80).orEmpty()}".trim()
                        else -> null
                    }
                    add(LocalRow(ActivityEvent(
                        eventId = ActivityStatsPolicy.localLifecycleEventId(alarmId, sequence, acknowledgementId), entityId = alarmId, occurrenceId = alarmId, revision = revision,
                        happenedAtEpochMs = time, action = action, provenance = ActivityProvenance.PHONE_OBSERVED, source = ActivitySource.PHONE,
                        sourceValue = "alarm_history", title = title, titleSource = if (title == null) "unknown" else "current_fallback", after = detailText?.let { mapOf("summary" to it) },
                        snoozeCount = count, snoozedUntilEpochMs = until, durationMs = if (action == "snooze" && until != null) until - time else null,
                        entityKind = entityKind?.lowercase(), alertPolicy = mode, outcome = if (action == "failure" || action == "missed") action else null,
                        localSequence = sequence
                    ), time, sequence))
                }
            }
        }
    }

    private class RemoteCache(context: Context) : SQLiteOpenHelper(context, "activity_remote_cache_v1.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE activity_cache(event_id TEXT PRIMARY KEY NOT NULL, happened_at INTEGER, payload TEXT NOT NULL, cached_at INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX activity_cache_time ON activity_cache(happened_at DESC,event_id DESC)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        fun put(rows: List<ActivityEvent>) {
            if (rows.isEmpty()) return
            val db = writableDatabase; db.beginTransaction()
            try {
                rows.take(100).forEach { row ->
                    val values = ContentValues().apply { put("event_id", row.eventId); row.happenedAtEpochMs?.let { put("happened_at", it) } ?: putNull("happened_at"); put("payload", row.toJson().toString()); put("cached_at", System.currentTimeMillis()) }
                    db.insertWithOnConflict("activity_cache", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.execSQL("DELETE FROM activity_cache WHERE event_id NOT IN (SELECT event_id FROM activity_cache ORDER BY happened_at DESC,event_id DESC LIMIT 2000)")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
        fun read(from: Long, to: Long, search: String, filters: Map<String, String>, cursor: String?): CachePage {
            val before = cursor?.split("|", limit = 2)?.takeIf { it.size == 2 }?.let { (it[0].toLongOrNull() ?: Long.MAX_VALUE) to it[1] }
            val rows = readableDatabase.query(
                "activity_cache", arrayOf("event_id", "happened_at", "payload"), "happened_at >= ? AND happened_at <= ?", arrayOf(from.toString(), to.toString()), null, null, "happened_at DESC,event_id DESC"
            ).use { c -> buildList { while (c.moveToNext()) {
                val time = if (c.isNull(1)) null else c.getLong(1); val id = c.getString(0)
                if (time == null || (before != null && !(time < before.first || (time == before.first && id < before.second)))) continue
                val row = runCatching { ActivityEvent.fromJson(JSONObject(c.getString(2)), ActivitySource.WORKER) }.getOrNull() ?: continue
                if (matchesQuery(row, search, filters)) add(row)
            } } }
            val page = rows.take(50); val last = page.lastOrNull()
            val next = if (rows.size > 50 && last?.happenedAtEpochMs != null) "${last.happenedAtEpochMs}|${last.eventId}" else null
            return CachePage(page, next)
        }

        fun oldestTimestamp(): Long? = readableDatabase.rawQuery("SELECT MIN(happened_at) FROM activity_cache", null).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
    }

    companion object {
        private const val LOCAL_CHUNK_SIZE = 100
        private const val LOCAL_SCAN_CAP = 2000
        private fun matchesQuery(row: ActivityEvent, search: String, filters: Map<String, String>): Boolean {
            val term = search.trim().take(200) // Same normalization and fields as the Worker query.
            return (term.isEmpty() || row.title.orEmpty().contains(term, true) || row.entityId.orEmpty().contains(term, true) || row.seriesId.orEmpty().contains(term, true) || row.action.contains(term, true)) &&
                ActivityStatsPolicy.matchesFilters(row, filters)
        }
        private val eventOrder = compareByDescending<ActivityEvent> { it.happenedAtEpochMs ?: Long.MIN_VALUE }.thenByDescending { it.eventId }
    }
}
