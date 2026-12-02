package com.openai.alarmcompanion.core.context

import java.time.ZoneId

/** Pure, replayable decision function. Its decision is committed only by the store CAS. */
class ConditionalReducer {
    fun reduce(plan: ContextPlan, before: ContextCursor, input: List<ContextEvidence>, nowEpochMs: Long, nowElapsedMs: Long): ContextReduction {
        if (before.consumed || before.state == ContextState.CANCELED || plan.canceled) return ContextReduction(before, null, null, emptyList())
        val zone = ZoneId.of(plan.timezone)
        var cursor = before
        var ordinal = cursor.stageOrdinal
        var occurrence: ContextOccurrence? = null
        var nextWake: Long? = null
        while (ordinal < plan.stages.size) {
            val stage = plan.stages[ordinal]
            val through = if (stage.windows.isUnbounded) nowEpochMs else maxOf(nowEpochMs, cursor.activationEpochMs)
            val occurrences = stage.windows.occurrences(zone, through)
            val newlyClosed = occurrences.filter { it.id !in cursor.closedOccurrenceIds && nowEpochMs >= it.endsAtMs }
            if (newlyClosed.isNotEmpty()) cursor = cursor.copy(closedOccurrenceIds = cursor.closedOccurrenceIds + newlyClosed.map { it.id })
            val live = occurrences.firstOrNull { it.id !in cursor.closedOccurrenceIds && !it.skipped && nowEpochMs >= maxOf(it.startsAtMs, cursor.activationEpochMs) && nowEpochMs < it.endsAtMs }
            if (live != null) {
                occurrence = live
                nextWake = live.endsAtMs
                cursor = cursor.copy(stageOrdinal = ordinal, state = ContextState.ELIGIBLE, activeOccurrenceId = live.id,
                    activeOccurrenceEndsAtMs = live.endsAtMs,
                    placeOrigin = cursor.placeOrigin?.takeIf { it.occurrenceId == live.id && it.stageId == stage.id })
                break
            }
            val remaining = occurrences.firstOrNull { it.id !in cursor.closedOccurrenceIds && it.startsAtMs > nowEpochMs }
            val exhausted = when (val windows = stage.windows) {
                is ContextWindows.Once -> cursor.closedOccurrenceIds.contains(windows.date.toString())
                is ContextWindows.Always -> windows.expiresAtMs != null && nowEpochMs >= windows.expiresAtMs
                is ContextWindows.Recurring -> {
                    (windows.maxOccurrences != null && occurrences.size >= windows.maxOccurrences && occurrences.all { it.id in cursor.closedOccurrenceIds }) ||
                        (windows.endDate != null && run {
                        val horizon=windows.endDate.plusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
                        val full=windows.occurrences(zone,horizon)
                        if(full.isEmpty()) nowEpochMs >= windows.endDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                        else nowEpochMs >= full.last().endsAtMs && full.all { it.id in cursor.closedOccurrenceIds }
                    })
                }
            }
            if (!exhausted) {
                nextWake = remaining?.startsAtMs ?: when (val windows = stage.windows) {
                    is ContextWindows.Always -> windows.expiresAtMs
                    is ContextWindows.Recurring -> nowEpochMs + 86_400_000L
                    else -> null
                }
                cursor = cursor.copy(stageOrdinal = ordinal, state = ContextState.WAIT_WINDOW,
                    activeOccurrenceId = null, activeOccurrenceEndsAtMs = null, placeOrigin = null)
                break
            }
            ordinal++
            cursor = cursor.copy(stageOrdinal = ordinal, closedOccurrenceIds = emptySet(), activationEpochMs = nowEpochMs,
                activationElapsedMs = nowElapsedMs, state = ContextState.ARMING, activeOccurrenceId = null,
                activeOccurrenceEndsAtMs = null, placeOrigin = null)
        }
        if (ordinal >= plan.stages.size) return ContextReduction(cursor.copy(state = ContextState.EXHAUSTED), null, null, emptyList())
        val active = occurrence ?: return ContextReduction(cursor, null, nextWake, emptyList())
        val stage = plan.stages[ordinal]
        val startMs = maxOf(active.startsAtMs, cursor.activationEpochMs)
        val filtered = (input.asSequence().filter {
            it.stageId == stage.id && it.definitionHash == plan.definitionHash && it.generation == cursor.generation && it.bootId == cursor.bootId &&
                it.elapsedMs >= cursor.activationElapsedMs && it.atEpochMs >= startMs && it.atEpochMs < active.endsAtMs &&
                it.receivedElapsedMs >= it.elapsedMs && it.receivedElapsedMs - it.elapsedMs <= WalkingEpisode.MAX_DELIVERY_AGE_MS &&
                it.atEpochMs <= nowEpochMs && it.elapsedMs <= nowElapsedMs
        }.sortedWith(compareBy<ContextEvidence> { it.elapsedMs }.thenBy { it.kind.name }).toList())
        val samples = WalkingEpisode.normalize(filtered).takeLast(256)
        val latestGap = samples.lastOrNull { it.kind == EvidenceKind.GAP }?.elapsedMs ?: Long.MIN_VALUE
        val candidate = samples.filter { it.elapsedMs > latestGap }
        val walking = if(stage.condition.kind==ContextKind.WALKING_START)WalkingStart.assess(candidate,nowElapsedMs)else WalkingEpisode.assess(candidate, nowElapsedMs)
        val crossing = stage.condition.kind.crossingDestination?.let { destination ->
            crossing(plan, stage, active, cursor, candidate, latestGap, nowElapsedMs, destination)
        }
        if (crossing != null) cursor = cursor.copy(placeOrigin = crossing.first)
        val qualifies = when (stage.condition.kind) {
            ContextKind.WALKING_START -> walking.qualified
            ContextKind.SUSTAINED_ACTIVITY -> sustained(candidate, ContextActivity.WALKING, nowElapsedMs) != null
            ContextKind.PLACE_ENTER, ContextKind.PLACE_EXIT -> crossing?.second?.reason == "qualified"
            ContextKind.PLACE_AND_WALKING -> {
                val walk = sustained(candidate, ContextActivity.WALKING, nowElapsedMs)
                walk != null && insideDuring(candidate, stage.condition, walk.second - 30_000L, walk.second, nowElapsedMs)
            }
            ContextKind.PROPERTY_DEPARTURE_VEHICLE -> departure(candidate, stage.condition, nowElapsedMs, cursor.activationElapsedMs)
        }
        val result = if (qualifies && nowEpochMs < active.endsAtMs - 5_000L) ContextQualification(plan.id, stage.id, active.id, nowEpochMs, stage.condition.kind.name.lowercase()) else null
        return ContextReduction(cursor.copy(gapReason = null), result, nextWake, samples, walking, crossing?.second)
    }

