package com.openai.alarmcompanion.core

import org.junit.Assert.assertEquals
import org.junit.Test

class PriorityCompatibilityTest {
    @Test fun legacyThreeLevelScaleMapsUpperLevelsToHigh() {
        assertEquals(1,PriorityCompatibility.fromRemote(0,null))
        assertEquals(1,PriorityCompatibility.fromRemote(1,null))
        assertEquals(2,PriorityCompatibility.fromRemote(2,null))
        assertEquals(2,PriorityCompatibility.fromRemote(3,null))
    }

    @Test fun markedTwoLevelPayloadUsesNormalAndHighDirectly() {
        assertEquals(1,PriorityCompatibility.fromRemote(1,PriorityCompatibility.MODEL))
        assertEquals(2,PriorityCompatibility.fromRemote(2,PriorityCompatibility.MODEL))
    }

    @Test fun highUsesLegacySafeWireValueDuringRollingUpgrade() {
        assertEquals(1,PriorityCompatibility.toWire(1))
        assertEquals(3,PriorityCompatibility.toWire(2))
    }
}
