package com.openai.alarmcompanion.ui

import com.openai.alarmcompanion.data.SqliteConditionalStore.StoredPlan
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A projection of canonical daily children, never another schedule or completion record. */
object ContextRoutinePresentation {
    data class Cycle(val routineId: String, val date: String, val start: Long, val cutoff: Long, val alarmId: String, val alarmRevision: Long)

    fun cycle(row: StoredPlan): Cycle? = runCatching {
        val c = JSONObject(row.definitionJson).getJSONObject("daily_cycle")
        Cycle(c.getString("routine_id"), c.getString("cycle_date"), c.getLong("window_start_epoch_ms"),
            c.getLong("cutoff_epoch_ms"), c.getString("alarm_id"), c.getLong("alarm_revision"))
    }.getOrNull()

    /** Keep today's completed cycle visible until its cutoff; do not imply tomorrow already fired. */
    fun visible(rows: List<StoredPlan>, now: Long): List<StoredPlan> {
        val ordinary = rows.filter { cycle(it) == null }
        val routines = rows.filter { cycle(it) != null }.groupBy { cycle(it)!!.routineId }.values.map { children ->
            val ordered = children.sortedBy { cycle(it)!!.start }
            ordered.firstOrNull { val c = cycle(it)!!; c.start <= now && now < c.cutoff }
                ?: ordered.firstOrNull { !it.canceled && cycle(it)!!.cutoff > now }
                ?: ordered.last()
        }
        return ordinary + routines
    }

    fun window(row: StoredPlan): String {
        val c = cycle(row) ?: return ""
        val zone = ZoneId.of(JSONObject(row.definitionJson).getString("timezone"))
        val format = DateTimeFormatter.ofPattern("h:mm a")
        return "Every day · ${Instant.ofEpochMilli(c.start).atZone(zone).format(format)}–${Instant.ofEpochMilli(c.cutoff).atZone(zone).format(format)}"
    }

    fun cutoff(row: StoredPlan): String {
        val c = cycle(row) ?: return ""
        val zone = ZoneId.of(JSONObject(row.definitionJson).getString("timezone"))
        return Instant.ofEpochMilli(c.cutoff).atZone(zone).format(DateTimeFormatter.ofPattern("MMM d · h:mm a"))
    }
}
