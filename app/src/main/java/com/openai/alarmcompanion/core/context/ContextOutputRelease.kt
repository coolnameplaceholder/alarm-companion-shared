package com.openai.alarmcompanion.core.context

import com.openai.alarmcompanion.BuildConfig
import org.json.JSONObject

/** Independently released shapes; the broad experimental gate remains closed. */
class ContextReleaseGate(private val allEnabled: Boolean, private val walkingEnabled: Boolean,
                         private val placeIds: Set<String> = emptySet()) : ContextOutputGate {
    val placeEnabled get() = placeIds.isNotEmpty()
    override fun enabled() = allEnabled || walkingEnabled || placeEnabled
    override fun allows(plan: ContextPlan): Boolean {
        if (allEnabled) return true
        val stage = plan.stages.singleOrNull() ?: return false
        val c = stage.condition
        return (stage.windows is ContextWindows.Always && walkingEnabled && c.kind in setOf(ContextKind.SUSTAINED_ACTIVITY, ContextKind.WALKING_START)) ||
            (c.kind in setOf(ContextKind.PLACE_ENTER, ContextKind.PLACE_EXIT) && c.placeId?.lowercase() in placeIds && !c.allowAlreadyInside)
    }

    fun allowsDefinition(definition: String): Boolean {
        if (allEnabled) return true
        return runCatching {
            val stages = JSONObject(definition).getJSONArray("stages")
            val stage = stages.takeIf { it.length() == 1 }?.getJSONObject(0) ?: return@runCatching false
            val window = stage.getJSONObject("windows").getString("kind")
            if (window !in setOf("always", "once", "recurring")) return@runCatching false
            val c = stage.getJSONObject("condition")
            when(c.getString("kind")) {
                "sustained_activity", "walking_start" -> window == "always" && walkingEnabled && c.getString("activity") == "WALKING"
                "place_enter", "place_exit" -> c.getString("place").lowercase() in placeIds &&
                    (!c.has("allow_already_inside") || c.get("allow_already_inside") == false)
                else -> false
            }
        }.getOrDefault(false)
    }

    companion object {
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)
        /** An invalid list closes the entire place gate; never a partial approval. */
        fun parsePlaceIds(raw: String): Set<String> {
            if (raw.isBlank()) return emptySet()
            val ids = raw.split(',').map(String::trim)
            return if (ids.size <= 100 && ids.all { uuid.matches(it) }) ids.map(String::lowercase).toSet() else emptySet()
        }
    }
}

object ContextOutputRelease {
    // No preference, bridge request or test button can widen these build-time gates.
    @Volatile internal var testGate: ContextReleaseGate? = null
    fun gate() = testGate ?: ContextReleaseGate(BuildConfig.CONTEXT_OUTPUT_ENABLED, BuildConfig.CONTEXT_WALKING_OUTPUT_ENABLED,
        ContextReleaseGate.parsePlaceIds(BuildConfig.CONTEXT_PLACE_OUTPUT_IDS))
    fun modeAllowed(mode: String, definition: String) = mode == "dry_run" || (mode == "live" && gate().allowsDefinition(definition))
}
