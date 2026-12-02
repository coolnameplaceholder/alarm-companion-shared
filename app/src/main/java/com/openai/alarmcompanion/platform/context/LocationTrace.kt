package com.openai.alarmcompanion.platform.context

import android.content.Context
import com.openai.alarmcompanion.core.context.ContextClock
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import kotlin.math.roundToLong

/** Diagnostic projection only: never used as qualification, location state, or alarm authority.
 * No coordinates, place names, user text, device identifiers, or provider exception messages.
 * Each plan retains 64 recent events and cumulative counters for this definition revision.
 * Repeated healthy fixes are sampled; every rejection and state change enters the bounded ring.
 */
object LocationTrace {
    internal const val PREFS = "conditional_location_trace_v1"
    private const val LIMIT = 64
    private const val UPLOAD_INTERVAL_MS = 15 * 60_000L
    private val codes = setOf("location_observed", "location_admitted", "location_rejected", "geofence_callback",
        "registration_changed", "sampling_changed", "provider_failure", "sensing_degraded", "state_changed",
        "origin_confirmed", "arrival_progress", "activation_attempt", "activation_result", "alarm_scheduled",
        "policy_reset", "field_test")
    private val numeric = setOf("accuracy_m", "distance_m", "progress_s", "generation", "interval_ms", "count", "delay_ms", "fix_at")
    private val tokens = setOf("reason", "source", "result")
    private val states = setOf("ARMING", "WAIT_WINDOW", "ELIGIBLE", "UNAVAILABLE", "COMMITTED", "EXHAUSTED", "CANCELED")
    private val reasons = setOf("wrong_generation", "unknown_fence", "geofence_unavailable", "invalid_transition", "registration_failed", "registration_timeout", "provider_request_failed", "foreground_start_denied", "foreground_promotion_failed", "permission_missing", "high_accuracy_budget", "missing_accuracy", "stale", "future", "invalid_sample", "provider_timeout", "no_origin", "duplicate", "conflict", "wrong_boot", "wrong_stage", "before_activation", "outside_window", "inactive", "inaccurate", "uncertain_boundary", "waiting_for_origin", "waiting_for_destination", "confirming_destination", "qualified", "location_stale", "provider_unavailable", "output_unavailable", "sensing_restored_rebaseline", "recovery_observation_gap", "dispatch_retry", "observation_policy_changed", "origin_invalidated", "clock_changed", "condition_test_active", "paused", "dry_run_not_opted_in", "activity_permission_missing", "place_calibration_required", "background_precise_location_missing", "sensing_opt_in_required", "arming_failed", "dispatch_deadline_elapsed", "window_elapsed_before_output")
    private val sources = setOf("geofence", "activity_transition", "user", "passive", "fused", "bootstrap")
    private val results = setOf("requested", "registered", "failed", "off", "received", "started", "denied", "balanced", "high_accuracy", "accepted", "rejected", "committed", "scheduled", "unavailable", "missed", "dry_run", "live", "output_unavailable", "active", "stopped")
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun read(c: Context, id: String): JSONObject? = runCatching {
        prefs(c).getString(id, null)?.let(::JSONObject)?.takeIf { validSnapshot(it) }
    }.getOrNull()

    /** Validate before allocating a causal journal sequence. Invalid telemetry must never
     * wedge a later trigger/delivery receipt behind a permanently rejected diagnostic. */
    internal fun validSnapshot(o: JSONObject): Boolean = runCatching {
        fun keys(o:JSONObject)=o.keys().asSequence().toSet()
        fun integer(value:Any?,max:Long=253_402_300_799_999L)=value is Number && value.toDouble().isFinite() && value.toDouble()>=0 && value.toDouble()<=max && value.toDouble()%1.0==0.0
        if(keys(o)!=setOf("schema","started_at","updated_at","revision","dropped","summary","records"))return@runCatching false
        if(!integer(o.opt("schema")) || o.getLong("schema")!=1L || !integer(o.opt("revision")) || o.getLong("revision")<1 ||
            !integer(o.opt("dropped")) || !integer(o.opt("started_at")) || !integer(o.opt("updated_at")))return@runCatching false
        val start=o.getLong("started_at");val end=o.getLong("updated_at")
        if(start>end)return@runCatching false
        val summary=o.optJSONObject("summary")?:return@runCatching false
        val times=setOf("last_location_at","last_admitted_at","last_callback_at")
        for(key in keys(summary)){
            val value=summary.opt(key)
            val valid=when(key){
                in times -> integer(value) && (value as Number).toLong()<=end
                "distance_m","accuracy_m" -> integer(value,20_100_000)
                "observed","admitted","rejected","callbacks","progress_s" -> integer(value)
                "side" -> value in setOf("INSIDE","OUTSIDE","UNKNOWN")
                "provider_state" -> value in setOf("off","pending","active","degraded","unavailable")
                "origin_confirmed" -> value is Boolean
                else -> false
            }
            if(!valid)return@runCatching false
        }
        val records=o.optJSONArray("records")?:return@runCatching false
        if(records.length()>LIMIT)return@runCatching false
        for(i in 0 until records.length()){
            val event=records.optJSONObject(i)?:return@runCatching false
            if(event.optString("code") !in codes || !integer(event.opt("at")) || event.getLong("at") !in start..end)return@runCatching false
            if(event.has("fix_at")&&(!integer(event.opt("fix_at"))||event.getLong("fix_at")>event.getLong("at")))return@runCatching false
            val fields=JSONObject(event.toString()).apply{remove("at");remove("code")}
            val cleaned=cleanFields(fields)
            if(keys(cleaned)!=keys(fields))return@runCatching false
            for(key in keys(fields)){
                val original=fields.get(key);val canonical=cleaned.get(key)
                if(original is Number && canonical is Number){if(original.toDouble()!=canonical.toDouble())return@runCatching false}
                else if(original!=canonical)return@runCatching false
            }
        }
        true
    }.getOrDefault(false)

