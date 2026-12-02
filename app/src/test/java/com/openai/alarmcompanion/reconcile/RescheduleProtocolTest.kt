package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmMode
import org.junit.Assert.assertEquals
import org.junit.Test

class RescheduleProtocolTest {
    @Test fun strictCanonicalResponseParsesOneDesiredRevision() {
        val parsed = HttpUrlConnectionBridgeTransport.parseRescheduleResponse("""
            {"version":"1","duplicate":false,"desired":[{
              "alarm_id":"00000000-0000-0000-0000-000000000001","revision":2,
              "fire_at":"2026-11-01T14:00:00Z","fire_at_epoch_ms":1793541600000,
              "display_timezone":"America/New_York","label":"Moved","mode":"silent",
              "created_at":"2026-10-01T00:00:00Z","updated_at":"2026-10-02T00:00:00Z",
              "canceled":false,"canceled_at":null,"metadata":{"series_id":""}
            }]}
        """.trimIndent())
        assertEquals(2, parsed.revision)
        assertEquals(AlarmMode.SILENT, parsed.mode)
        assertEquals("Moved", parsed.label)
    }

    @Test(expected = BridgeTransportException::class)
    fun responseWithMultipleDesiredRowsIsRejected() {
        HttpUrlConnectionBridgeTransport.parseRescheduleResponse("""{"version":"1","duplicate":false,"desired":[]}""")
    }
}
