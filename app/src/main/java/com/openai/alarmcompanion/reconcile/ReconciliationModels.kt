package com.openai.alarmcompanion.reconcile

import com.openai.alarmcompanion.core.AlarmEvent
import com.openai.alarmcompanion.core.AlarmEventType
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ReadinessSnapshot
import java.util.UUID

enum class DeviceReportState {
    RECEIVED_BY_DEVICE,
    ARMED,
    SNOOZED,
    CANCELLED,
    FIRED,
    SOUND_STARTED,
    VIBRATION_STARTED,
    DISMISSED,
    FAILED
}

data class DesiredAlarmSnapshot(
    val alarmId: String,
    val revision: Long,
    val fireAtEpochMs: Long,
    val displayTimezone: String,
    val label: String,
    val mode: AlarmMode,
    val canceled: Boolean,
    val metadata: Map<String, String> = emptyMap()
)

data class DeviceReportEnvelope(
    val acknowledgementId: String,
    val alarmId: String,
    val revision: Long,
    val state: DeviceReportState,
    val observedAtEpochMs: Long,
    val errorCode: String? = null,
    val errorDetail: String? = null,
    val sourceEventSequence: Long = 0,
    val snoozedUntilEpochMs: Long? = null,
    val snoozeCount: Int? = null
)

data class PendingDeviceReport(
    val report: DeviceReportEnvelope,
    val deliveredAtEpochMs: Long? = null,
    val attemptCount: Int = 0,
    val lastAttemptAtEpochMs: Long? = null,
    val lastFailureCode: String? = null,
    val lastFailureDetail: String? = null,
    val retryable: Boolean = true
)

data class DeviceReportOutboxStats(
    val pendingCount: Int,
    val permanentFailureCount: Int,
    val oldestPendingObservedAtEpochMs: Long?
)

interface DeviceReportOutbox {
    /** Returns the existing row when this alarm/revision/state was already journaled. */
    fun enqueueIfAbsent(report: DeviceReportEnvelope): PendingDeviceReport
    fun pending(limit: Int = 100): List<PendingDeviceReport>
    fun hasReport(alarmId: String, revision: Long, state: DeviceReportState): Boolean
    fun stats(): DeviceReportOutboxStats {
        val rows = pending(1000)
        return DeviceReportOutboxStats(
            pendingCount = rows.size,
            permanentFailureCount = rows.count { !it.retryable },
            oldestPendingObservedAtEpochMs = rows.minOfOrNull { it.report.observedAtEpochMs }
        )
    }
    fun markAttempt(acknowledgementId: String, atEpochMs: Long)
    fun markFailure(
        acknowledgementId: String,
        atEpochMs: Long,
        errorCode: String,
        errorDetail: String?,
        retryable: Boolean
    )
    fun markDelivered(acknowledgementId: String, atEpochMs: Long)
}

interface AcknowledgementIdSource {
    fun newId(): String
}

object UuidAcknowledgementIdSource : AcknowledgementIdSource {
    override fun newId(): String = UUID.randomUUID().toString()
}

/** Single journal path for local lifecycle evidence before bridge upload. */
class DeviceLifecycleJournal(
    private val outbox: DeviceReportOutbox,
    private val acknowledgementIds: AcknowledgementIdSource = UuidAcknowledgementIdSource
) {
    fun report(
        alarmId: String,
        revision: Long,
        state: DeviceReportState,
        observedAtEpochMs: Long,
        errorCode: String? = null,
        errorDetail: String? = null,
        sourceEventSequence: Long = 0,
        snoozedUntilEpochMs: Long? = null,
        snoozeCount: Int? = null
    ): PendingDeviceReport = outbox.enqueueIfAbsent(
        DeviceReportEnvelope(
            acknowledgementId = acknowledgementIds.newId(),
            alarmId = alarmId,
            revision = revision,
            state = state,
            observedAtEpochMs = observedAtEpochMs,
            errorCode = if (state == DeviceReportState.FAILED) errorCode ?: "local_alarm_failed" else null,
            errorDetail = if (state == DeviceReportState.FAILED) errorDetail else null,
            sourceEventSequence = sourceEventSequence,
            snoozedUntilEpochMs = snoozedUntilEpochMs,
            snoozeCount = snoozeCount
        )
    )

    fun reportEvent(event: AlarmEvent): Boolean {
        val mapped = event.toDeviceLifecycle() ?: return false
        report(
            alarmId = event.alarmId,
            revision = event.revision,
            state = mapped.state,
            observedAtEpochMs = event.atEpochMs,
            errorCode = mapped.errorCode,
            errorDetail = mapped.errorDetail,
            sourceEventSequence = event.sequence,
            snoozedUntilEpochMs = mapped.snoozedUntilEpochMs,
            snoozeCount = mapped.snoozeCount
        )
        return true
    }
}

