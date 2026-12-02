package com.openai.alarmcompanion.ui

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

enum class ActivityProvenance(val wireValue: String) {
    REQUESTED("requested"), ACCEPTED_MUTATION("accepted_mutation"), PHONE_OBSERVED("phone_observed"),
    SERVER_ACKNOWLEDGEMENT("server_acknowledgement"), INFERRED("inferred"), LEGACY_LOCAL_ACCEPTED("legacy_local_accepted"), UNKNOWN("unknown");

    companion object { fun parse(value: String?): ActivityProvenance = entries.firstOrNull { it.wireValue == value } ?: UNKNOWN }
}

enum class ActivitySource { WORKER, PHONE, LEGACY_CALENDAR_HISTORY, UNKNOWN }

/** Allowlisted, body-free row used by the owner-only Activity and its private cache. */
data class ActivityEvent(
    val eventId: String,
    val entityId: String? = null,
    val occurrenceId: String? = null,
    val seriesId: String? = null,
    val revision: Long? = null,
    val happenedAtEpochMs: Long? = null,
    val receivedAtEpochMs: Long? = null,
    val action: String,
    val provenance: ActivityProvenance,
    val source: ActivitySource,
    /** Domain source from the Worker, retained separately from the transport location. */
    val sourceValue: String? = null,
    val title: String? = null,
    val titleSource: String = "unknown",
    val before: Map<String, Any?>? = null,
    val after: Map<String, Any?>? = null,
    val snoozeCount: Int? = null,
    val snoozedUntilEpochMs: Long? = null,
    val durationMs: Long? = null,
    val entityKind: String? = null,
    val alertPolicy: String? = null,
    val recurring: Boolean? = null,
    val linked: Boolean? = null,
    val outcome: String? = null,
    val coverageReason: String? = null,
    val notesChanged: Boolean? = null,
    /** Device-local keyset only; never sent over the bridge or included in cache payloads. */
    val localSequence: Long? = null
) {
    val eventTime: Long? get() = happenedAtEpochMs
    fun toJson(): JSONObject = JSONObject().apply {
        put("event_id", eventId); putNullable("entity_id", entityId); putNullable("occurrence_id", occurrenceId)
        putNullable("series_id", seriesId); putNullable("revision", revision); putNullable("happened_at", happenedAtEpochMs?.let(Instant::ofEpochMilli)?.toString())
        putNullable("received_at", receivedAtEpochMs?.let(Instant::ofEpochMilli)?.toString()); put("action", action)
        put("provenance", provenance.wireValue); put("source", sourceValue ?: source.name.lowercase()); putNullable("title", title)
        put("title_source", titleSource); putNullable("before", before?.let(::JSONObject)); putNullable("after", after?.let(::JSONObject))
        putNullable("snooze_count", snoozeCount); putNullable("snoozed_until", snoozedUntilEpochMs?.let(Instant::ofEpochMilli)?.toString())
        putNullable("duration_ms", durationMs); putNullable("entity_kind", entityKind); putNullable("alert_policy", alertPolicy)
        putNullable("recurring", recurring); putNullable("linked", linked); putNullable("outcome", outcome); putNullable("coverage_reason", coverageReason)
        putNullable("notes_changed", notesChanged)
    }

    companion object {
        fun fromJson(o: JSONObject, sourceOverride: ActivitySource? = null): ActivityEvent {
            fun string(k: String) = o.optString(k).takeUnless { it == "null" || it.isBlank() }
            fun long(k: String): Long? = o.optLongOrNull(k)
            return ActivityEvent(
                eventId = string("event_id") ?: "unknown:${o.hashCode()}", entityId = string("entity_id"), occurrenceId = string("occurrence_id"),
                seriesId = string("series_id"), revision = long("revision"), happenedAtEpochMs = o.optDateMs("happened_at"), receivedAtEpochMs = o.optDateMs("received_at"),
                action = string("action") ?: "unknown", provenance = ActivityProvenance.parse(string("provenance")),
                source = sourceOverride ?: ActivitySource.entries.firstOrNull { it.name.equals(string("source"), true) } ?: ActivitySource.UNKNOWN,
                sourceValue = string("source"),
                title = string("title"), titleSource = string("title_source") ?: "unknown", before = o.optObjectMap("before"), after = o.optObjectMap("after"),
                snoozeCount = o.optIntOrNull("snooze_count"), snoozedUntilEpochMs = o.optDateMs("snoozed_until"), durationMs = long("duration_ms"),
                entityKind = string("entity_kind"), alertPolicy = string("alert_policy"), recurring = o.optBooleanOrNull("recurring"),
                linked = o.optBooleanOrNull("linked"), outcome = string("outcome"), coverageReason = string("coverage_reason"), notesChanged = o.optBooleanOrNull("notes_changed")
            )
        }
    }
}

