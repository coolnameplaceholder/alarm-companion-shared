package com.openai.alarmcompanion.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlarmModelsTest {
    private val now = 1_800_000_000_000L

    private fun command(
        kind: ScheduleEntityKind = ScheduleEntityKind.REMINDER,
        durationMinutes: Int = 0,
        priorityLevel: Int = 1,
        mode: AlarmMode = AlarmMode.URGENT
    ) = ScheduleAlarmCommand(
        alarmId = "model-test",
        revision = 1,
        fireAtEpochMs = now + 60_000,
        displayTimezone = "America/New_York",
        label = "Model test",
        mode = mode,
        serverCommandId = "model-test-1",
        entityKind = kind,
        durationMinutes = durationMinutes,
        priorityLevel = priorityLevel
    )

    @Test fun reminderRejectsDurationWhileEventRequiresAndPreservesIt() {
        assertEquals("reminder_has_duration", command(durationMinutes = 15).validate(now))
        assertEquals("event_requires_duration", command(ScheduleEntityKind.EVENT, 0).validate(now))
        assertNull(command(ScheduleEntityKind.EVENT, 60).validate(now))
        assertEquals(60, command(ScheduleEntityKind.EVENT, 60).durationMinutes)
    }

    @Test fun priorityIsBoundedAndIndependentFromLegacyLoudDelivery() {
        assertEquals("invalid_priority", command(priorityLevel = 3).validate(now))
        assertEquals("invalid_priority", command(priorityLevel = 0).validate(now))
        val legacyLoud = command(priorityLevel = 1, mode = AlarmMode.URGENT)
        assertNull(legacyLoud.validate(now))
        assertEquals("Loud", legacyLoud.mode.userPolicyName)
        assertEquals(1, legacyLoud.priorityLevel)
    }
}
