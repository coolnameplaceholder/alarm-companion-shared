package com.openai.alarmcompanion.ui

import org.junit.Assert.*
import org.junit.Test

class CreationFieldPolicyTest {
    @Test fun eventDefaultsToCalendarOnlyWhileReminderDefaultsToVibration(){
        assertEquals(com.openai.alarmcompanion.core.AlarmMode.NONE,CreationFieldPolicy.defaultMode(CreationKind.EVENT))
        assertEquals(com.openai.alarmcompanion.core.AlarmMode.VIBRATE,CreationFieldPolicy.defaultMode(CreationKind.REMINDER))
        assertEquals(com.openai.alarmcompanion.core.AlarmMode.VIBRATE,CreationFieldPolicy.defaultMode(CreationKind.EVENT_AND_REMINDER))
    }
    @Test fun reminderHasNoDurationOrAllPurposeEventAlert(){
        assertFalse(CreationFieldPolicy.showsDuration(CreationKind.REMINDER));assertEquals(0,CreationFieldPolicy.normalizedDuration(CreationKind.REMINDER,60))
        assertTrue(CreationFieldPolicy.showsDuration(CreationKind.EVENT));assertTrue(CreationFieldPolicy.showsAlertDelivery(CreationKind.EVENT));assertTrue(CreationFieldPolicy.showsAlertDelivery(CreationKind.REMINDER))
    }
}
