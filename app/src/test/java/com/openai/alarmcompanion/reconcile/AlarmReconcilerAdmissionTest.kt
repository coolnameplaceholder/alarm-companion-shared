package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmRecord
import com.openai.alarmcompanion.core.Clock
import com.openai.alarmcompanion.core.DeviceMutationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmReconcilerAdmissionTest {
    @Test fun conditionalReportWaitsForReceiptWhileOrdinaryReportUploads() {
        val conditional = report("conditional", "receipt-ack")
        val ordinary = report("ordinary", "ordinary-ack")
        val outbox = MemoryOutbox().apply { enqueueIfAbsent(conditional); enqueueIfAbsent(ordinary) }
        val uploaded = mutableListOf<String>()
        val transport = object : BridgeTransport {
            override fun fetchDesired(): List<DesiredAlarmSnapshot> = emptyList()
            override fun uploadReport(report: DeviceReportEnvelope) {
                if (report.alarmId == conditional.alarmId && !receiptReady) {
                    throw BridgeTransportException("unknown_alarm", "Receipt has not reached the Worker")
                }
                uploaded += report.acknowledgementId
            }
        }
        val reconciler = AlarmReconciler(
            transport = transport,
            local = EmptyLocalGateway,
            outbox = outbox,
            clock = object : Clock { override fun nowEpochMs() = 10_000L },
            reportAdmission = { it.alarmId != conditional.alarmId || receiptReady }
        )

        val first = reconciler.reconcileOnce()
        assertEquals(1, first.reportsDelivered)
        assertEquals(listOf(ordinary.acknowledgementId), uploaded)
        assertEquals(0, outbox.attempts(conditional.acknowledgementId))
        assertEquals(1, outbox.attempts(ordinary.acknowledgementId))
        assertTrue(outbox.pending().any { it.report.acknowledgementId == conditional.acknowledgementId && it.retryable })
        assertFalse(outbox.pending().any { it.report.acknowledgementId == ordinary.acknowledgementId })

        receiptReady = true
        val second = reconciler.reconcileOnce()
        assertEquals(1, second.reportsDelivered)
        assertEquals(listOf(ordinary.acknowledgementId, conditional.acknowledgementId), uploaded)
        assertEquals(1, outbox.attempts(conditional.acknowledgementId))
        assertTrue(outbox.pending().isEmpty())
    }

    @Test fun unknownAdmissionRetainsReportsAndStillFetchesDesired() {
        val pending = report("unknown", "unavailable-ack")
        val outbox = MemoryOutbox().apply { enqueueIfAbsent(pending) }
        var fetched = 0
        val transport = object : BridgeTransport {
            override fun fetchDesired(): List<DesiredAlarmSnapshot> { fetched++; return emptyList() }
            override fun uploadReport(report: DeviceReportEnvelope) = error("must wait for admission")
        }
        val reconciler = AlarmReconciler(transport, EmptyLocalGateway, outbox,
            object : Clock { override fun nowEpochMs() = 10_000L },
            reportAdmission = { error("credential storage unavailable") })
        assertEquals(0, reconciler.reconcileOnce().reportsDelivered)
        assertEquals(1, fetched)
        assertEquals(0, outbox.attempts(pending.acknowledgementId))
        assertTrue(outbox.pending().single().retryable)
    }

    private var receiptReady = false

    private fun report(alarmId: String, id: String) = DeviceReportEnvelope(
        acknowledgementId = id, alarmId = alarmId, revision = 1,
        state = DeviceReportState.FIRED, observedAtEpochMs = 9_000L
    )

    private object EmptyLocalGateway : LocalAlarmGateway {
        override fun highestRevision(alarmId: String): Long? = null
        override fun currentRecord(alarmId: String): AlarmRecord? = null
        override fun hasEvent(alarmId: String, revision: Long, type: AlarmEventType) = false
        override fun schedule(desired: DesiredAlarmSnapshot): DeviceMutationResult = error("unexpected schedule")
        override fun cancel(desired: DesiredAlarmSnapshot): DeviceMutationResult = error("unexpected cancel")
    }

    private class MemoryOutbox : DeviceReportOutbox {
        private val rows = linkedMapOf<String, PendingDeviceReport>()
        override fun enqueueIfAbsent(report: DeviceReportEnvelope): PendingDeviceReport =
            rows.getOrPut(report.acknowledgementId) { PendingDeviceReport(report) }
        override fun pending(limit: Int): List<PendingDeviceReport> =
            rows.values.filter { it.deliveredAtEpochMs == null }.take(limit)
        override fun hasReport(alarmId: String, revision: Long, state: DeviceReportState) =
            rows.values.any { it.report.alarmId == alarmId && it.report.revision == revision && it.report.state == state }
        override fun markAttempt(acknowledgementId: String, atEpochMs: Long) {
            val row = rows.getValue(acknowledgementId)
            rows[acknowledgementId] = row.copy(attemptCount = row.attemptCount + 1, lastAttemptAtEpochMs = atEpochMs)
        }
        override fun markFailure(acknowledgementId: String, atEpochMs: Long, errorCode: String, errorDetail: String?, retryable: Boolean) {
            rows[acknowledgementId] = rows.getValue(acknowledgementId).copy(lastFailureCode = errorCode, lastFailureDetail = errorDetail, retryable = retryable)
        }
        override fun markDelivered(acknowledgementId: String, atEpochMs: Long) {
            rows[acknowledgementId] = rows.getValue(acknowledgementId).copy(deliveredAtEpochMs = atEpochMs)
        }
        fun attempts(id: String) = rows.getValue(id).attemptCount
    }
}