    private fun sustained(samples: List<ContextEvidence>, target: ContextActivity, now: Long, after: Long = Long.MIN_VALUE): Pair<Long, Long>? {
        if (target == ContextActivity.WALKING) {
            val progress = WalkingEpisode.assess(samples.filter { it.elapsedMs >= after }, now)
            return if (progress.qualified) progress.firstElapsed!! to progress.lastElapsed!! else null
        }
        val activities = samples.filter { it.kind in setOf(EvidenceKind.ACTIVITY,EvidenceKind.GAP) && it.elapsedMs >= after }.sortedBy { it.elapsedMs }
        val good = activities.filter { it.kind == EvidenceKind.ACTIVITY && it.activity == target && it.confidence >= 80 }
        if (good.isEmpty() || now - good.last().elapsedMs > 20_000L || activities.lastOrNull()?.elapsedMs != good.last().elapsedMs) return null
        for (first in good.indices) {
            val tail = good.drop(first)
            if (tail.size < 3 || tail.last().elapsedMs - tail.first().elapsedMs < 60_000L) continue
            if (tail.zipWithNext().any { (a, b) -> b.elapsedMs - a.elapsedMs > 30_000L || b.elapsedMs == a.elapsedMs }) continue
            if (activities.any { it.elapsedMs in tail.first().elapsedMs..tail.last().elapsedMs && (it.activity != target || it.confidence < 80) }) continue
            return tail.first().elapsedMs to tail.last().elapsedMs
        }
        return null
    }

