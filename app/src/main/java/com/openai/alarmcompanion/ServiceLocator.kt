package com.openai.alarmcompanion

import android.content.Context
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import com.openai.alarmcompanion.data.SqliteScheduledActionStore
import com.openai.alarmcompanion.platform.AndroidSystemAlarmScheduler
import com.openai.alarmcompanion.platform.AndroidScheduledActionScheduler
import com.openai.alarmcompanion.platform.AndroidMediaPauseExecutor
import com.openai.alarmcompanion.platform.ReadinessChecker
import com.openai.alarmcompanion.reconcile.*
import com.openai.alarmcompanion.ui.ScheduleContextMetrics
import com.openai.alarmcompanion.ui.CalendarDiagnostics

object ServiceLocator {
    @Volatile private var storeInstance: AlarmStore? = null
    @Volatile private var schedulerInstance: SystemAlarmScheduler? = null
    @Volatile private var readinessInstance: AlarmReadinessProvider? = null
    @Volatile private var coordinatorInstance: AlarmCoordinator? = null
    @Volatile private var outboxInstance: DeviceReportOutbox? = null
    @Volatile private var lifecycleJournalInstance: DeviceLifecycleJournal? = null
    @Volatile private var bridgeReporterInstance: BridgeReporter? = null
    @Volatile private var localGatewayInstance: LocalAlarmGateway? = null
    @Volatile private var scheduledActionStoreInstance: ScheduledActionStore? = null
    @Volatile private var scheduledActionSchedulerInstance: ScheduledActionScheduler? = null
    @Volatile private var scheduledActionCoordinatorInstance: ScheduledActionCoordinator? = null
    @Volatile private var scheduledActionDispatcherInstance: ScheduledActionDispatcher? = null

    fun store(context: Context): AlarmStore = storeInstance ?: synchronized(this) {
        storeInstance ?: SqliteAlarmStore(AlarmDatabase.get(context)).also { storeInstance = it }
    }

    fun scheduler(context: Context): SystemAlarmScheduler = schedulerInstance ?: synchronized(this) {
        schedulerInstance ?: AndroidSystemAlarmScheduler(context.applicationContext).also { schedulerInstance = it }
    }

    fun readiness(context: Context): AlarmReadinessProvider = readinessInstance ?: synchronized(this) {
        readinessInstance ?: ReadinessChecker(context.applicationContext).also { readinessInstance = it }
    }

    fun coordinator(context: Context): AlarmCoordinator = coordinatorInstance ?: synchronized(this) {
        coordinatorInstance ?: AlarmCoordinator(
            store(context),
            scheduler(context),
            readiness(context),
            SystemClock(),
            bridgeReporter(context)
        ).also { coordinatorInstance = it }
    }

    fun reportOutbox(context: Context): DeviceReportOutbox = outboxInstance ?: synchronized(this) {
        outboxInstance ?: SqliteDeviceReportOutbox(AlarmDatabase.get(context)).also { outboxInstance = it }
    }

    fun lifecycleJournal(context: Context): DeviceLifecycleJournal = lifecycleJournalInstance ?: synchronized(this) {
        lifecycleJournalInstance ?: DeviceLifecycleJournal(reportOutbox(context)).also { lifecycleJournalInstance = it }
    }

    fun bridgeReporter(context: Context): BridgeReporter = bridgeReporterInstance ?: synchronized(this) {
        bridgeReporterInstance ?: OutboxBridgeReporter(store(context), lifecycleJournal(context)).also { bridgeReporterInstance = it }
    }

    fun localAlarmGateway(context: Context): LocalAlarmGateway = localGatewayInstance ?: synchronized(this) {
        localGatewayInstance ?: CoordinatorLocalAlarmGateway(
            store(context),
            coordinator(context)
        ).also { localGatewayInstance = it }
    }

