package com.openai.alarmcompanion.ui

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import com.openai.alarmcompanion.reconcile.BridgeTransportException

/** The common creation flow deals in intentions, never sensor vocabulary. */
enum class ContextIntention(val label: String, val kind: String) {
    WALK("Start walking", "walking_start"),
    LEAVE_HOME("Leave home in a vehicle", "property_departure_vehicle"),
    LEAVE("Leave somewhere", "place_exit"),
    ARRIVE("Arrive somewhere", "place_enter"),
    WALK_NEAR("Walking near somewhere", "place_and_walking");

    companion object {
        fun fromCondition(condition: JSONObject?): ContextIntention = entries.firstOrNull { it.kind == condition?.optString("kind") } ?: WALK
    }
}

/** A lost response can be retried without turning the same Save into another server mutation. */
class ContextMutationRetry {
    private var previousPayload: String? = null
    private var previousRequest: String? = null
    fun request(payload: JSONObject): String {
        val encoded = payload.toString()
        if (encoded == previousPayload) return requireNotNull(previousRequest)
        return JSONObject(encoded).put("version", "1").put("request_id", UUID.randomUUID().toString()).toString().also {
            previousPayload = encoded; previousRequest = it
        }
    }
}

object ContextConsumerModels {
    fun recurrence(kind: String, weekdays: Set<Int>, previous: JSONObject?): JSONObject {
        val result = if (previous?.optString("kind") == kind) JSONObject(previous.toString()) else JSONObject().put("kind", kind)
        if (kind == "weekly") result.put("weekdays", JSONArray(weekdays.sorted()))
        return result
    }

    fun saveError(error: Throwable?, fallback: String): String = if (error is BridgeTransportException) when (error.code) {
        "revision_conflict" -> "This item changed elsewhere. Reopen it before saving your changes."
        "place_configuration_required", "place_category_mismatch" -> "Choose a saved home or property for leaving, or save a suitable place first."
        "unreachable_fallback" -> "Give each earlier condition an end time so the next condition can start."
        "ambiguous_local_time_requires_offset", "offset_not_valid", "nonexistent_local_time" -> "That time falls on a clock change. Choose another time, or check clock-change options in Advanced."
        "device_place_windows_update_required" -> "Update and sync this phone to use saved-place time windows."
        "device_capability_unknown_sync_required" -> "Sync this phone so its supported reminder features can be checked."
        "device_update_required" -> "Update and sync this phone before saving this condition. Your existing reminder is unchanged."
        "context_output_release_required" -> "Alarm output is not available for this condition and place yet. Choose Record only, or use an approved place."
        "place_calibration_required" -> "This place needs its boundary checked before it can make an alarm. Choose Record only for now, or check the saved place."
        "unsupported_conditional", "unsupported_places" -> "This phone needs a compatible connection before it can save waiting reminders and places."
        else -> "$fallback Check your connection and try again."
    } else error?.message ?: fallback

    fun condition(intention: ContextIntention, placeId: String? = null, previous: JSONObject? = null, firstWalking: Boolean? = null): JSONObject {
        val walkingKind = if (firstWalking == false || (firstWalking == null && previous?.optString("kind") == "sustained_activity")) "sustained_activity" else "walking_start"
        val result = JSONObject().put("kind", if (intention == ContextIntention.WALK) walkingKind else intention.kind)
        if (intention == ContextIntention.WALK || intention == ContextIntention.WALK_NEAR) result.put("activity", "WALKING")
        if (intention != ContextIntention.WALK) {
            require(!placeId.isNullOrBlank()) { "Choose a saved place" }
            result.put(if (intention == ContextIntention.LEAVE_HOME) "property" else "place", placeId)
        }
        if (intention == ContextIntention.LEAVE_HOME) {
            result.put("travel_role", "driver_or_passenger")
            if (previous?.optString("kind") == intention.kind && previous.has("road_exit")) result.put("road_exit", previous.get("road_exit"))
        }
        if (intention == ContextIntention.ARRIVE) result.put("allow_already_inside", previous?.optBoolean("allow_already_inside", false) ?: false)
        return result
    }

    fun stage(intention: ContextIntention, placeId: String? = null, previous: JSONObject? = null, windows: JSONObject = JSONObject().put("kind", "always"), firstWalking: Boolean? = null): JSONObject =
        JSONObject().put("stage_id", previous?.optString("stage_id")?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString())
            .put("condition", condition(intention, placeId, previous?.optJSONObject("condition"), firstWalking)).put("windows", windows)
            .apply { if (previous?.has("expires_at") == true) put("expires_at", previous.get("expires_at")) }

