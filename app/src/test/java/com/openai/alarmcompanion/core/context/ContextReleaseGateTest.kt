package com.openai.alarmcompanion.core.context

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.time.LocalTime

@RunWith(RobolectricTestRunner::class)
class ContextReleaseGateTest {
    private fun plan(stages: List<ContextStage>) = ContextPlan("plan", 1, "hash", "grant", "device", "Walk", null, "UTC", "high", stages)
    private val walking = ContextStage("walk", 0, ContextWindows.Always(), ContextCondition(ContextKind.SUSTAINED_ACTIVITY))
    private val raw = """{"stages":[{"condition":{"kind":"sustained_activity","activity":"WALKING"},"windows":{"kind":"always"}}]}"""
    @Test fun walkingReleaseAllowsOnlyTheSingleAnyTimeWalkingShape() {
        val gate = ContextReleaseGate(false, true)
        assertTrue(gate.enabled()); assertTrue(gate.allows(plan(listOf(walking)))); assertTrue(gate.allowsDefinition(raw))
        val timed = walking.copy(windows = ContextWindows.Once(LocalDate.of(2026, 10, 11), LocalTime.NOON, LocalTime.of(13, 0)))
        val place = walking.copy(condition = ContextCondition(ContextKind.PLACE_ENTER, "place", 1))
        val compound = walking.copy(condition = ContextCondition(ContextKind.PLACE_AND_WALKING, "place", 1))
        assertFalse(gate.allows(plan(listOf(timed)))); assertFalse(gate.allows(plan(listOf(place)))); assertFalse(gate.allows(plan(listOf(compound))))
        assertFalse(gate.allows(plan(listOf(timed, walking.copy(id = "fallback", ordinal = 1)))))
        assertFalse(gate.allowsDefinition(raw.replace("WALKING", "IN_VEHICLE")))
        assertFalse(gate.allowsDefinition(raw.replace("always", "once")))
        assertFalse(gate.allowsDefinition(raw.replace("sustained_activity", "place_and_walking")))
        assertFalse(gate.allowsDefinition("{}")); assertFalse(gate.allowsDefinition("invalid"))
    }
    @Test fun closedGateAndFullGatePreserveTheirExistingContracts() {
        assertFalse(ContextReleaseGate(false, false).enabled())
        assertFalse(ContextReleaseGate(false, false).allows(plan(listOf(walking))))
        assertFalse(ContextReleaseGate(false, false).allowsDefinition(raw))
        val other = plan(listOf(walking.copy(condition = ContextCondition(ContextKind.PLACE_ENTER, "place", 1))))
        assertTrue(ContextReleaseGate(true, false).allows(other))
    }
    @Test fun placeReleaseIsLimitedToApprovedSingleCrossings() {
        val id="11111111-1111-4111-8111-111111111111"
        val gate=ContextReleaseGate(false,true,setOf(id))
        for(kind in listOf(ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT)) {
            val p=plan(listOf(walking.copy(condition=ContextCondition(kind,id,1))))
            val d="""{"stages":[{"windows":{"kind":"always"},"condition":{"kind":"${kind.name.lowercase()}","place":"$id"}}]}"""
            assertTrue(gate.allows(p));assertTrue(gate.allowsDefinition(d))
            assertFalse(gate.allows(p.copy(stages=listOf(p.stages.single().copy(condition=p.stages.single().condition.copy(allowAlreadyInside=true))))))
            assertFalse(gate.allowsDefinition(d.replace("\"place\"", "\"allow_already_inside\":true,\"place\"")))
            assertFalse(gate.allowsDefinition(d.replace(id,"22222222-2222-4222-8222-222222222222")))
            assertTrue(gate.allowsDefinition(d.replace("always","recurring")))
            assertTrue(gate.allowsDefinition(d.replace("always","once")))
        }
        assertTrue(gate.allowsDefinition(raw))
        assertFalse(ContextReleaseGate(false,false).placeEnabled)
        assertEquals(setOf(id),ContextReleaseGate.parsePlaceIds(id))
        for(bad in listOf("", "$id,", "$id,not-an-id", "the house"))assertTrue(ContextReleaseGate.parsePlaceIds(bad).isEmpty())
    }

}
