package com.openai.alarmcompanion.core.context

import java.time.ZoneId
import kotlin.math.abs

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
            val live = occurrences.firstOrNull { it.id !in cursor.closedOccurrenceIds && !it.skipped && nowEpochMs >= maxOf(it.startsAtMs, cursor.activationEpochMs) && nowEpochMs < it.endsAtMs }
            if (live != null) {
                occurrence = live
                nextWake = live.endsAtMs
                cursor = cursor.copy(stageOrdinal = ordinal, state = ContextState.ELIGIBLE)
                break
            }
            val newlyClosed = occurrences.filter { it.id !in cursor.closedOccurrenceIds && (nowEpochMs >= it.endsAtMs) }
            if (newlyClosed.isNotEmpty()) cursor = cursor.copy(closedOccurrenceIds = cursor.closedOccurrenceIds + newlyClosed.map { it.id })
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
                cursor = cursor.copy(stageOrdinal = ordinal, state = ContextState.WAIT_WINDOW)
                break
            }
            ordinal++
            cursor = cursor.copy(stageOrdinal = ordinal, closedOccurrenceIds = emptySet(), activationEpochMs = nowEpochMs, activationElapsedMs = nowElapsedMs, state = ContextState.ARMING)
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
        val qualifies = when (stage.condition.kind) {
            ContextKind.WALKING_START -> walking.qualified
            ContextKind.SUSTAINED_ACTIVITY -> sustained(candidate, ContextActivity.WALKING, nowElapsedMs) != null
            ContextKind.PLACE_ENTER -> enter(candidate, stage.condition, nowElapsedMs, cursor.activationElapsedMs)
            ContextKind.PLACE_EXIT -> exit(candidate, stage.condition, nowElapsedMs, cursor.activationElapsedMs)
            ContextKind.PLACE_AND_WALKING -> {
                val walk = sustained(candidate, ContextActivity.WALKING, nowElapsedMs)
                walk != null && insideDuring(candidate, stage.condition, walk.second - 30_000L, walk.second, nowElapsedMs)
            }
            ContextKind.PROPERTY_DEPARTURE_VEHICLE -> departure(candidate, stage.condition, nowElapsedMs, cursor.activationElapsedMs)
        }
        val result = if (qualifies && nowEpochMs < active.endsAtMs) ContextQualification(plan.id, stage.id, active.id, nowEpochMs, stage.condition.kind.name.lowercase()) else null
        return ContextReduction(cursor.copy(gapReason = null), result, nextWake, samples, walking)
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

    private fun enter(samples: List<ContextEvidence>, condition: ContextCondition, now: Long, activation: Long): Boolean {
        val places = placeSamples(samples, condition).filter { it.elapsedMs >= activation }
        val inside = stable(places, PlaceSide.INSIDE, now) ?: return false
        if (condition.allowAlreadyInside) return true
        val prior = places.filter { it.elapsedMs < inside.first }
        return originBaseline(prior, PlaceSide.OUTSIDE)
    }

    /** The uncertainty band between two stable sides is expected, not a new
     * origin. UNKNOWN still interrupts either dwell, but does not erase a
     * completed origin dwell while the user traverses the boundary. */
    private fun originBaseline(samples:List<ContextEvidence>, side:PlaceSide):Boolean {
        val end=samples.indexOfLast { it.placeSide==side }
        return end>=0 && stable(samples.take(end+1),side,samples[end].elapsedMs)!=null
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

    /** Departure is a confirmed boundary crossing, regardless of transport mode.
     * Starting outside, noisy/unknown fixes and geofence callbacks alone cannot qualify. */
    private fun exit(samples: List<ContextEvidence>, condition: ContextCondition, now: Long, activation: Long): Boolean {
        val places = placeSamples(samples, condition).filter { it.elapsedMs >= activation }
        // Shorter departure confirmation; origin baseline, arrival and vehicle
        // rules retain their existing dwell, accuracy and freshness safeguards.
        val outside = stable(places, PlaceSide.OUTSIDE, now, dwellMs = 15_000L) ?: return false
        val prior = places.filter { it.elapsedMs < outside.first }
        return originBaseline(prior, PlaceSide.INSIDE)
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
