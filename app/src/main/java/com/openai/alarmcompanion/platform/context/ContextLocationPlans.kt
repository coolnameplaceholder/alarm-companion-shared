package com.openai.alarmcompanion.platform.context

import android.content.Context
import com.openai.alarmcompanion.core.context.ContextClock
import com.openai.alarmcompanion.core.context.ContextState
import com.openai.alarmcompanion.core.context.GeoPoint
import com.openai.alarmcompanion.core.context.PlaceGeometry
import com.openai.alarmcompanion.core.context.PlaceShape
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONObject

internal object ContextLocationPlans {
    data class PlaceRef(val id: String, val revision: Long) {
        val fenceId get() = "$id:$revision"
    }

    data class Target(
        val row: SqliteConditionalStore.StoredPlan,
        val stage: JSONObject,
        val kind: String,
        val places: List<PlaceRef>,
        val testId: String?
    ) {
        val crossing get() = kind == "place_enter" || kind == "place_exit"
        val scope get() = "${row.planId}:${row.revision}:${row.cursor.generation}:${row.cursor.stageOrdinal}:${testId ?: row.cursor.activeOccurrenceId}"
    }

    data class Place(val shape: PlaceShape, val wakeRadius: Double) {
        private val confirmationExtent = shape.polygon.maxOfOrNull { PlaceGeometry.distance(shape.center, it) }
            ?: shape.radiusMeters
        val approachRadius = maxOf(1_500.0, wakeRadius + 600.0, confirmationExtent + shape.outerMarginMeters + 600.0)
        val nearRadius = confirmationExtent + shape.outerMarginMeters + 250.0
    }

    fun targets(c: Context, includeWaiting: Boolean = false): List<Target> {
        val store = ConditionalRuntime.store(c)
        val now = ContextClock.wall()
        return store.all().mapNotNull { row ->
            if (row.canceled || row.consumed || !ContextSensorRegistry.eligibleMode(row.mode, row.definitionJson)) return@mapNotNull null
            val test = ContextConditionTest.session(c, row.planId)?.takeIf { ContextConditionTest.isWaiting(c, row.planId) }
            if (test == null && (ContextSensorRegistry.isPaused(c, row.planId) ||
                    (row.mode != "live" && !ContextSensorRegistry.optedIn(c)))) return@mapNotNull null
            if (test == null && row.cursor.state != ContextState.ELIGIBLE &&
                !(includeWaiting && row.cursor.state == ContextState.WAIT_WINDOW)) return@mapNotNull null
            if (test == null && !includeWaiting && row.cursor.activeOccurrenceEndsAtMs?.let { it <= now } == true) return@mapNotNull null
            val ordinal = test?.getInt("stage") ?: row.cursor.stageOrdinal
            val stage = runCatching { JSONObject(row.definitionJson).getJSONArray("stages").getJSONObject(ordinal) }.getOrNull()
                ?: return@mapNotNull null
            val condition = stage.getJSONObject("condition")
            val kind = condition.getString("kind")
            fun ref(key: String): PlaceRef? {
                val id = condition.optString(key)
                val revision = condition.optLong("${key}_revision")
                return if (id.isNotEmpty() && revision > 0) PlaceRef(id, revision) else null
            }
            val places = when (kind) {
                "property_departure_vehicle" -> listOfNotNull(ref("property"), ref("road_exit"))
                "place_enter", "place_exit", "place_and_walking" -> listOfNotNull(ref("place"))
                else -> emptyList()
            }
            if (places.isEmpty()) null else Target(row, stage, kind, places, test?.getString("session_id"))
        }
    }

    fun place(c: Context, ref: PlaceRef): Place? {
        val data = ConditionalRuntime.store(c).place(ref.id, ref.revision) ?: return null
        val center = point(data.getJSONObject("center"))
        val polygon = data.optJSONArray("polygon")?.let { polygon ->
            List(polygon.length()) { point(polygon.getJSONObject(it)) }
        }.orEmpty()
        val radius = data.getDouble("radius_m")
        return Place(PlaceShape(center, data.optDouble("confirmation_radius_m", radius),
            data.optDouble("outer_margin_m", 30.0), data.optString("category") == "nearby", polygon), radius)
    }

    private fun point(data: JSONObject) = GeoPoint(data.getDouble("latitude"), data.getDouble("longitude"))
}
