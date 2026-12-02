package com.openai.alarmcompanion.core.context

import org.junit.Assert.*
import org.junit.Test

class WalkingStartTest {
    private fun step(t: Long) = ContextEvidence(EvidenceKind.STEP, "android_step_detector", 1, "boot", t, t, t, "hash", "stage")
    private fun raw(t: Long, activity: ContextActivity = ContextActivity.WALKING, confidence: Int = 90) =
        step(t).copy(kind = EvidenceKind.ACTIVITY, source = "raw", activity = activity, confidence = confidence)
    private val steps = listOf(step(0), step(700), step(1400))

    @Test fun oneRecognizedWalkingObservationOrGenuineEnterNeedsNoDuration() {
        assertTrue(WalkingStart.assess(listOf(raw(100)), 100).qualified)
        assertTrue(WalkingStart.assess(listOf(raw(100).copy(kind = EvidenceKind.TRANSITION, source = "gms_transition", detail = "enter", confidence = 0)), 100).qualified)
        assertFalse(WalkingStart.assess(listOf(raw(100).copy(kind = EvidenceKind.TRANSITION, detail = "exit")), 100).qualified)
    }
    @Test fun threeRealStepsQualifyWithinSecondsWithoutManufacturingWalkingConfidence() {
        val progress = WalkingStart.assess(steps, 1400)
        assertTrue(progress.qualified); assertEquals(3, progress.steps); assertEquals(0, progress.seconds)
        assertFalse(WalkingEpisode.assess(steps, 1400).qualified)
    }
    @Test fun delayedBatchDuplicatesAndOutOfOrderAreReplayable() {
        val expected = WalkingStart.assess(steps, 70_000)
        assertTrue(expected.qualified)
        assertEquals(expected, WalkingStart.assess(steps.reversed() + steps, 70_000))
        assertFalse(WalkingStart.assess(steps, 91_401).qualified)
    }
    @Test fun stationaryUnknownAndWeakWalkingAreNotEvidenceOfWalking() {
        listOf(ContextActivity.UNKNOWN, ContextActivity.STILL, ContextActivity.ON_FOOT).forEach {
            assertFalse(WalkingStart.assess(listOf(raw(0, it, 100)), 0).qualified)
        }
        assertFalse(WalkingStart.assess(listOf(raw(0, confidence = 10)), 0).qualified)
    }
    @Test fun shortIncidentalSparseAndSyntheticStepsDoNotQualify() {
        assertEquals("steps_more", WalkingStart.assess(steps.take(2), 1400).reason)
        assertFalse(WalkingStart.assess(listOf(step(0), step(200), step(400)), 400).qualified)
        assertFalse(WalkingStart.assess(listOf(step(0), step(5000), step(10_001)), 10_001).qualified)
        assertFalse(WalkingStart.assess(steps.map { it.copy(source = "step_counter_delta") }, 1400).qualified)
        assertFalse(WalkingStart.assess(listOf(step(0), step(0), step(0)), 0).qualified)
    }
    @Test fun normalClassificationNoiseCannotEraseRealDetectorEvents() {
        assertTrue(WalkingStart.assess(steps + raw(500, ContextActivity.STILL, 100) + raw(1200, ContextActivity.UNKNOWN, 40), 1400).qualified)
    }
    @Test fun confidentRunningAndVehicleVetoStepsButExpire() {
        listOf(ContextActivity.RUNNING, ContextActivity.IN_VEHICLE).forEach {
            assertEquals("negative_evidence", WalkingStart.assess(steps + raw(1300, it), 1400).reason)
            assertFalse(WalkingStart.assess(steps + raw(1300, it), 22_000).qualified)
            assertTrue(WalkingStart.assess(steps + raw(1300, it) + listOf(step(22_000),step(22_700),step(23_400)), 23_400).qualified)
        }
    }
    @Test fun sameTimeConflictingRawObservationsNeverAddPositiveCredit() {
        val events = listOf(raw(100), raw(100, ContextActivity.STILL))
        assertFalse(WalkingStart.assess(events, 100).qualified)
        assertEquals(WalkingStart.assess(events, 100), WalkingStart.assess(events.reversed(), 100))
    }
}
