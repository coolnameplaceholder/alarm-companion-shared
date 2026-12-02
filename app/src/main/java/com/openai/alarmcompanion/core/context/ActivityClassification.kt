package com.openai.alarmcompanion.core.context

/** Parent ON_FOOT must not hide a specific child; parent alone is not walking. */
object ActivityClassification {
    fun select(confidences: Map<ContextActivity, Int>): Pair<ContextActivity, Int> {
        fun confidence(type: ContextActivity) = confidences[type] ?: 0
        if (confidence(ContextActivity.IN_VEHICLE) >= 80) return ContextActivity.IN_VEHICLE to confidence(ContextActivity.IN_VEHICLE)
        if (confidence(ContextActivity.STILL) >= 70) return ContextActivity.STILL to confidence(ContextActivity.STILL)
        val walking = confidence(ContextActivity.WALKING)
        val running = confidence(ContextActivity.RUNNING)
        if (walking >= 50 && walking > running) return ContextActivity.WALKING to walking
        if (running >= 50 && running >= walking) return ContextActivity.RUNNING to running
        return (confidences.maxByOrNull { it.value } ?: (ContextActivity.UNKNOWN to 0).let { java.util.AbstractMap.SimpleEntry(it.first,it.second) })
            .let { it.key to it.value }
    }
}
