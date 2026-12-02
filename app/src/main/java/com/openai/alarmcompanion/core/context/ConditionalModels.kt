package com.openai.alarmcompanion.core.context

import com.openai.alarmcompanion.core.DailyCycleAlarm
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

enum class ContextKind { WALKING_START, SUSTAINED_ACTIVITY, PLACE_ENTER, PLACE_EXIT, PLACE_AND_WALKING, PROPERTY_DEPARTURE_VEHICLE }
enum class ContextState { ARMING, WAIT_WINDOW, ELIGIBLE, UNAVAILABLE, COMMITTED, EXHAUSTED, CANCELED }
enum class ContextActivity { WALKING, ON_FOOT, STILL, RUNNING, IN_VEHICLE, UNKNOWN }
enum class PlaceSide { INSIDE, OUTSIDE, UNKNOWN }
enum class EvidenceKind { ACTIVITY, TRANSITION, STEP, PLACE, GAP }

internal const val PLACE_OBSERVATION_POLICY_VERSION = 1
internal const val PLACE_ORIGIN_MAX_AGE_MS = 86_400_000L

internal val ContextKind.crossingDestination: PlaceSide?
    get() = when (this) {
        ContextKind.PLACE_ENTER -> PlaceSide.INSIDE
        ContextKind.PLACE_EXIT -> PlaceSide.OUTSIDE
        else -> null
    }

data class ContextCondition(
    val kind: ContextKind,
    val placeId: String? = null,
    val placeRevision: Long? = null,
    val allowAlreadyInside: Boolean = false,
    val roadExitId: String? = null,
    val roadExitRevision: Long? = null
)

data class ContextStage(val id: String, val ordinal: Int, val windows: ContextWindows, val condition: ContextCondition)

data class ContextDailyCycle(
    val alarm: DailyCycleAlarm,
    val windowStartEpochMs: Long,
    val alarmId: String,
    val alarmRevision: Long
)

data class ContextPlan(
    val id: String,
    val desiredRevision: Long,
    val definitionHash: String,
    val grantId: String,
    val deviceId: String,
    val label: String,
    val notes: String?,
    val timezone: String,
    val delivery: String,
    val stages: List<ContextStage>,
    val canceled: Boolean = false,
    val noteTitle: String? = null,
    val notesPreview: String = "body",
    val dailyCycle: ContextDailyCycle? = null
) {
    init {
        require(stages.size in 1..8 && stages.map { it.id }.distinct().size == stages.size)
        require(stages.map { it.ordinal } == stages.indices.toList())
        require(stages.dropLast(1).none { it.windows.isUnbounded })
        require(label.isNotBlank() && label.length <= 200)
        require(delivery in setOf("high", "low", "no_urgency", "calendar_only"))
    }
}

data class ContextEvidence(
    val kind: EvidenceKind,
    val source: String,
    val generation: Long,
    val bootId: String,
    val elapsedMs: Long,
    val receivedElapsedMs: Long,
    val atEpochMs: Long,
    val definitionHash: String,
    val stageId: String,
    val placeId: String? = null,
    val placeRevision: Long? = null,
    val placeSide: PlaceSide? = null,
    val activity: ContextActivity? = null,
    val confidence: Int = 0,
    val accuracyMeters: Float? = null,
    val distanceBeyondOuterMeters: Float? = null,
    val displacementFromInsideMeters: Float? = null,
    val detail: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null
) {
    val key: String get() = "$kind|$source|$generation|$bootId|$definitionHash|$stageId|$elapsedMs|$placeId|${if(kind==EvidenceKind.TRANSITION) detail else ""}"
}

data class ContextCursor(
    val stageOrdinal: Int = 0,
    val closedOccurrenceIds: Set<String> = emptySet(),
    val activationEpochMs: Long,
    val activationElapsedMs: Long,
    val generation: Long,
    val bootId: String,
    val state: ContextState = ContextState.ARMING,
    val gapReason: String? = null,
    val consumed: Boolean = false,
    val activeOccurrenceId: String? = null,
    val placeOrigin: ContextPlaceOrigin? = null,
    val placePolicyVersion: Int = PLACE_OBSERVATION_POLICY_VERSION,
    val activeOccurrenceEndsAtMs: Long? = null
) {
    fun hasFreshPlaceOrigin(nowElapsedMs: Long): Boolean =
        state == ContextState.ELIGIBLE && !consumed && placeOrigin?.let {
            it.occurrenceId == activeOccurrenceId && it.generation == generation && it.bootId == bootId &&
                nowElapsedMs - it.lastElapsedMs in 0..PLACE_ORIGIN_MAX_AGE_MS
        } == true
}

/** A confirmed origin carries no coordinates and does not qualify a destination fix by itself. */
data class ContextPlaceOrigin(
    val definitionHash: String,
    val desiredRevision: Long,
    val stageId: String,
    val occurrenceId: String,
    val generation: Long,
    val bootId: String,
    val firstElapsedMs: Long,
    val lastElapsedMs: Long
)

data class ContextQualification(
    val planId: String,
    val stageId: String,
    val occurrenceId: String,
    val qualifiedAtEpochMs: Long,
    val summary: String
)

data class ContextPlaceProgress(
    val reason: String,
    val seconds: Int = 0,
    val goodSamples: Int = 0,
    val lastElapsedMs: Long? = null
)

data class ContextReduction(
    val cursor: ContextCursor,
    val qualification: ContextQualification?,
    val nextWakeEpochMs: Long?,
    val evidence: List<ContextEvidence>,
    val walking: WalkingProgress? = null,
    val place: ContextPlaceProgress? = null
)

/** Fixed namespace; the same plan ID always maps to the same existing alarm ID. */
object ContextIdentity {
    private val namespace = UUID.fromString("3c32cbe6-79b3-50d0-856d-8d233628f600")
    fun activationId(planId: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(ByteBuffer.allocate(16).putLong(namespace.mostSignificantBits).putLong(namespace.leastSignificantBits).array())
        val bytes = md.digest(planId.toByteArray(Charsets.UTF_8)).copyOf(16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x50).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        val buffer = ByteBuffer.wrap(bytes)
        return UUID(buffer.long, buffer.long).toString()
    }
}

interface ContextOutputGate {
    fun enabled(): Boolean
    fun allows(plan: ContextPlan): Boolean = enabled()
}
object DisabledContextOutputGate : ContextOutputGate { override fun enabled() = false }