    /** Preserve optional note metadata and null notes on unrelated edits. */
    fun definition(title: String, notes: String, stages: List<JSONObject>, previous: JSONObject? = null,
                   timezone: String = previous?.optString("timezone") ?: ZoneId.systemDefault().id,
                   delivery: JSONObject = previous?.optJSONObject("delivery") ?: JSONObject().put("urgency", "no_urgency"),
                   executionMode: String = previous?.optString("mode", "dry_run") ?: "dry_run"): JSONObject {
        require(title.isNotBlank() && title.length <= 200) { "Enter a reminder title of at most 200 characters" }
        require(notes.length <= 2000) { "Keep details to 2,000 characters or fewer" }
        require(stages.size in 1..8) { "Use one to eight conditions" }
        require(executionMode in setOf("dry_run", "live")) { "Choose an alarm or a silent simulation" }
        ZoneId.of(timezone)
        val definition = previous?.let { JSONObject(it.toString()) } ?: JSONObject()
        definition.put("schema", "conditional_plan.v1").put("label", title.trim()).put("timezone", timezone)
            .put("delivery", delivery).put("mode", executionMode).put("stages", JSONArray(stages))
        if (previous == null || notes != previous.optString("notes", "").takeUnless { previous.isNull("notes") }.orEmpty()) definition.put("notes", notes)
        return definition
    }

    /** Select the earlier fold automatically; reject a nonexistent clock time with a useful message. */
    fun onceWindow(date: LocalDate, start: LocalTime, end: LocalTime, timezone: String): JSONObject {
        val zone = ZoneId.of(timezone)
        fun offset(day: LocalDate, time: LocalTime): String {
            val offsets = zone.rules.getValidOffsets(LocalDateTime.of(day, time))
            require(offsets.isNotEmpty()) { "That clock time is skipped when clocks change. Choose another time." }
            return offsets.first().id.let { if (it == "Z") "+00:00" else it }
        }
        val endDate = if (end <= start) date.plusDays(1) else date
        return JSONObject().put("kind", "once").put("date", date.toString()).put("start", start.toString()).put("end", end.toString())
            .put("start_offset", offset(date, start)).put("end_offset", offset(endDate, end))
    }

    fun waitingFor(stage: JSONObject?, places: List<JSONObject>): String {
        val c = stage?.optJSONObject("condition") ?: return "Condition completed"
        val intention = ContextIntention.fromCondition(c)
        val ref = c.optString(if (intention == ContextIntention.LEAVE_HOME) "property" else "place")
        val alias = places.firstOrNull { it.optString("place_id") == ref }?.optString("alias")?.replaceFirstChar { it.uppercase() } ?: "saved place"
        return when (intention) {
            ContextIntention.WALK -> if (c.optString("kind") == "sustained_activity") "Steady walking (about a minute)" else intention.label
            ContextIntention.LEAVE_HOME -> "Leave $alias and travel in a vehicle"
            ContextIntention.LEAVE -> "Leave $alias (including on foot)"
            ContextIntention.ARRIVE -> "Arrive at $alias"
            ContextIntention.WALK_NEAR -> "Walk near $alias"
        }
    }

    fun place(name: String, latitude: Double, longitude: Double, category: String = "property", previous: JSONObject? = null): JSONObject {
        val alias = name.trim().lowercase()
        require(alias.matches(Regex("[a-z][a-z0-9_ -]{0,63}"))) { "Use a place name starting with a letter, using letters, numbers, spaces or dashes" }
        require(latitude.isFinite() && latitude in -90.0..90.0 && longitude.isFinite() && longitude in -180.0..180.0) { "Choose a valid place location" }
        val result = previous?.let { JSONObject(it.toString()).apply { remove("revision") } } ?: JSONObject()
        result.put("alias", alias).put("category", category).put("center", JSONObject().put("latitude", latitude).put("longitude", longitude))
        if (previous == null) result.put("radius_m", if (category == "regional") 1500.0 else 150.0)
            .put("confirmation_radius_m", if (category == "regional") 1200.0 else 60.0).put("outer_margin_m", if (category == "regional") 100.0 else 30.0)
            .put("calibration_status", "uncalibrated")
        return result
    }
}

/** Hiding a dimension changes presentation only; active values remain visible in the summary. */
object ActivityFilterPresentation {
    val dimensions = linkedMapOf("action" to "Action", "delivery" to "Urgency", "provenance" to "Evidence", "source" to "Source", "entity_kind" to "Type", "recurrence" to "Repeats", "series" to "Series", "item" to "Individual item", "link" to "Calendar link", "outcome" to "Outcome", "time_range" to "Time range", "search" to "Text search")
    val defaults = setOf("action", "delivery")
    fun visible(saved: Set<String>?) = (saved ?: defaults).intersect(dimensions.keys)
    fun active(filters: Map<String, String>) = filters.filter { (key, value) -> key in dimensions && value.isNotBlank() }
    fun hiddenActive(filters: Map<String, String>, visible: Set<String>) = active(filters).keys - visible
    fun summary(filters: Map<String, String>, visible: Set<String>): String {
        val active = active(filters)
        if (active.isEmpty()) return "No filters applied"
        val hidden = hiddenActive(filters, visible).size
        return "${active.size} active filter${if (active.size == 1) "" else "s"}${if (hidden > 0) " · $hidden hidden" else ""}"
    }
}