data class MappedDeviceLifecycle(
    val state: DeviceReportState,
    val errorCode: String? = null,
    val errorDetail: String? = null,
    val snoozedUntilEpochMs: Long? = null,
    val snoozeCount: Int? = null
)

fun AlarmEvent.toDeviceLifecycle(): MappedDeviceLifecycle? = when (type) {
    AlarmEventType.PERSISTED,
    AlarmEventType.PERSISTED_RETRY -> MappedDeviceLifecycle(DeviceReportState.RECEIVED_BY_DEVICE)

    AlarmEventType.ARMED,
    AlarmEventType.REARMED_AFTER_BOOT,
    AlarmEventType.ARMED_INFERRED_FROM_FIRE -> MappedDeviceLifecycle(DeviceReportState.ARMED)

    AlarmEventType.CANCELED -> MappedDeviceLifecycle(DeviceReportState.CANCELLED)
    AlarmEventType.FIRED -> MappedDeviceLifecycle(DeviceReportState.FIRED)
    AlarmEventType.SOUND_STARTED -> MappedDeviceLifecycle(DeviceReportState.SOUND_STARTED)
    AlarmEventType.VIBRATION_STARTED -> MappedDeviceLifecycle(DeviceReportState.VIBRATION_STARTED)
    AlarmEventType.DISMISSED -> {
        val count = Regex("(?:^|; )snooze_count=(\\d+)(?:;|$)").find(detail.orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..1000 }
        MappedDeviceLifecycle(DeviceReportState.DISMISSED, snoozeCount = count)
    }
    AlarmEventType.SNOOZED -> {
        val until = Regex("(?:^|; )fire_at_epoch_ms=(\\d+)").find(detail.orEmpty())?.groupValues?.get(1)?.toLongOrNull()
        val count = Regex("(?:^|; )snooze_count=(\\d+)").find(detail.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        if (until != null && count != null && count > 0) MappedDeviceLifecycle(DeviceReportState.SNOOZED, snoozedUntilEpochMs = until, snoozeCount = count)
        else null
    }

    AlarmEventType.ERROR -> {
        val code = detail?.substringBefore(": ")?.takeIf { it.isNotBlank() } ?: "local_alarm_error"
        MappedDeviceLifecycle(DeviceReportState.FAILED, code, detail)
    }
    AlarmEventType.MISSED_DURING_DEVICE_OFFLINE -> MappedDeviceLifecycle(
        DeviceReportState.FAILED,
        "missed_during_device_unavailable",
        detail
    )

    AlarmEventType.STALE_FIRE_SUPPRESSED,
    AlarmEventType.OUTPUT_STARTED,
    AlarmEventType.SAFETY_TIMEOUT -> null
}

data class DeviceDiagnosticSample(
    val event: String,
    val result: String,
    val count: Int,
    val elapsedMs: Long,
    val observedAtEpochMs: Long
)

data class DeviceHealthEnvelope(
    val healthReportId: String,
    val observedAtEpochMs: Long,
    val exactAlarmCapable: Boolean,
    val notificationsEnabled: Boolean,
    val fullScreenIntentAllowed: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val powerSaveMode: Boolean,
    val deviceIdleMode: Boolean,
    val batteryPercent: Int?,
    val charging: Boolean?,
    val bridgeConfigured: Boolean,
    val pushTokenPresent: Boolean,
    val pushTokenRegistrationPending: Boolean,
    val pendingReportCount: Int,
    val permanentReportFailureCount: Int,
    val oldestPendingReportAtEpochMs: Long?,
    val scheduleContextLastLatencyMs: Long? = null,
    val scheduleContextFailureCount: Int = 0,
    val scheduleContextLastSuccessAtEpochMs: Long? = null,
    val appVersionName:String?=null,
    val appVersionCode:Long?=null,
    val appSourceCommit:String?=null,
    val calendarDiagnostics:List<DeviceDiagnosticSample> = emptyList(),
    val contextDiagnostics:List<String> = emptyList(),
    val contextDiagnosticsTotal:Int? = null,
    val contextOutputEnabled:Boolean? = null,
    val contextWalkingOutputEnabled:Boolean? = null,
    val contextFirstWalkingSupported:Boolean? = null,
    val contextPlaceCrossingSupported:Boolean? = null,
    val contextPlaceWindowsSupported:Boolean? = null,
    val contextPlaceOutputEnabled:Boolean? = null,
    val contextStepSensing:String? = null,
    val contextDailyArrivalFallbackSupported:Boolean? = null
)

interface DeviceHealthProvider {
    fun snapshot(): DeviceHealthEnvelope
}

class BasicDeviceHealthProvider(
    private val readiness: () -> ReadinessSnapshot,
    private val outbox: DeviceReportOutbox,
    private val bridgeConfigured: () -> Boolean,
    private val pushState: () -> Pair<Boolean, Boolean>,
    private val nowEpochMs: () -> Long,
    private val scheduleContextMetrics: () -> Triple<Long?, Int, Long?> = { Triple(null, 0, null) },
    private val appIdentity: () -> Triple<String?,Long?,String?> = { Triple(null,null,null) },
    private val diagnosticSamples: () -> List<DeviceDiagnosticSample> = { emptyList() },
    private val contextDiagnostics: () -> Pair<List<String>,Int>? = { null },
    private val reportId: () -> String = { UUID.randomUUID().toString() },
    private val contextOutputFlags: () -> Pair<Boolean,Boolean>? = { null },
    private val contextFirstWalkingSupported: () -> Boolean? = { null },
    private val contextPlaceCrossingSupported: () -> Boolean? = { null },
    private val contextPlaceWindowsSupported: () -> Boolean? = { null },
    private val contextPlaceOutputEnabled: () -> Boolean? = { null },
    private val contextStepSensing: () -> String? = { null },
    private val contextDailyArrivalFallbackSupported: () -> Boolean? = { null }
) : DeviceHealthProvider {
    override fun snapshot(): DeviceHealthEnvelope {
        val r = readiness()
        val stats = outbox.stats()
        val push = pushState()
        val schedule = scheduleContextMetrics()
        val app = appIdentity()
        val diagnostics = diagnosticSamples().take(50)
        val context = contextDiagnostics()
        val output = contextOutputFlags()
        return DeviceHealthEnvelope(
            healthReportId = reportId(),
            observedAtEpochMs = nowEpochMs(),
            exactAlarmCapable = r.exactAlarmCapable,
            notificationsEnabled = r.notificationsEnabled,
            fullScreenIntentAllowed = r.fullScreenIntentAllowed,
            ignoringBatteryOptimizations = r.ignoringBatteryOptimizations,
            powerSaveMode = r.powerSaveMode,
            deviceIdleMode = r.deviceIdleMode,
            batteryPercent = r.batteryPercent,
            charging = r.charging,
            bridgeConfigured = bridgeConfigured(),
            pushTokenPresent = push.first,
            pushTokenRegistrationPending = push.second,
            pendingReportCount = stats.pendingCount,
            permanentReportFailureCount = stats.permanentFailureCount,
            oldestPendingReportAtEpochMs = stats.oldestPendingObservedAtEpochMs,
            scheduleContextLastLatencyMs = schedule.first,
            scheduleContextFailureCount = schedule.second,
            scheduleContextLastSuccessAtEpochMs = schedule.third,
            appVersionName=app.first,
            appVersionCode=app.second,
            appSourceCommit=app.third,
            calendarDiagnostics=diagnostics,
            contextDiagnostics=context?.first?.take(20)?:emptyList(),
            contextDiagnosticsTotal=context?.second,
            contextOutputEnabled=output?.first,
            contextWalkingOutputEnabled=output?.second,
            contextFirstWalkingSupported=contextFirstWalkingSupported(),
            contextPlaceCrossingSupported=contextPlaceCrossingSupported(),
            contextPlaceWindowsSupported=contextPlaceWindowsSupported(),
            contextPlaceOutputEnabled=contextPlaceOutputEnabled(),
            contextStepSensing=contextStepSensing(),
            contextDailyArrivalFallbackSupported=contextDailyArrivalFallbackSupported()
        )
    }
}

data class DeviceBridgeConfig(
    val baseUrl: String,
    val keyId: String,
    val secret: ByteArray
) {
    init {
        require(keyId.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "invalid key ID" }
        require(secret.size >= 32) { "device credential must contain at least 256 bits" }
    }
}

interface DeviceBridgeConfigProvider {
    fun load(): DeviceBridgeConfig?
}

data class ReconcileSummary(
    val fetchedDesiredCount: Int,
    val appliedCount: Int,
    val staleDesiredCount: Int,
    val alreadyConvergedCount: Int,
    val reportsDelivered: Int,
    val reportsPending: Int,
    val fetchError: String? = null,
    val expiredUnarmedCount: Int = 0,
    val transientReportFailureCount: Int = 0,
    val permanentReportFailureCount: Int = 0,
    val reportRetryDeferredCount: Int = 0,
    val nextReportRetryAtEpochMs: Long? = null,
    val healthUploadError: String? = null
) {
    val hasTransientTransportFailure: Boolean
        get() = fetchError?.let { TransportRetryPolicy.classify(it.substringBefore(':')) == TransportFailureClass.TRANSIENT } == true ||
            transientReportFailureCount > 0 || reportRetryDeferredCount > 0
}