    private fun placeSamples(samples: List<ContextEvidence>, condition: ContextCondition): List<ContextEvidence> =
        samples.filter { it.kind == EvidenceKind.PLACE && it.placeId == condition.placeId && it.placeRevision == condition.placeRevision }
            .sortedBy { it.elapsedMs }

    private fun stable(samples: List<ContextEvidence>, side: PlaceSide, now: Long, dwellMs: Long = 30_000L): Pair<Long, Long>? {
        val latest = samples.lastOrNull { it.placeSide == side } ?: return null
        if (now - latest.elapsedMs > 20_000L) return null
        for (first in samples.indices) {
            val tail = samples.drop(first)
            if (tail.first().placeSide != side || tail.last().placeSide != side || tail.size < 2) continue
            if (tail.last().elapsedMs - tail.first().elapsedMs < dwellMs) continue
            if (tail.zipWithNext().any { (a, b) -> a.placeSide != side || b.placeSide != side || b.elapsedMs - a.elapsedMs > 30_000L || b.elapsedMs == a.elapsedMs }) continue
            return tail.first().elapsedMs to tail.last().elapsedMs
        }
        return null
    }

    private data class PlaceRun(val first: Long, val last: Long, val count: Int)

    /** A new side or a long break interrupts a dwell. Earlier confirmed dwells
     * remain available when the phone reports uncertainty at the boundary. */
    private fun placeRuns(samples: List<ContextEvidence>, side: PlaceSide): List<PlaceRun> {
        val runs = mutableListOf<PlaceRun>()
        var start = 0L
        var last = 0L
        var lastCounted = 0L
        var count = 0
        for (sample in samples) {
            val time = sample.elapsedMs
            if (count > 0 && (sample.placeSide != side || time - last !in 1..30_000L)) {
                runs += PlaceRun(start, last, count)
                count = 0
            }
            if (sample.placeSide != side) continue
            if (count == 0) {
                start = time
                lastCounted = time
                count = 1
            } else if (time - lastCounted >= 2_000L) {
                lastCounted = time
                count++
            }
            last = time
        }
        if (count > 0) runs += PlaceRun(start, last, count)
        return runs
    }

    private fun crossing(
        plan: ContextPlan, stage: ContextStage, occurrence: ContextOccurrence, cursor: ContextCursor,
        samples: List<ContextEvidence>, latestGap: Long, now: Long, destination: PlaceSide
    ): Pair<ContextPlaceOrigin?, ContextPlaceProgress> {
        val places = placeSamples(samples, stage.condition)
        val originSide = if (destination == PlaceSide.INSIDE) PlaceSide.OUTSIDE else PlaceSide.INSIDE
        val remembered = cursor.placeOrigin?.takeIf { origin ->
            origin.definitionHash == plan.definitionHash && origin.desiredRevision == plan.desiredRevision &&
                origin.stageId == stage.id && origin.occurrenceId == occurrence.id &&
                origin.generation == cursor.generation && origin.bootId == cursor.bootId &&
                origin.firstElapsedMs >= cursor.activationElapsedMs && origin.firstElapsedMs > latestGap &&
                now - origin.lastElapsedMs in 0..PLACE_ORIGIN_MAX_AGE_MS &&
                places.none { it.elapsedMs in origin.firstElapsedMs..origin.lastElapsedMs && it.placeSide != originSide }
        }
        val observed = placeRuns(places, originSide).lastOrNull { run ->
            run.last - run.first >= 30_000L && now - run.last <= PLACE_ORIGIN_MAX_AGE_MS
        }
        val origin = if (observed != null && (remembered == null || observed.last > remembered.lastElapsedMs)) {
            ContextPlaceOrigin(plan.definitionHash, plan.desiredRevision, stage.id, occurrence.id,
                cursor.generation, cursor.bootId, observed.first, observed.last)
        } else remembered
        if (origin == null && !stage.condition.allowAlreadyInside) {
            return null to ContextPlaceProgress("waiting_for_origin")
        }
        val latest = places.lastOrNull()
        val destinationRun = placeRuns(places, destination).lastOrNull {
            it.last == latest?.elapsedMs && now - it.last <= 20_000L && it.first > (origin?.lastElapsedMs ?: Long.MIN_VALUE)
        } ?: return origin to ContextPlaceProgress("waiting_for_destination")
        val duration = destinationRun.last - destinationRun.first
        val requiredSamples = if (destination == PlaceSide.INSIDE && !stage.condition.allowAlreadyInside) 3 else 2
        val dwell = if (stage.condition.allowAlreadyInside) 30_000L else 15_000L
        val qualified = duration >= dwell && destinationRun.count >= requiredSamples
        return origin to ContextPlaceProgress(if (qualified) "qualified" else "confirming_destination",
            (minOf(dwell, duration) / 1000L).toInt(), destinationRun.count, destinationRun.last)
    }

