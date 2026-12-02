package com.openai.alarmcompanion.platform.context

import android.content.Context
import com.google.android.gms.location.Priority
import org.json.JSONObject

internal enum class ContextLocationRate(val intervalMs: Long, val priority: Int) {
    FAR_STILL(120_000L, Priority.PRIORITY_BALANCED_POWER_ACCURACY),
    FAR_MOVING(45_000L, Priority.PRIORITY_BALANCED_POWER_ACCURACY),
    APPROACH(10_000L, Priority.PRIORITY_BALANCED_POWER_ACCURACY),
    PRECISE(5_000L, Priority.PRIORITY_HIGH_ACCURACY),
    DEGRADED(5_000L, Priority.PRIORITY_BALANCED_POWER_ACCURACY)
}

internal object ContextLocationPolicy {
    const val HIGH_BURST_MS = 120_000L
    const val HIGH_CUE_MS = 45_000L
    const val HIGH_COOLDOWN_MS = 15_000L
    const val HIGH_PER_HOUR_MS = 900_000L
    const val HOUR_MS = 3_600_000L
    private const val CUE_DEDUP_MS = 90_000L
    private const val MAX_CUE_AGE_MS = 180_000L

    fun rate(near: Boolean, approach: Boolean, moving: Boolean, cue: Boolean, highAllowed: Boolean): ContextLocationRate {
        return when {
            near || cue -> if (highAllowed) ContextLocationRate.PRECISE else ContextLocationRate.DEGRADED
            approach -> ContextLocationRate.APPROACH
            moving -> ContextLocationRate.FAR_MOVING
            else -> ContextLocationRate.FAR_STILL
        }
    }

    data class HighBudget(val until: Long, val retryAt: Long, val boot: String, val forCue: Boolean)

    @Synchronized fun admitCue(c: Context, key: String, received: Long, event: Long): Boolean {
        if (event < 0L || received - event !in 0..MAX_CUE_AGE_MS) return false
        val p = c.getSharedPreferences("context_location_budget", Context.MODE_PRIVATE)
        val boot = ContextSensorRegistry.boot(c)
        val same = p.getString("dedup_boot", null) == boot
        val recent = if (same) JSONObject(p.getString("dedup_cues", "{}") ?: "{}") else JSONObject()
        val previous = recent.optJSONObject(key)
        if (previous != null && (event <= previous.optLong("event") || received - previous.optLong("received") < CUE_DEDUP_MS)) return false
        recent.put(key, JSONObject().put("event", event).put("received", received))
        recent.keys().asSequence().sortedByDescending { recent.getJSONObject(it).optLong("received") }
            .drop(32).toList().forEach { recent.remove(it) }
        p.edit().putString("dedup_boot", boot).putString("dedup_cues", recent.toString()).apply()
        return true
    }

    @Synchronized fun reserveHigh(c: Context, now: Long, requestedMs: Long, forCue: Boolean = false): HighBudget {
        val p = c.getSharedPreferences("context_location_budget", Context.MODE_PRIVATE)
        val boot = ContextSensorRegistry.boot(c)
        val key = if (forCue) "cue" else "location"
        val previous = p.getLong("${key}_start", -1L)
        val same = p.getString("${key}_boot", null) == boot && previous >= 0 && now - previous in 0 until HOUR_MS
        val start = if (same) previous else now
        val used = if (same) p.getLong("${key}_used", 0L) else 0L
        val untilReset = start + HOUR_MS - now
        // An independently admitted physical cue gets a short verification even when
        // ordinary proximity sampling spent its budget. Keep its use measurable.
        val duration = if (forCue) minOf(HIGH_CUE_MS, requestedMs) else minOf(HIGH_PER_HOUR_MS - used, requestedMs, untilReset)
        if (duration <= 0L) return HighBudget(0L, start + HOUR_MS, boot, forCue)
        p.edit().putString("${key}_boot", boot).putLong("${key}_start", start).putLong("${key}_used", used + duration).apply()
        return HighBudget(now + duration, start + HOUR_MS, boot, forCue)
    }

    @Synchronized fun returnUnused(c: Context, reservation: HighBudget, now: Long) {
        val remaining = reservation.until - now
        if (remaining <= 0L || reservation.boot != ContextSensorRegistry.boot(c)) return
        val p = c.getSharedPreferences("context_location_budget", Context.MODE_PRIVATE)
        val key = if (reservation.forCue) "cue" else "location"
        if (p.getLong("${key}_start", -1L) != reservation.retryAt - HOUR_MS) return
        p.edit().putLong("${key}_used", maxOf(0L, p.getLong("${key}_used", 0L) - remaining)).apply()
    }
}
