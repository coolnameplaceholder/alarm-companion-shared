package com.openai.alarmcompanion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MonthLayoutPolicyTest {
    @Test fun `short windows reserve dates and overflow instead of overlapping rows`() {
        assertEquals(0,MonthLayoutPolicy.visibleItems(40f,1f))
        assertEquals(0,MonthLayoutPolicy.visibleItems(70f,1f))
        assertEquals(1,MonthLayoutPolicy.visibleItems(90f,1f))
        for(height in 62..240){
            val rows=MonthLayoutPolicy.visibleItems(height.toFloat(),1f)
            assertTrue(rows*ProductDesign.MONTH_ITEM_HEIGHT_DP+62<=height)
        }
    }
    @Test fun `density does not change capacity and larger cells expose more schedule`() {
        assertEquals(MonthLayoutPolicy.visibleItems(110f,1f),MonthLayoutPolicy.visibleItems(330f,3f))
        assertTrue(MonthLayoutPolicy.visibleItems(180f,1f)>MonthLayoutPolicy.visibleItems(90f,1f))
        assertEquals(6,MonthLayoutPolicy.visibleItems(500f,1f))
    }
    @Test fun `week range context names the visible days across year boundary`() {
        val sunday=LocalDate.of(2026,12,27)
        assertEquals("Sun–Tue",WeekLayoutPolicy.visibleRangeLabel(sunday,0,3))
        assertEquals("Thu–Sat",WeekLayoutPolicy.visibleRangeLabel(sunday,4,3))
    }
}