    internal fun cleanFields(fields: JSONObject): JSONObject {
        val clean = JSONObject()
        for (key in fields.keys()) {
            val value = fields.opt(key)
            when {
                key in numeric && value is Number && value.toDouble().isFinite() && value.toDouble() >= 0 ->
                    clean.put(key, value.toDouble().roundToLong().coerceAtMost(when(key){"accuracy_m", "distance_m" -> 20_100_000L; "interval_ms", "delay_ms" -> 86_400_000L; "fix_at" -> 253_402_300_799_999L; else -> 1_000_000_000L}))
                key in tokens && value is String && value in when(key){"reason" -> reasons; "source" -> sources; else -> results} -> clean.put(key, value)
                key in setOf("side", "previous_side") && value in setOf("INSIDE", "OUTSIDE", "UNKNOWN") -> clean.put(key, value)
                key in setOf("state", "previous_state") && value in states -> clean.put(key, value)
                key == "callback" && value in setOf("enter", "exit", "dwell") -> clean.put(key, value)
            }
        }
        return clean
    }

    fun record(c: Context, id: String, code: String, fields: JSONObject = JSONObject()) {
        // Diagnostics are a side effect, never a precondition for sensing or alarm dispatch.
        runCatching { recordLocked(c,id,code,fields) }
    }
    @Synchronized private fun recordLocked(c: Context, id: String, code: String, fields: JSONObject) {
        if (code !in codes) return
        val plan = ConditionalRuntime.store(c).get(id) ?: return
        val now = ContextClock.wall()
        val existing = read(c, id)?.takeIf { it.optLong("updated_at") <= now }
        if (existing == null) c.getSharedPreferences("conditional_location_trace_upload_v1", Context.MODE_PRIVATE).edit().remove(id).apply()
        val o = existing?.takeIf { it.optLong("revision") == plan.revision } ?: JSONObject()
            .put("schema", 1).put("started_at", now).put("revision", plan.revision)
            .put("dropped", 0).put("summary", JSONObject()).put("records", JSONArray())
        val fieldsClean = cleanFields(fields)
        if(fieldsClean.optLong("fix_at")>now)fieldsClean.remove("fix_at")
        val summary = o.getJSONObject("summary")
        fun increment(key: String) { summary.put(key, (summary.optLong(key) + 1).coerceAtMost(1_000_000_000L)) }
        val previousSide = summary.optString("side")
        val previousProviderState = summary.optString("provider_state")
        when (code) {
            "location_observed" -> {
                increment("observed"); summary.put("last_location_at", fieldsClean.optLong("fix_at",now))
                for (key in listOf("side", "accuracy_m", "distance_m")) if (fieldsClean.has(key)) summary.put(key, fieldsClean.get(key))
                if (fieldsClean.optString("source") == "fused" && fieldsClean.optString("result") in setOf("balanced", "high_accuracy")) {
                    summary.put("provider_state", "active")
                }
            }
            "location_admitted" -> { increment("admitted"); summary.put("last_admitted_at", fieldsClean.optLong("fix_at",now)) }
            "location_rejected" -> increment("rejected")
            "geofence_callback" -> { increment("callbacks"); summary.put("last_callback_at", now) }
            "provider_failure", "sensing_degraded" -> summary.put("provider_state", "degraded")
            "sampling_changed" -> summary.put("provider_state", when (fieldsClean.optString("result")) {
                "off", "stopped" -> "off"; "failed", "denied" -> "unavailable"
                "active", "started", "balanced", "high_accuracy" -> "active"; else -> "pending"
            })
            "origin_confirmed" -> summary.put("origin_confirmed", true)
            "policy_reset" -> {
                summary.put("origin_confirmed", false).put("progress_s", 0)
                listOf("last_location_at", "last_admitted_at", "side", "distance_m", "accuracy_m").forEach(summary::remove)
            }
            "arrival_progress" -> {
                summary.put("progress_s", fieldsClean.optLong("progress_s"))
                if(fieldsClean.optString("reason")=="waiting_for_origin")summary.put("origin_confirmed",false)
            }
        }
        val old = o.getJSONArray("records")
        val last = (old.length() - 1 downTo 0).asSequence().map { old.getJSONObject(it) }.firstOrNull { it.optString("code") == code }
        val providerChanged = summary.optString("provider_state") != previousProviderState
        // Counts/latest fix stay exact; stable high-rate fixes do not evict crossing/failure evidence.
        val stableFix = !providerChanged && code in setOf("location_observed", "location_admitted") &&
            (fieldsClean.optString("side").isEmpty() || previousSide == fieldsClean.optString("side")) &&
            last != null && now - last.optLong("at") in 0 until 30_000L
        val stableProgress = code == "arrival_progress" && last != null &&
            last.optLong("progress_s") == fieldsClean.optLong("progress_s") && last.optString("reason") == fieldsClean.optString("reason")
        if (!stableFix && !stableProgress) {
            if (code == "location_observed" && previousSide.isNotEmpty()) fieldsClean.put("previous_side", previousSide)
            fieldsClean.put("at", now).put("code", code)
            val records = JSONArray()
            val remove = (old.length() - LIMIT + 1).coerceAtLeast(0)
            for (i in remove until old.length()) records.put(old.getJSONObject(i))
            records.put(fieldsClean)
            o.put("records", records).put("dropped", o.optLong("dropped") + remove)
        }
        o.put("updated_at", now)
        val edit = prefs(c).edit().putString(id, o.toString())
        // Bounded even when historical conditional plans remain retained canonically.
        val otherIds=prefs(c).all.keys.filter{it!=id}
        if(otherIds.size>63)otherIds.sortedByDescending {
            runCatching { JSONObject(prefs(c).getString(it,"{}")!!).optLong("updated_at") }.getOrDefault(0L)
        }.drop(63).forEach { edit.remove(it) }
        edit.apply()
        // Diagnostic snapshots ride an existing sync. The coordinator independently
        // wakes the phone bridge for state changes, delivery and cancellation.
    }