data class ActivityCoverage(
    val status: String = "unknown",
    val reason: String? = null,
    val lifecycle: String = "unknown",
    val mutations: String = "unknown",
    val cacheRetainedFromEpochMs: Long? = null
) {
    val isAvailable get() = status == "available" || status == "partial"
    val isComplete get() = status == "available" && lifecycle == "available" && mutations == "available"
}

data class ActivityPage(
    val events: List<ActivityEvent>,
    val nextCursor: String?,
    val scanned: Int,
    val truncated: Boolean,
    val coverage: ActivityCoverage
)

data class ActivityQuery(
    val fromEpochMs: Long,
    val toEpochMs: Long,
    val limit: Int = 50,
    val cursor: String? = null,
    val search: String = "",
    val filters: Map<String, String> = emptyMap()
) {
    fun wire(): Map<String, String> = buildMap {
        require(filters.keys.all { it in FILTER_DIMENSIONS }) { "Unsupported activity filter dimension" }
        put("from", Instant.ofEpochMilli(fromEpochMs).toString()); put("to", Instant.ofEpochMilli(toEpochMs).toString())
        put("limit", limit.coerceIn(1, 100).toString()); cursor?.let { put("cursor", it) }
        search.trim().take(200).takeIf(String::isNotEmpty)?.let { put("search", it) }
        filters.forEach { (key, value) -> if (key in FILTER_DIMENSIONS && value.isNotBlank() && key != "time_range") {
            require(ActivityFilterPolicy.isValidSelection(key, value)) { "Invalid or oversized $key filter selection" }
            val wireKey = when (key) {
                "delivery" -> "alert_policy"
                "recurrence" -> "recurring"
                "series" -> "series_id"
                "item" -> "entity_id"
                "link" -> "linked"
                else -> key
            }
            val wireValues = if (key in ActivityFilterPolicy.multiSelectDimensions) {
                ActivityFilterPolicy.selectedValues(key, value).map { ActivityFilterPolicy.toWireValue(key, it) }.distinct().sorted().take(ActivityFilterPolicy.MAX_SELECTIONS)
            } else listOf(value.trim().take(100))
            if (wireValues.isNotEmpty()) put(wireKey, wireValues.joinToString(","))
        } }
    }
}

val FILTER_DIMENSIONS = setOf("action", "provenance", "source", "entity_kind", "delivery", "recurrence", "series", "item", "link", "outcome", "time_range", "search")

/** Canonical UI values shared by the progressive filter dialog and offline cache filtering. */
object ActivityFilterPolicy {
    const val MAX_SELECTIONS = 16
    val options: Map<String, List<String>> = linkedMapOf(
        "action" to listOf("fire", "snooze", "dismiss", "failure", "missed", "create", "edit", "move", "cancel", "urgency", "skip"),
        "provenance" to ActivityProvenance.entries.filter { it != ActivityProvenance.UNKNOWN }.map { it.wireValue },
        "source" to listOf("alarm_history", "worker_command", "worker_control", "worker_series", "calendar_history"),
        "entity_kind" to listOf("event", "reminder"),
        "delivery" to listOf("high", "low", "no_urgency", "calendar_only", "silent"),
        "recurrence" to listOf("recurring", "one_time"),
        "link" to listOf("linked", "unlinked"),
        "outcome" to listOf("success", "failed", "missed", "unknown")
    )
    val multiSelectDimensions = options.keys

    fun selectedValues(key: String, raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        if (key !in multiSelectDimensions) return listOf(raw.trim())
        if (!isValidSelection(key, raw)) return emptyList()
        val valid = acceptedValues(key)
        return raw.split(',').asSequence().map(String::trim).filter { it in valid }.distinct().sorted().take(MAX_SELECTIONS).toList()
    }

