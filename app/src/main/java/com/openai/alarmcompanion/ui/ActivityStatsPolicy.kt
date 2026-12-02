package com.openai.alarmcompanion.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object ActivityStatsPolicy {
    val defaultMetrics = listOf("observed_firings", "observed_snoozes", "snoozed_occurrences", "observed_failed_missed")
    val availableMetrics = defaultMetrics + listOf(
        "mean_snoozes_per_fired", "median_snoozes_per_fired", "mean_snooze_duration_ms", "median_snooze_duration_ms",
        "dismissals_immediate", "dismissals_snoozed", "dismissals_unknown", "fire_to_dismiss_ms"
    )

    fun metricLabel(key: String): String = when (key) {
        "observed_firings" -> "Observed firings"
        "observed_snoozes" -> "Observed snoozes"
        "snoozed_occurrences" -> "Reminders with observed snooze"
        "observed_failed_missed" -> "Observed failures / misses"
        "mean_snoozes_per_fired" -> "Mean snoozes (completed fired episodes)"
        "median_snoozes_per_fired" -> "Median snoozes (completed fired episodes)"
        "mean_snooze_duration_ms" -> "Mean recorded snooze duration"
        "median_snooze_duration_ms" -> "Median recorded snooze duration"
        "dismissals_immediate" -> "Dismissed without snooze"
        "dismissals_snoozed" -> "Dismissed after snooze"
        "dismissals_unknown" -> "Dismissal snooze history unknown"
        "fire_to_dismiss_ms" -> "Observed time to dismissal"
        else -> key.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    /** Null means the evidence cannot support a value. Never turn missing rows into a numeric zero. */
    fun metricDisplay(key: String, metric: ActivityMetric?, statsAvailable: Boolean, truncated: Boolean): String {
        if (!statsAvailable || metric == null || metric.value == null) return "Unknown"
        if (truncated && metric.coverage != "complete" && metric.coverage != "available") return "Partial"
        return when (key) {
            "mean_snoozes_per_fired", "median_snoozes_per_fired" -> "%.1f".format(metric.value)
            "mean_snooze_duration_ms", "median_snooze_duration_ms" -> durationLabel(metric.value.toLong())
            "fire_to_dismiss_ms" -> metric.secondaryValue?.let { "${durationLabel(metric.value.toLong())} mean · ${durationLabel(it.toLong())} median" } ?: durationLabel(metric.value.toLong())
            "snoozed_occurrences" -> metric.percent?.let { "${metric.value.toLong()} · %.1f%%".format(it) } ?: metric.value.toLong().toString()
            else -> metric.value.toLong().toString()
        }
    }

    fun metricCoverageNote(key: String, metric: ActivityMetric): String = when {
        key in setOf("mean_snoozes_per_fired", "median_snoozes_per_fired") && (metric.unknownN ?: 0L) > 0L ->
            "Coverage partial · completed fired episodes only · unknown n=${metric.unknownN}"
        metric.coverage != null -> "Coverage ${metric.coverage}"
        else -> "Coverage unknown"
    }

    fun coverageLabel(coverage: ActivityCoverage, stale: Boolean = false): String = when {
        stale -> "Showing saved results; the latest refresh failed."
        !coverage.isAvailable -> coverage.reason?.let { "Activity coverage unavailable: $it" } ?: "Activity coverage unavailable."
        coverage.isComplete -> "Worker and phone activity coverage available."
        else -> coverage.reason?.let { "Partial activity coverage: $it" } ?: "Partial activity coverage."
    } + (coverage.cacheRetainedFromEpochMs?.let { " Saved cache begins ${Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d, yyyy"))}." } ?: "")

    fun snoozeLine(event: ActivityEvent, zone: ZoneId = ZoneId.systemDefault()): String {
        val time = event.happenedAtEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ofPattern("h:mm a")) } ?: "Time unknown"
        val title = event.title?.takeIf(String::isNotBlank) ?: "Untitled item"
        val until = event.snoozedUntilEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).format(DateTimeFormatter.ofPattern("h:mm a")) }
        val duration = event.durationMs?.takeIf { it >= 0 }?.let { "${it / 60_000} min" }
        val untilText = when {
            duration != null && until != null -> "$duration → $until"
            duration != null -> duration
            until != null -> "until $until"
            else -> "duration unknown"
        }
        val number = event.snoozeCount?.let { " · Snooze #$it" } ?: " · Snooze count unknown"
        return "$time · $title / Snoozed $untilText$number"
    }

    fun mutationDeltaLines(event: ActivityEvent, zone: ZoneId = ZoneId.systemDefault()): List<String> {
        val before = event.before ?: return listOfNotNull(if (event.notesChanged == true) "Notes changed" else null)
        val after = event.after ?: return listOfNotNull(if (event.notesChanged == true) "Notes changed" else null)
        val lines = mutableListOf<String>()
        fun value(map: Map<String, Any?>, key: String): Any? = map[key]
        fun display(field: String, raw: Any?): String {
            val text = raw?.toString() ?: "Unknown"
            return when (field) {
                "fire_at" -> runCatching { Instant.parse(text).atZone(zone).format(DateTimeFormatter.ofPattern("MMM d · h:mm a")) }.getOrDefault(text)
                "alert_policy" -> when (text.lowercase()) { "high" -> "High"; "low" -> "Low"; "no_urgency" -> "No urgency"; "calendar_only" -> "Calendar only"; else -> text }
                "recurring", "linked", "canceled", "skipped" -> when (text) { "true", "1" -> "Yes"; "false", "0" -> "No"; else -> text }
                else -> text
            }
        }
        val fields = listOf("title" to "Title", "fire_at" to "Time", "alert_policy" to "Delivery", "entity_kind" to "Type", "recurring" to "Recurrence", "linked" to "Calendar link", "canceled" to "Canceled", "skipped" to "Skipped")
        fields.forEach { (key, label) ->
            val old = value(before, key); val new = value(after, key)
            if (old != null && new != null && old != new) lines += "$label: ${display(key, old)} → ${display(key, new)}"
        }
        if (event.notesChanged == true) lines += "Notes changed"
        return lines
    }

    fun localHistoryEvent(entry: CalendarHistoryEntry): ActivityEvent = ActivityEvent(
        eventId = "local-calendar-history:${entry.localId ?: "unknown"}",
        happenedAtEpochMs = entry.changedAt,
        action = when (entry.action) {
            CalendarHistoryAction.CREATED, CalendarHistoryAction.LINKED_ALERT -> "create"
            CalendarHistoryAction.CANCELED -> "cancel"
            CalendarHistoryAction.MOVED -> "move"
            CalendarHistoryAction.URGENCY_CHANGED -> "urgency"
            CalendarHistoryAction.EDITED -> "edit"
        },
        provenance = ActivityProvenance.LEGACY_LOCAL_ACCEPTED,
        source = ActivitySource.LEGACY_CALENDAR_HISTORY,
        sourceValue = "calendar_history",
        title = entry.title,
        titleSource = "snapshot",
        after = mapOf("summary" to entry.detail, "scope" to entry.scope?.name)
    )

    fun localLifecycleEventId(alarmId: String, sequence: Long, acknowledgementId: String?): String =
        acknowledgementId?.takeIf(String::isNotBlank)?.let { "history:$it" } ?: "phone:$alarmId:$sequence"

    fun matchesFilters(event: ActivityEvent, filters: Map<String, String>): Boolean = filters.all { (key, value) ->
        if (key !in FILTER_DIMENSIONS) return@all false
        if (key in ActivityFilterPolicy.multiSelectDimensions && !ActivityFilterPolicy.isValidSelection(key, value)) return@all false
        val selected = ActivityFilterPolicy.selectedValues(key, value)
        if (selected.isEmpty()) return@all true
        if (key in ActivityFilterPolicy.multiSelectDimensions) selected.any { candidate ->
            when (key) {
                "action" -> event.action.equals(candidate, true)
                "provenance" -> event.provenance.wireValue.equals(candidate, true)
                "source" -> event.sourceValue?.equals(candidate, true) == true
                "entity_kind" -> event.entityKind?.equals(candidate, true) == true
                "delivery" -> deliveryToken(event.alertPolicy)?.equals(candidate, true) == true
                "recurrence" -> event.recurring != null && (if (event.recurring) "recurring" else "one_time").equals(candidate, true)
                "link" -> event.linked != null && (if (event.linked) "linked" else "unlinked").equals(candidate, true)
                "outcome" -> when (candidate) {
                    "unknown" -> event.outcome == null && event.action !in setOf("fire", "snooze", "dismiss")
                    "success" -> event.action in setOf("fire", "snooze", "dismiss")
                    "failed", "failure" -> event.outcome?.lowercase() in setOf("failed", "failure")
                    else -> event.outcome?.equals(candidate, true) == true
                }
                else -> false
            }
        } else when (key) {
            "series" -> event.seriesId?.equals(value, true) == true
            "item" -> event.entityId?.equals(value, true) == true
            else -> true
        }
    }

    private fun deliveryToken(value: String?): String? = when (value?.uppercase()) {
        "GENTLE", "LOW" -> "low"
        "LOUD", "URGENT", "HIGH" -> "high"
        "VIBRATE", "NO_URGENCY" -> "no_urgency"
        "NONE", "CALENDAR_ONLY" -> "calendar_only"
        "SILENT" -> "silent"
        else -> value?.lowercase()
    }

    private fun durationLabel(ms: Long): String = when {
        ms < 0 -> "Unknown"
        ms < 60_000 -> "${ms / 1000}s"
        ms < 3_600_000 -> "${ms / 60_000} min"
        else -> "%.1f hr".format(ms / 3_600_000.0)
    }
}