    fun reconciler(context: Context): AlarmReconciler? {
        val config = DeviceProtectedBridgeConfigProvider(context).load() ?: return null
        val transport = try { HttpUrlConnectionBridgeTransport(config,capacityObservation={ com.openai.alarmcompanion.platform.CapacityGuard.observe(context.applicationContext,it) }) } catch (_: IllegalArgumentException) { return null }
        val appContext = context.applicationContext
        val outbox = reportOutbox(appContext)
        val healthProvider = BasicDeviceHealthProvider(
            readiness = { readiness(appContext).snapshot() },
            outbox = outbox,
            bridgeConfigured = { DeviceProtectedBridgeConfigProvider(appContext).load() != null },
            pushState = {
                val token = DeviceProtectedPushTokenStore(appContext).load()
                (token != null) to (token?.isRegisteredFor(config.keyId) == false)
            },
            nowEpochMs = { System.currentTimeMillis() },
            scheduleContextMetrics = {
                val snapshot = ScheduleContextMetrics(appContext).snapshot()
                Triple(snapshot.lastLatencyMs, snapshot.failureCount, snapshot.lastSuccessAtEpochMs)
            },
            appIdentity = { Triple(BuildConfig.VERSION_NAME,BuildConfig.VERSION_CODE.toLong(),BuildConfig.SOURCE_COMMIT) },
            contextDiagnostics = { com.openai.alarmcompanion.platform.context.ContextDiagnostics.availableReports(appContext) },
            contextOutputFlags = { BuildConfig.CONTEXT_OUTPUT_ENABLED to BuildConfig.CONTEXT_WALKING_OUTPUT_ENABLED },
            contextFirstWalkingSupported = { true },
            contextPlaceCrossingSupported = { true },
            contextPlaceWindowsSupported = { true },
            contextDailyArrivalFallbackSupported = { true },
            contextPlaceOutputEnabled = { com.openai.alarmcompanion.core.context.ContextOutputRelease.gate().placeEnabled },
            contextStepSensing = { com.openai.alarmcompanion.platform.context.ContextStepSensor.snapshot(appContext) },
            diagnosticSamples = {
                CalendarDiagnostics.recent(appContext, 50).map {
                    DeviceDiagnosticSample(it.event.name, it.result.name, it.count, it.elapsedMs, it.atEpochMs)
                }
            }
        )
        return AlarmReconciler(
            transport = transport,
            local = localAlarmGateway(appContext),
            outbox = outbox,
            clock = SystemClock(),
            healthProvider = healthProvider,
            reportAdmission = { report -> runCatching { ConditionalRuntime.store(appContext).lifecycleReady(report.alarmId) }.getOrDefault(false) }
        )
    }

    fun bridgeTransport(context: Context): BridgeTransport? {
        val config = DeviceProtectedBridgeConfigProvider(context.applicationContext).load() ?: return null
        return try { HttpUrlConnectionBridgeTransport(config,capacityObservation={ com.openai.alarmcompanion.platform.CapacityGuard.observe(context.applicationContext,it) }) } catch (_: IllegalArgumentException) { null }
    }

    fun scheduledActionStore(context: Context): ScheduledActionStore = scheduledActionStoreInstance ?: synchronized(this) {
        scheduledActionStoreInstance ?: SqliteScheduledActionStore(AlarmDatabase.get(context)).also { scheduledActionStoreInstance = it }
    }

    fun scheduledActionScheduler(context: Context): ScheduledActionScheduler = scheduledActionSchedulerInstance ?: synchronized(this) {
        scheduledActionSchedulerInstance ?: AndroidScheduledActionScheduler(context.applicationContext).also { scheduledActionSchedulerInstance = it }
    }

    fun scheduledActionCoordinator(context: Context): ScheduledActionCoordinator = scheduledActionCoordinatorInstance ?: synchronized(this) {
        scheduledActionCoordinatorInstance ?: ScheduledActionCoordinator(
            scheduledActionStore(context), scheduledActionScheduler(context), SystemClock()
        ).also { scheduledActionCoordinatorInstance = it }
    }

    fun scheduledActionDispatcher(context: Context): ScheduledActionDispatcher = scheduledActionDispatcherInstance ?: synchronized(this) {
        scheduledActionDispatcherInstance ?: ScheduledActionDispatcher(
            scheduledActionStore(context), AndroidMediaPauseExecutor(context.applicationContext), SystemClock()
        ).also { scheduledActionDispatcherInstance = it }
    }

    fun scheduledActionReconciler(context: Context): ScheduledActionReconciler? {
        val transport = bridgeTransport(context) ?: return null
        return ScheduledActionReconciler(
            transport, scheduledActionStore(context), scheduledActionCoordinator(context), SystemClock()
        )
    }

    /** Best-effort plumbing only; failure leaves the token pending for a later reconcile. */
    fun registerPendingPushToken(context: Context) {
        val config = DeviceProtectedBridgeConfigProvider(context).load() ?: return
        val stored = DeviceProtectedPushTokenStore(context).load() ?: return
        if (stored.isRegisteredFor(config.keyId)) return
        val transport = HttpUrlConnectionBridgeTransport(config,capacityObservation={ com.openai.alarmcompanion.platform.CapacityGuard.observe(context.applicationContext,it) })
        transport.uploadPushToken(stored.token)
        DeviceProtectedPushTokenStore(context).markRegistered(stored.token, config.keyId)
    }
}