    private fun insideDuring(samples: List<ContextEvidence>, condition: ContextCondition, from: Long, to: Long, now: Long): Boolean {
        val places = placeSamples(samples, condition).filter { it.elapsedMs <= now }
        val lastContradiction = places.indexOfLast { it.placeSide != PlaceSide.INSIDE }
        val run = places.drop(lastContradiction + 1)
        if (run.size < 2 || run.first().elapsedMs > from || run.last().elapsedMs < to - 20_000L) return false
        if (now - run.last().elapsedMs > 20_000L) return false
        if (run.last().elapsedMs - run.first().elapsedMs < 30_000L) return false
        if (run.none { it.elapsedMs - run.first().elapsedMs >= 20_000L }) return false
        return run.zipWithNext().none { (a,b) -> b.elapsedMs - a.elapsedMs > 30_000L || b.elapsedMs == a.elapsedMs }
    }

    private fun departure(samples: List<ContextEvidence>, condition: ContextCondition, now: Long, activation: Long): Boolean {
        val places = placeSamples(samples, condition).filter { it.elapsedMs >= activation }
        val insideEnd = places.indexOfLast { it.placeSide == PlaceSide.INSIDE }
        if (insideEnd < 1) return false
        val inside = stable(places.take(insideEnd + 1), PlaceSide.INSIDE, places[insideEnd].elapsedMs) ?: return false
        val later = places.drop(insideEnd + 1)
        val firstOutside = later.firstOrNull { it.placeSide == PlaceSide.OUTSIDE } ?: return false
        val exit = stable(later, PlaceSide.OUTSIDE, now) ?: return false
        if (exit.second - firstOutside.elapsedMs < 60_000L || now - firstOutside.elapsedMs > 600_000L) return false
        if (later.any { it.placeSide == PlaceSide.INSIDE }) return false
        val material = later.filter { it.placeSide == PlaceSide.OUTSIDE && (it.distanceBeyondOuterMeters ?: 0f) >= 500f && (it.displacementFromInsideMeters ?: 0f) >= 500f }
        if (material.size < 2 || material.last().elapsedMs - material.first().elapsedMs < 30_000L || now - material.last().elapsedMs > 20_000L) return false
        if (condition.roadExitId != null) {
            val roadCondition=condition.copy(placeId=condition.roadExitId,placeRevision=condition.roadExitRevision)
            val road=placeSamples(samples,roadCondition).filter { it.elapsedMs >= firstOutside.elapsedMs && it.elapsedMs <= material.last().elapsedMs }
            val roadEnd=road.lastOrNull { it.placeSide==PlaceSide.INSIDE }?.elapsedMs ?: return false
            if(stable(road.filter{it.elapsedMs<=roadEnd},PlaceSide.INSIDE,roadEnd)==null)return false
        }
        if (samples.any { it.kind == EvidenceKind.ACTIVITY && it.activity == ContextActivity.WALKING && it.elapsedMs >= firstOutside.elapsedMs }) return false
        return sustained(samples, ContextActivity.IN_VEHICLE, now, firstOutside.elapsedMs) != null && inside.second < firstOutside.elapsedMs
    }
}