    fun recordAll(c: Context, code: String, fields: JSONObject = JSONObject()) {
        for (target in ContextLocationPlans.targets(c)) {
            record(c, target.row.planId, code, fields)
        }
    }

    @Synchronized fun snapshot(c: Context, id: String): JSONObject? = read(c, id)?.let { JSONObject(it.toString()) }

    /** Upload through the existing authenticated causal report outbox. Never rewrite an in-flight
     * sequence; an offline phone holds at most one pending snapshot per plan and a newer local ring.
     * Telemetry failures cannot stop desired-state reconciliation or local qualification.
     */
    fun flush(c: Context, store: SqliteConditionalStore) {
        val p = c.getSharedPreferences("conditional_location_trace_upload_v1", Context.MODE_PRIVATE)
        for (id in prefs(c).all.keys) runCatching {
            val payload = snapshot(c, id) ?: return@runCatching
            val plan = store.get(id) ?: return@runCatching
            if (payload.optLong("revision") != plan.revision) return@runCatching
            val updated = payload.getLong("updated_at")
            val lastSnapshot = p.getLong(id, 0L)
            if (updated <= lastSnapshot) return@runCatching
            val lastBatch = p.getLong("batch:$id", 0L)
            val now = ContextClock.wall()
            if (lastSnapshot > 0 && plan.revision == p.getLong("revision:$id", 0L) &&
                now - lastBatch in 0 until UPLOAD_INTERVAL_MS) return@runCatching
            // Persist only the public bounded snapshot; metadata is separate from canonical state.
            while (payload.toString().toByteArray(Charsets.UTF_8).size > 12_000 && payload.getJSONArray("records").length() > 0) {
                payload.getJSONArray("records").remove(0); payload.put("dropped", payload.getLong("dropped") + 1)
            }
            if (store.enqueueDiagnostic(id, payload, Instant.ofEpochMilli(updated).toString())) {
                p.edit().putLong(id, updated).putLong("revision:$id", plan.revision).putLong("batch:$id", now).apply()
            }
        }.onFailure { ContextDiagnostics.event(c, "location_trace_upload_deferred") }
    }
}
