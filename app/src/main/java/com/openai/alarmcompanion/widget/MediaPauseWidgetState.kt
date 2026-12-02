package com.openai.alarmcompanion.widget

import android.content.Context
import java.util.UUID

internal object MediaPauseWidgetPolicy {
    const val DEFAULT_MINUTES = 30
    const val MAX_MINUTES = 7 * 24 * 60
    const val DEBOUNCE_MS = 3_000L

    fun minutes(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..MAX_MINUTES }

    fun acceptsTap(nowEpochMs: Long, previousEpochMs: Long): Boolean =
        previousEpochMs <= 0 || nowEpochMs < previousEpochMs || nowEpochMs - previousEpochMs >= DEBOUNCE_MS

    fun delayLabel(minutes: Int): String {
        require(minutes in 1..MAX_MINUTES)
        if (minutes < 60) return "${minutes} min"
        if (minutes < 24 * 60) {
            val hours = minutes / 60
            val remainder = minutes % 60
            return if (remainder == 0) "${hours}h" else "${hours}h ${remainder}m"
        }
        val days = minutes / (24 * 60)
        val hours = minutes % (24 * 60) / 60
        val remainder = minutes % 60
        val rest = listOfNotNull(if (hours > 0) "${hours}h" else null, if (remainder > 0) "${remainder}m" else null)
        return if (rest.isEmpty()) "${days}d" else "${days}d\n${rest.joinToString(" ")}"
    }
}

internal data class MediaPauseWidgetRequest(val requestId: String, val executeAtEpochMs: Long)

/** Only widget preferences live here. Canonical scheduled actions remain in the Worker and local action store. */
internal class MediaPauseWidgetState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("media_pause_widget", Context.MODE_PRIVATE)

    fun minutes(id: Int): Int = prefs.getInt("minutes_$id", prefs.getInt("last_minutes", MediaPauseWidgetPolicy.DEFAULT_MINUTES))

    fun isConfigured(id: Int): Boolean = prefs.contains("minutes_$id")

    fun saveMinutes(id: Int, minutes: Int) = synchronized(LOCK) {
        require(minutes in 1..MediaPauseWidgetPolicy.MAX_MINUTES)
        val edit = prefs.edit().putInt("minutes_$id", minutes).putInt("last_minutes", minutes)
            .remove("tap_$id")
        if (pendingRequest(id) == null) edit.putString("status_$id", "Tap to schedule")
        edit.apply()
    }

    fun pendingRequest(id: Int): MediaPauseWidgetRequest? {
        val requestId = prefs.getString("request_$id", null) ?: return null
        val executeAt = prefs.getLong("execute_$id", 0)
        return if (executeAt > 0) MediaPauseWidgetRequest(requestId, executeAt) else null
    }

    fun status(id: Int): String = prefs.getString("status_$id", "Tap to schedule") ?: "Tap to schedule"

    fun setStatus(id: Int, status: String) = synchronized(LOCK) {
        prefs.edit().putString("status_$id", status).apply()
    }

    fun begin(id: Int, nowEpochMs: Long): MediaPauseWidgetRequest? = synchronized(LOCK) {
        if (!isConfigured(id)) return@synchronized null
        if (!MediaPauseWidgetPolicy.acceptsTap(nowEpochMs, prefs.getLong("tap_$id", 0))) return@synchronized null
        val prior = pendingRequest(id)
        val request = if (prior != null) prior
            else MediaPauseWidgetRequest(UUID.randomUUID().toString(), nowEpochMs + minutes(id) * 60_000L)
        val saved = prefs.edit()
            .putLong("tap_$id", nowEpochMs)
            .putString("request_$id", request.requestId)
            .putLong("execute_$id", request.executeAtEpochMs)
            .putString("status_$id", "Scheduling…")
            .commit()
        check(saved) { "Widget request could not be persisted" }
        request
    }

    fun finish(id: Int, requestId: String, status: String, retryable: Boolean) = synchronized(LOCK) {
        if (prefs.getString("request_$id", null) != requestId) return@synchronized
        val edit = prefs.edit().putString("status_$id", status)
        if (!retryable) edit.remove("request_$id").remove("execute_$id")
        edit.apply()
    }

    fun remove(id: Int) = synchronized(LOCK) {
        prefs.edit().remove("minutes_$id").remove("status_$id").remove("tap_$id")
            .remove("request_$id").remove("execute_$id").apply()
    }

    companion object { private val LOCK = Any() }
}
