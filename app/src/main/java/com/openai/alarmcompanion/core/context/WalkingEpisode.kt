package com.openai.alarmcompanion.core.context

/** Event-time evidence; callback cadence is a request, never a clock guarantee. */
data class WalkingProgress(val seconds: Int = 0, val goodSamples: Int = 0, val qualified: Boolean = false,
    val reason: String = "no_recent_data", val firstElapsed: Long? = null, val lastElapsed: Long? = null,
    val steps:Int = 0)

object WalkingEpisode {
    const val MAX_DELIVERY_AGE_MS = 180_000L
    const val FRESH_MS = 90_000L
    const val MAX_GAP_MS = 90_000L

    fun bucket(sample: ContextEvidence):String =
        "${sample.kind}|${sample.generation}|${sample.bootId}|${sample.definitionHash}|${sample.stageId}|${sample.elapsedMs}|${sample.placeId}|${if(sample.kind==EvidenceKind.TRANSITION)sample.detail else ""}"

    fun assess(input: List<ContextEvidence>, now: Long): WalkingProgress {
        val events = normalize(input).filter { it.kind == EvidenceKind.ACTIVITY ||
            (it.kind == EvidenceKind.TRANSITION && it.activity == ContextActivity.WALKING) }
            .sortedWith(compareBy<ContextEvidence> { it.elapsedMs }
                .thenBy { if (it.kind == EvidenceKind.TRANSITION) 0 else 1 }
                .thenBy { if (it.detail == "exit") 1 else 0 })
        val ordered = events.filter { it.kind == EvidenceKind.ACTIVITY && it.source != "gms_transition" }
        if (ordered.isEmpty()) return WalkingProgress()
        var walkingEntered = false
        val positiveKeys = mutableSetOf<String>()
        var boundary = Long.MIN_VALUE
        var negative: ContextEvidence? = null
        for (sample in events) {
            if (sample.kind == EvidenceKind.TRANSITION) {
                if (sample.detail == "exit") { walkingEntered = false; boundary = maxOf(boundary, sample.elapsedMs) }
                else if (sample.detail == "enter") walkingEntered = true
                continue
            }
            val positive = (sample.activity == ContextActivity.WALKING && sample.confidence >= 50) ||
                (sample.activity == ContextActivity.ON_FOOT && sample.confidence >= 70 && walkingEntered)
            if (positive) positiveKeys += sample.key
            if (sample.activity in setOf(ContextActivity.RUNNING, ContextActivity.IN_VEHICLE) && sample.confidence >= 80) boundary = maxOf(boundary, sample.elapsedMs)
            if (sample.activity == ContextActivity.STILL && sample.confidence >= 70) {
                negative?.let { if (sample.elapsedMs - it.elapsedMs in 15_000L..60_000L) boundary = maxOf(boundary, sample.elapsedMs) }
                negative = sample
            } else if (positive) negative = null
        }
        fun positive(sample: ContextEvidence) = sample.key in positiveKeys
        var run = ordered.filter { it.elapsedMs > boundary }
        val breakIndex = run.zipWithNext().indexOfLast { (a,b) -> b.elapsedMs - a.elapsedMs > MAX_GAP_MS }
        if (breakIndex >= 0) run = run.drop(breakIndex + 1)
        val good = run.filter(::positive)
        if (good.isEmpty()) return WalkingProgress(reason = "negative_evidence")
        val last = good.last()
        if (now - last.elapsedMs > FRESH_MS) return WalkingProgress(reason = "no_recent_data", lastElapsed = last.elapsedMs)
        if (run.last().elapsedMs > last.elapsedMs) return WalkingProgress(reason = "negative_evidence", lastElapsed = run.last().elapsedMs)
        // UNKNOWN/single STILL gets no positive credit. Cap interpolation so sparse
        // observations cannot invent minutes of walking between two classifications.
        val first = good.first()
        val candidate = run.filter { it.elapsedMs >= first.elapsedMs && it.elapsedMs <= last.elapsedMs }
        val span = last.elapsedMs - first.elapsedMs
        val positiveMs = candidate.zipWithNext().sumOf { (a,b) ->
            if (positive(a)) minOf(45_000L, b.elapsedMs - a.elapsedMs) else 0L
        }
        val qualifies = good.size >= 3 && span >= 60_000L && positiveMs >= 45_000L && positiveMs * 10 >= span * 7
        return WalkingProgress(minOf(180, (span / 1_000L).toInt()), good.size, qualifies,
            if (qualifies) "ready" else "walking_longer", first.elapsedMs, last.elapsedMs)
    }

    /** Order-independent collapse, including two providers describing the same instant. */
    fun normalize(input: List<ContextEvidence>): List<ContextEvidence> = input.groupBy(::bucket).values.map { group ->
        val canonical = group.minWith(compareBy<ContextEvidence> { it.receivedElapsedMs }.thenBy { it.atEpochMs }
            .thenBy { it.source }.thenBy { it.activity?.name }.thenBy { it.confidence })
        val meanings = group.map { listOf(it.activity, it.confidence, it.placeSide, it.placeRevision, it.accuracyMeters,
            it.distanceBeyondOuterMeters, it.displacementFromInsideMeters, it.latitude, it.longitude, it.detail) }.distinct()
        if (meanings.size == 1) canonical
        else if (canonical.kind == EvidenceKind.ACTIVITY) canonical.copy(activity = ContextActivity.UNKNOWN, confidence = 0, detail = "conflict")
        else if (canonical.kind == EvidenceKind.PLACE) canonical.copy(placeSide = PlaceSide.UNKNOWN, detail = "conflict")
        else canonical
    }.sortedWith(compareBy<ContextEvidence> { it.elapsedMs }.thenBy { it.kind.name }.thenBy { it.source })
}
