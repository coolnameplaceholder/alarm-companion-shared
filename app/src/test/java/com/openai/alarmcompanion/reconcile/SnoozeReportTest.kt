package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmEvent
import com.openai.alarmcompanion.core.AlarmEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnoozeReportTest {
    @Test fun persistedSnoozeEventProducesSnoozeStatusAndCount() {
        val event = AlarmEvent(42, "alarm-id", 3, AlarmEventType.SNOOZED, 1_000,
            "minutes=10; fire_at_epoch_ms=601000; snooze_count=2")
        val mapped = event.toDeviceLifecycle()!!
        assertEquals(DeviceReportState.SNOOZED, mapped.state)
        assertEquals(601000L, mapped.snoozedUntilEpochMs)
        assertEquals(2, mapped.snoozeCount)
        val payload = HttpUrlConnectionBridgeTransport.encodeReport(DeviceReportEnvelope(
            "ack", "alarm-id", 3, mapped.state, 1_000,
            sourceEventSequence = event.sequence,
            snoozedUntilEpochMs = mapped.snoozedUntilEpochMs,
            snoozeCount = mapped.snoozeCount
        ))
        assertTrue(payload.contains("\"state\":\"snoozed\""))
        assertTrue(payload.contains("\"snoozed_until\":\"1970-01-01T00:10:01Z\""))
        assertTrue(payload.contains("\"snooze_count\":2"))
    }

    @Test fun malformedLegacySnoozeDoesNotUploadFalseState() {
        val event = AlarmEvent(43, "alarm-id", 3, AlarmEventType.SNOOZED, 1_000,
            "minutes=10; fire_at_epoch_ms=601000")
        assertNull(event.toDeviceLifecycle())
    }
}
