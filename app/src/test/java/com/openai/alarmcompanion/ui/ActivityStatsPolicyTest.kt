package com.openai.alarmcompanion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ActivityStatsPolicyTest {
    @Test fun absentAndUnavailableMetricsStayUnknownRatherThanZero() {
        assertEquals("Unknown", ActivityStatsPolicy.metricDisplay("observed_firings", null, false, false))
        assertEquals("Unknown", ActivityStatsPolicy.metricDisplay("observed_firings", ActivityMetric(null, 0), true, false))
        assertEquals("0", ActivityStatsPolicy.metricDisplay("observed_firings", ActivityMetric(0.0, 0), true, false))
    }

    @Test fun snoozeSummaryIncludesOnlyKnownCountAndDuration() {
        val full = ActivityEvent("e", happenedAtEpochMs = 0, action = "snoozed", provenance = ActivityProvenance.PHONE_OBSERVED,
            source = ActivitySource.PHONE, title = "Wake up", snoozeCount = 1, snoozedUntilEpochMs = 600_000, durationMs = 600_000)
        assertTrue(ActivityStatsPolicy.snoozeLine(full, java.time.ZoneId.of("UTC")).contains("Snoozed 10 min → 12:10 AM · Snooze #1"))
        val unknown = ActivityStatsPolicy.snoozeLine(full.copy(snoozeCount = null, snoozedUntilEpochMs = null, durationMs = null), java.time.ZoneId.of("UTC"))
        assertTrue(unknown.contains("duration unknown")); assertTrue(unknown.contains("Snooze count unknown"))
    }

    @Test fun parserKeepsCoverageAndDropsNoteBodiesFromStructuredSnapshots() {
        val parsed = parseActivityPage("""{"events":[{"event_id":"e1","happened_at":"2026-10-07T10:00:00Z","action":"edit","provenance":"accepted_mutation","source":"worker_control","notes_changed":true,"before":{"title":"A","notes":"secret","notes_changed":true},"after":{"title":"B"}}],"next_cursor":null,"scanned":1,"truncated":false,"coverage":{"status":"partial","reason":"old rows","sources":{"lifecycle":"available","mutations":"unavailable"}}}""")
        val row = parsed.events.single()
        assertEquals("worker_control", row.sourceValue)
        assertEquals("partial", parsed.coverage.status)
        assertFalse(row.before!!.containsKey("notes")); assertTrue(row.before!!.containsKey("notes_changed"))
        assertTrue(row.notesChanged == true)
        assertEquals("worker_control", row.toJson().optString("source"))
    }

    @Test fun activityQueryBoundsAndIncludesSupportedFilterDimensionsOnly() {
        val query = ActivityQuery(0, 1000, 500, search = "  a long title  ", filters = mapOf(
            "action" to "fire", "delivery" to "low", "recurrence" to "recurring", "series" to "series-1", "item" to "item-1", "link" to "linked", "time_range" to "today"
        ))
        val wire = query.wire()
        assertEquals("100", wire["limit"]); assertEquals("a long title", wire["search"]); assertEquals("fire", wire["action"])
        assertEquals("gentle", wire["alert_policy"]); assertEquals("true", wire["recurring"]); assertEquals("series-1", wire["series_id"])
        assertEquals("item-1", wire["entity_id"]); assertEquals("true", wire["linked"])
        assertFalse(wire.containsKey("time_range")); assertNull(wire["cursor"])
        assertTrue(runCatching { ActivityQuery(0, 1000, filters = mapOf("unsupported" to "value")).wire() }.isFailure)
        val policies = mapOf("high" to "urgent", "low" to "gentle", "no_urgency" to "vibrate", "calendar_only" to "none", "silent" to "legacy_silent")
        policies.forEach { (label, rawPolicy) -> assertEquals(rawPolicy, ActivityQuery(0, 1000, filters = mapOf("delivery" to label)).wire()["alert_policy"]) }
    }

    @Test fun multiSelectFiltersSerializeCanonicalFiniteSetsAndPreserveScalarFilters() {
        val query = ActivityQuery(0, 1000, cursor = "cursor", search = "wake", filters = mapOf(
            "action" to "snooze,fire,snooze", "delivery" to "high,low", "recurrence" to "one_time,recurring",
            "link" to "unlinked,linked", "entity_kind" to "reminder,event", "outcome" to "missed,failed",
            "series" to "series,id", "item" to "item-1"
        ))
        val wire = query.wire()
        assertEquals("fire,snooze", wire["action"])
        assertEquals("gentle,urgent", wire["alert_policy"])
        assertEquals("false,true", wire["recurring"])
        assertEquals("false,true", wire["linked"])
        assertEquals("event,reminder", wire["entity_kind"])
        assertEquals("failed,missed", wire["outcome"])
        assertEquals("series,id", wire["series_id"])
        assertEquals("item-1", wire["entity_id"])
        assertEquals("cursor", wire["cursor"]); assertEquals("wake", wire["search"])
        assertEquals(16, ActivityFilterPolicy.MAX_SELECTIONS)
        assertEquals(listOf("fire", "snooze"), ActivityFilterPolicy.selectedValues("action", "snooze,fire,fire"))
        assertEquals("failed", ActivityQuery(0, 1000, filters = mapOf("outcome" to "failure")).wire()["outcome"])
    }

    @Test fun multiSelectUsesOrWithinEachDimensionAndAndAcrossRemoteAndCachedRows() {
        val query = ActivityQuery(0, 1000, filters = mapOf(
            "action" to "fire,snooze", "provenance" to "phone_observed,accepted_mutation",
            "delivery" to "high,low", "entity_kind" to "event,reminder", "recurrence" to "recurring,one_time",
            "link" to "linked,unlinked", "outcome" to "failed,missed,unknown"
        ))
        val remote = ActivityEvent.fromJson(org.json.JSONObject("""{"event_id":"e","action":"snooze","provenance":"phone_observed","source":"alarm_history","entity_kind":"reminder","alert_policy":"gentle","recurring":true,"linked":false,"outcome":"failed"}"""), ActivitySource.WORKER)
        val cached = ActivityEvent.fromJson(remote.toJson(), ActivitySource.WORKER)
        assertTrue(ActivityStatsPolicy.matchesFilters(remote, query.filters))
        assertTrue(ActivityStatsPolicy.matchesFilters(cached, query.filters))
        assertEquals(ActivityStatsPolicy.matchesFilters(remote, query.filters), ActivityStatsPolicy.matchesFilters(cached, query.filters))
        assertEquals("gentle,urgent", query.wire()["alert_policy"])
        val wrongDelivery = cached.copy(alertPolicy = "none")
        assertFalse(ActivityStatsPolicy.matchesFilters(wrongDelivery, query.filters))
        val wrongAction = cached.copy(action = "edit")
        assertFalse(ActivityStatsPolicy.matchesFilters(wrongAction, query.filters))
        val wrongProvenance = cached.copy(provenance = ActivityProvenance.REQUESTED)
        assertFalse(ActivityStatsPolicy.matchesFilters(wrongProvenance, query.filters))
    }

    @Test fun snoozeOrDismissAndHighOrLowMatchRemoteAndOfflineRows() {
        val rows = listOf(
            ActivityEvent("s-high", action = "snooze", provenance = ActivityProvenance.PHONE_OBSERVED, source = ActivitySource.WORKER, alertPolicy = "urgent"),
            ActivityEvent("d-low", action = "dismiss", provenance = ActivityProvenance.PHONE_OBSERVED, source = ActivitySource.WORKER, alertPolicy = "gentle"),
            ActivityEvent("d-high", action = "dismiss", provenance = ActivityProvenance.PHONE_OBSERVED, source = ActivitySource.WORKER, alertPolicy = "urgent"),
            ActivityEvent("f-high", action = "fire", provenance = ActivityProvenance.PHONE_OBSERVED, source = ActivitySource.WORKER, alertPolicy = "urgent")
        )
        fun selected(events: List<ActivityEvent>, filters: Map<String, String>) = events.filter { ActivityStatsPolicy.matchesFilters(it, filters) }.map { it.eventId }
        val actions = mapOf("action" to "snooze,dismiss")
        assertEquals(listOf("s-high", "d-low", "d-high"), selected(rows, actions))
        assertEquals(4, selected(rows, mapOf("delivery" to "high,low")).size)
        val combined = actions + ("delivery" to "high")
        assertEquals(listOf("s-high", "d-high"), selected(rows, combined))
        val offline = rows.map { ActivityEvent.fromJson(it.toJson(), ActivitySource.WORKER) }
        assertEquals(selected(rows, combined), selected(offline, combined))
    }

    @Test fun unknownMetadataDoesNotMatchAnySelectedFiniteValue() {
        val unknown = ActivityEvent("unknown", action = "edit", provenance = ActivityProvenance.UNKNOWN, source = ActivitySource.UNKNOWN)
        val filters = mapOf("provenance" to "requested,accepted_mutation", "source" to "alarm_history,worker_control", "entity_kind" to "event,reminder", "delivery" to "high,low", "recurrence" to "one_time,recurring", "link" to "linked,unlinked")
        assertFalse(ActivityStatsPolicy.matchesFilters(unknown, filters))
        assertFalse(ActivityStatsPolicy.matchesFilters(unknown, mapOf("recurrence" to "one_time,recurring")))
        assertFalse(ActivityStatsPolicy.matchesFilters(unknown, mapOf("link" to "linked,unlinked")))
        assertFalse(ActivityStatsPolicy.matchesFilters(unknown, mapOf("unsupported" to "anything")))
    }

    @Test fun legacyCalendarProjectionUsesPrimaryKeyAndKeepsItsProvenance() {
        val projected = ActivityStatsPolicy.localHistoryEvent(CalendarHistoryEntry(CalendarHistoryAction.EDITED, "Visit", "Notes changed", 123, null, 42))
        assertEquals("local-calendar-history:42", projected.eventId)
        assertEquals(ActivityProvenance.LEGACY_LOCAL_ACCEPTED, projected.provenance)
        assertEquals(ActivitySource.LEGACY_CALENDAR_HISTORY, projected.source)
    }

    @Test fun lifecycleProjectionDedupesOnlyWhenTheAcknowledgementIdentityMatches() {
        assertEquals("history:ack-1", ActivityStatsPolicy.localLifecycleEventId("alarm-1", 8, "ack-1"))
        assertEquals("phone:alarm-1:8", ActivityStatsPolicy.localLifecycleEventId("alarm-1", 8, null))
        assertFalse(ActivityStatsPolicy.localLifecycleEventId("alarm-1", 8, null) == "history:8")
    }

    @Test fun outcomeFiltersUseEmittedTokensAndKeepNullOutcomesUnknown() {
        val fired = ActivityEvent("fire", action = "fire", provenance = ActivityProvenance.PHONE_OBSERVED, source = ActivitySource.PHONE)
        val failed = fired.copy(eventId = "failure", action = "failure", outcome = "failed")
        assertTrue(ActivityStatsPolicy.matchesFilters(fired, mapOf("outcome" to "success")))
        assertFalse(ActivityStatsPolicy.matchesFilters(fired, mapOf("outcome" to "unknown")))
        assertTrue(ActivityStatsPolicy.matchesFilters(failed, mapOf("outcome" to "failed")))
        assertTrue(ActivityStatsPolicy.matchesFilters(failed.copy(outcome = "failure"), mapOf("outcome" to "failed")))
        assertTrue(ActivityStatsPolicy.matchesFilters(failed, mapOf("outcome" to "failure")))
        val unknownMutation = fired.copy(action = "edit", provenance = ActivityProvenance.ACCEPTED_MUTATION)
        assertTrue(ActivityStatsPolicy.matchesFilters(unknownMutation, mapOf("outcome" to "unknown")))
        assertFalse(ActivityStatsPolicy.matchesFilters(unknownMutation.copy(outcome = "success"), mapOf("outcome" to "success")))
        assertFalse(ActivityStatsPolicy.matchesFilters(fired, mapOf("action" to "not-a-real-action")))
        assertTrue(runCatching { ActivityQuery(0, 1000, filters = mapOf("action" to "not-a-real-action")).wire() }.isFailure)
        assertFalse(ActivityFilterPolicy.isValidSelection("action", (1..17).joinToString(",") { "fire" }))
    }

    @Test fun snoozeMeanAndMedianExplainCompletedEpisodeCoverage() {
        assertEquals("Mean snoozes (completed fired episodes)", ActivityStatsPolicy.metricLabel("mean_snoozes_per_fired"))
        assertEquals("Coverage partial · completed fired episodes only · unknown n=3", ActivityStatsPolicy.metricCoverageNote("mean_snoozes_per_fired", ActivityMetric(1.5, 4, unknownN = 3)))
    }

    @Test fun mutationDetailsShowTimeAndDeliveryDeltasWithoutNoteBodies() {
        val event = ActivityEvent(
            eventId = "mutation:1", action = "move", provenance = ActivityProvenance.ACCEPTED_MUTATION, source = ActivitySource.WORKER,
            before = mapOf("fire_at" to "2026-10-07T10:00:00Z", "alert_policy" to "low", "title" to "Wake up"),
            after = mapOf("fire_at" to "2026-10-07T12:00:00Z", "alert_policy" to "high", "title" to "Wake up", "notes" to "private body"), notesChanged = true
        )
        val delta = ActivityStatsPolicy.mutationDeltaLines(event, java.time.ZoneId.of("UTC"))
        assertTrue(delta.any { it.startsWith("Time: Oct 7 · 10:00 AM → Oct 7 · 12:00 PM") })
        assertTrue(delta.contains("Delivery: Low → High")); assertTrue(delta.contains("Notes changed"))
        assertFalse(delta.toString().contains("private body"))
    }

    @Test fun cachedStatsParserKeepsBreakdownsTrendsAndTopRowsWithoutLeakingBodies() {
        val parsed = parseActivityStats("""{"range":{"from":"2026-10-01T00:00:00Z","to":"2026-10-07T00:00:00Z"},"metrics":{"observed_firings":{"value":2,"sample_n":2,"coverage":"partial"},"by_delivery":{"low":1,"high":1},"by_recurrence":{"recurring":1,"one_time":1,"unknown":0},"by_entity_kind":{"REMINDER":2},"day_trends":[{"date":"2026-10-01","firings":1,"snoozes":2,"failures":0,"dismissals":1}],"most_snoozed_occurrences":[{"occurrence_id":"secret-id","title":"Wake up","snooze_count":3,"notes":"must not be parsed"}]},"sample":{"rows_scanned":4,"truncated":false},"coverage":{"status":"partial","reason":"bounded","sources":{"lifecycle":"available","mutations":"available"}}}""")
        assertEquals(1L, parsed.byDelivery["low"])
        assertEquals(1L, parsed.byRecurrence["recurring"])
        assertEquals(2L, parsed.dayTrends.single().snoozes)
        assertEquals("Wake up", parsed.mostSnoozedOccurrences.single().title)
        assertFalse(parsed.mostSnoozedOccurrences.single().toString().contains("must not be parsed"))
    }
}