    fun isValidSelection(key: String, raw: String?): Boolean {
        if (raw.isNullOrBlank() || key !in multiSelectDimensions) return true
        val values = raw.split(',').map(String::trim)
        val accepted = acceptedValues(key)
        return values.size in 1..MAX_SELECTIONS && values.all { it in accepted }
    }

    fun serializeSelection(key: String, values: Collection<String>): String = selectedValues(key, values.joinToString(",")).joinToString(",")

    fun toWireValue(key: String, value: String): String = when (key) {
        "recurrence" -> if (value == "recurring") "true" else "false"
        "link" -> if (value == "linked") "true" else "false"
        "outcome" -> if (value == "failure") "failed" else value
        "delivery" -> when (value) {
            "high" -> "urgent"
            "low" -> "gentle"
            "no_urgency" -> "vibrate"
            "calendar_only" -> "none"
            "silent" -> "legacy_silent"
            else -> value
        }
        else -> value
    }

    private fun acceptedValues(key: String): Set<String> = options.getValue(key).toSet() + if (key == "outcome") setOf("failure") else emptySet()
}

data class ActivityMetric(
    val value: Double? = null,
    val sampleN: Long? = null,
    val coverage: String? = null,
    val denominatorN: Long? = null,
    val percent: Double? = null,
    val knownCountGap: Long? = null,
    val unknownN: Long? = null,
    val incompleteN: Long? = null,
    val numeratorN: Long? = null,
    val secondaryValue: Double? = null
)
data class ActivityStats(
    val fromEpochMs: Long,
    val toEpochMs: Long,
    val metrics: Map<String, ActivityMetric>,
    val rowsScanned: Long? = null,
    val truncated: Boolean = false,
    val coverage: ActivityCoverage = ActivityCoverage(),
    val byDelivery: Map<String, Long> = emptyMap(),
    val byRecurrence: Map<String, Long> = emptyMap(),
    val byEntityKind: Map<String, Long> = emptyMap(),
    val dayTrends: List<ActivityDayTrend> = emptyList(),
    val mostSnoozedOccurrences: List<ActivityMostSnoozed> = emptyList()
)
data class ActivityDayTrend(val date: String, val firings: Long, val snoozes: Long, val failures: Long, val dismissals: Long)
data class ActivityMostSnoozed(val title: String?, val snoozeCount: Long)

data class ActivityStatsPreference(val metricOrder: List<String>, val rangeDays: Int, val selected: Set<String>)

private fun JSONObject.putNullable(key: String, value: Any?) { put(key, value ?: JSONObject.NULL) }
private fun JSONObject.optLongOrNull(key: String): Long? = if (!has(key) || isNull(key)) null else optLong(key).takeUnless { it == 0L && opt(key).toString() != "0" }
private fun JSONObject.optIntOrNull(key: String): Int? = if (!has(key) || isNull(key)) null else optInt(key)
private fun JSONObject.optBooleanOrNull(key: String): Boolean? = if (!has(key) || isNull(key)) null else optBoolean(key)
private fun JSONObject.optDateMs(key: String): Long? = when (val v = opt(key)) {
    is Number -> v.toLong()
    is String -> runCatching { Instant.parse(v).toEpochMilli() }.getOrNull()
    else -> null
}
private fun JSONObject.optObjectMap(key: String): Map<String, Any?>? = if (!has(key) || isNull(key)) null else optJSONObject(key)?.let { json ->
    val privateBodyKeys = setOf("notes", "note_body", "notes_body", "body", "description")
    buildMap { val keys = json.keys(); while (keys.hasNext()) { val k = keys.next(); val value = json.opt(k)
        if (k.lowercase() !in privateBodyKeys && (value is String || value is Number || value is Boolean)) put(k, value)
    } }
}

fun parseActivityPage(raw: String): ActivityPage {
    val root = JSONObject(raw)
    val rows = root.optJSONArray("events") ?: JSONArray()
    val coverage = root.optJSONObject("coverage") ?: JSONObject()
    val sources = coverage.optJSONObject("sources") ?: JSONObject()
    return ActivityPage(
        events = buildList { for (i in 0 until rows.length()) rows.optJSONObject(i)?.let { add(ActivityEvent.fromJson(it, ActivitySource.WORKER)) } },
        nextCursor = root.optString("next_cursor").takeUnless { it.isBlank() || it == "null" },
        scanned = root.optInt("scanned", 0).coerceAtLeast(0), truncated = root.optBoolean("truncated", false),
        coverage = ActivityCoverage(coverage.optString("status", "unknown"), coverage.optString("reason").takeUnless { it == "null" || it.isBlank() },
            sources.optString("lifecycle", "unknown"), sources.optString("mutations", "unknown"))
    )
}

