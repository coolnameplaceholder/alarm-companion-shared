package com.openai.alarmcompanion.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class WeekLayoutPolicyTest {
    @Test fun `narrow intermediate and wide expose readable day counts`() {
        assertEquals(3,WeekLayoutPolicy.visibleDays(360f))
        assertEquals(4,WeekLayoutPolicy.visibleDays(500f))
        assertEquals(7,WeekLayoutPolicy.visibleDays(600f))
        assertEquals(7,WeekLayoutPolicy.visibleDays(805f))
    }

    @Test fun `zoom is bounded and snap becomes finer only at high density`() {
        assertEquals(36f,WeekLayoutPolicy.clampZoom(12f))
        assertEquals(80f,WeekLayoutPolicy.clampZoom(80f))
        assertEquals(240f,WeekLayoutPolicy.clampZoom(240f))
        assertEquals(360f,WeekLayoutPolicy.clampZoom(360f))
        assertEquals(480f,WeekLayoutPolicy.clampZoom(900f))
        assertEquals(165,WeekLayoutPolicy.snapMinutes(167,160f))
        assertEquals(170,WeekLayoutPolicy.snapMinutes(168,240f))
    }
}
