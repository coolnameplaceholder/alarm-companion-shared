package com.openai.alarmcompanion.reconcile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceHealthDiagnosticsProtocolTest {
    @Test fun healthPayloadCarriesOnlyBoundedStructuredCalendarDiagnostics() {
        val payload = HttpUrlConnectionBridgeTransport.encodeHealth(
            DeviceHealthEnvelope(
                healthReportId = "00000000-0000-0000-0000-000000000001",
                observedAtEpochMs = 1_000,
                exactAlarmCapable = true,
                notificationsEnabled = true,
                fullScreenIntentAllowed = true,
                ignoringBatteryOptimizations = true,
                powerSaveMode = false,
                deviceIdleMode = false,
                batteryPercent = 50,
                charging = true,
                bridgeConfigured = true,
                pushTokenPresent = true,
                pushTokenRegistrationPending = false,
                pendingReportCount = 0,
                permanentReportFailureCount = 0,
                oldestPendingReportAtEpochMs = null,
                calendarDiagnostics = listOf(
                    DeviceDiagnosticSample("RANGE_REFRESH", "FAILED", 3, 125, 2_000)
                )
            )
        )

        assertTrue(payload.contains("\"calendar_diagnostics\""))
        assertTrue(payload.contains("\"event\":\"RANGE_REFRESH\""))
        assertTrue(payload.contains("\"result\":\"FAILED\""))
        assertTrue(payload.contains("\"count\":3"))
        assertTrue(payload.contains("\"elapsed_ms\":125"))
        assertFalse(payload.contains("label"))
        assertFalse(payload.contains("notes"))
        assertFalse(payload.contains("alarm_id"))
    }
}