fun parseActivityStats(raw: String): ActivityStats {
    val root = JSONObject(raw); val range = root.optJSONObject("range") ?: JSONObject(); val rawMetrics = root.optJSONObject("metrics") ?: JSONObject()
    val metrics = buildMap { val keys = rawMetrics.keys(); while (keys.hasNext()) {
        val key = keys.next(); val o = rawMetrics.optJSONObject(key) ?: continue
        if (key in setOf("by_delivery", "by_recurrence", "by_entity_kind", "day_trends", "most_snoozed_occurrences")) continue
        if (key == "dismissals") {
            listOf("immediate", "snoozed", "unknown").forEach { disposition ->
                val raw = o.opt(disposition)
                if (raw is Number) put("dismissals_$disposition", ActivityMetric(raw.toDouble()))
                else if (raw is JSONObject) put("dismissals_$disposition", ActivityMetric(raw.optDouble("value").takeIf { raw.has("value") && !raw.isNull("value") }, raw.optLongOrNull("sample_n"), unknownN = raw.optLongOrNull("unknown_n")))
            }
            continue
        }
        if (key == "fire_to_dismiss_ms") {
            put(key, ActivityMetric(o.optDouble("mean").takeIf { o.has("mean") && !o.isNull("mean") }, o.optLongOrNull("sample_n"), incompleteN = o.optLongOrNull("incomplete_n"), secondaryValue = o.optDouble("median").takeIf { o.has("median") && !o.isNull("median") }))
            continue
        }
        put(key, ActivityMetric(if (o.has("value") && !o.isNull("value") && o.opt("value") is Number) o.optDouble("value") else null, o.optLongOrNull("sample_n"), o.optString("coverage").takeUnless { it == "null" || it.isBlank() }, o.optLongOrNull("denominator_n"), if (o.has("percent") && !o.isNull("percent")) o.optDouble("percent") else null, o.optLongOrNull("known_count_gap"), o.optLongOrNull("unknown_n"), o.optLongOrNull("incomplete_n"), o.optLongOrNull("fired_with_snooze_n")))
    } }
    val sample = root.optJSONObject("sample") ?: JSONObject(); val coverage = root.optJSONObject("coverage") ?: JSONObject(); val sources = coverage.optJSONObject("sources") ?: JSONObject()
    fun numberMap(key: String): Map<String, Long> {
        val obj = rawMetrics.optJSONObject(key) ?: return emptyMap()
        return buildMap { val keys = obj.keys(); while (keys.hasNext()) { val k = keys.next(); val v = obj.opt(k); if (v is Number) put(k, v.toLong()) } }
    }
    val recurrence = numberMap("by_recurrence")
    val trendArray = rawMetrics.optJSONArray("day_trends") ?: JSONArray()
    val trends = buildList { for (i in 0 until trendArray.length()) trendArray.optJSONObject(i)?.let { o ->
        val date = o.optString("date").takeIf { it.isNotBlank() && it != "null" } ?: return@let
        add(ActivityDayTrend(date, o.optLong("firings"), o.optLong("snoozes"), o.optLong("failures"), o.optLong("dismissals")))
    } }
    val topArray = rawMetrics.optJSONArray("most_snoozed_occurrences") ?: JSONArray()
    val top = buildList { for (i in 0 until topArray.length()) topArray.optJSONObject(i)?.let { o ->
        add(ActivityMostSnoozed(o.optString("title").takeUnless { it == "null" || it.isBlank() }, o.optLong("snooze_count")))
    } }
    return ActivityStats(range.optDateMs("from") ?: 0L, range.optDateMs("to") ?: 0L, metrics, sample.optLongOrNull("rows_scanned"), sample.optBoolean("truncated", false),
        ActivityCoverage(coverage.optString("status", "unknown"), coverage.optString("reason").takeUnless { it == "null" || it.isBlank() }, sources.optString("lifecycle", "unknown"), sources.optString("mutations", "unknown")),
        byDelivery = numberMap("by_delivery"), byRecurrence = recurrence, byEntityKind = numberMap("by_entity_kind"), dayTrends = trends, mostSnoozedOccurrences = top)
}
