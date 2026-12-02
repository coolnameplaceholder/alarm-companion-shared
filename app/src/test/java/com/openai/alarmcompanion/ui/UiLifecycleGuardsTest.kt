package com.openai.alarmcompanion.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiLifecycleGuardsTest {
    @Test fun activeActivityMayScheduleRefresh(){
        assertTrue(UiLifecycleGuards.canScheduleRefresh(false,false,false,false))
    }

    @Test fun destroyedOrShuttingDownActivityRejectsLateRefresh(){
        assertFalse(UiLifecycleGuards.canScheduleRefresh(true,false,false,false))
        assertFalse(UiLifecycleGuards.canScheduleRefresh(false,true,false,false))
        assertFalse(UiLifecycleGuards.canScheduleRefresh(false,false,true,false))
        assertFalse(UiLifecycleGuards.canScheduleRefresh(false,false,false,true))
    }
}
