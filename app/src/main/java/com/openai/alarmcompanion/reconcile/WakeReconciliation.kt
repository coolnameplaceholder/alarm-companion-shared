package com.openai.alarmcompanion.reconcile

enum class ReconcileTrigger {
    MANUAL,
    APP_RESUME,
    PUSH_HINT,
    PERIODIC_FALLBACK,
    LIFECYCLE_RECOVERY
}

/**
 * Push is deliberately incapable of carrying an alarm command through this boundary.
 * All fields are treated as opaque diagnostics; every accepted delivery does one thing only:
 * request reconciliation against durable bridge desired state.
 */
class WakeHintHandler(private val sink: ReconcileRequestSink) {
    fun onPush(data: Map<String, String>) {
        // Touch only bounded diagnostic values. Alarm IDs, fire times, modes, cancel flags, etc.
        // are intentionally ignored even when present in an FCM payload.
        data["hint_version"]?.take(32)
        data["ledger_marker"]?.take(128)
        sink.request(ReconcileTrigger.PUSH_HINT)
    }
}

fun interface ReconcileRequestSink {
    fun request(trigger: ReconcileTrigger)
}

fun interface ReconcilePass {
    fun run(): ReconcileSummary
}

data class GateResult(
    val summary: ReconcileSummary,
    val joinedExistingRun: Boolean
)

/**
 * Process-local optimization only. Correctness remains in AlarmReconciler idempotency.
 *
 * A trigger arriving during an active pass sets a rerun bit and waits for the leader.
 * The leader performs at most one additional pass for any burst accumulated during a pass.
 * This prevents a trigger from being silently dropped after the leader already fetched state.
 */
class ReconciliationGate(private val pass: ReconcilePass) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val monitor = Object()
    private var running = false
    private var rerunRequested = false
    private var lastSummary: ReconcileSummary? = null
    private var lastFailure: RuntimeException? = null

    fun request(trigger: ReconcileTrigger): GateResult {
        @Suppress("UNUSED_VARIABLE")
        val observedTrigger = trigger // Trigger is diagnostic; it never changes reconciliation semantics.

        synchronized(monitor) {
            if (running) {
                rerunRequested = true
                while (running) monitor.wait()
                lastFailure?.let { throw it }
                return GateResult(
                    summary = requireNotNull(lastSummary),
                    joinedExistingRun = true
                )
            }
            running = true
            rerunRequested = false
            lastFailure = null
        }

        try {
            while (true) {
                val summary = pass.run()
                synchronized(monitor) {
                    lastSummary = summary
                    if (rerunRequested) {
                        rerunRequested = false
                    } else {
                        running = false
                        monitor.notifyAll()
                        return GateResult(summary, joinedExistingRun = false)
                    }
                }
            }
        } catch (e: RuntimeException) {
            synchronized(monitor) {
                lastFailure = e
                running = false
                rerunRequested = false
                monitor.notifyAll()
            }
            throw e
        }
    }
}

object FallbackRetryPolicy {
    fun shouldRetry(summary: ReconcileSummary): Boolean = summary.hasTransientTransportFailure

    fun shouldRetry(fetchError: String?): Boolean {
        if (fetchError == null) return false
        return TransportRetryPolicy.classify(fetchError.substringBefore(':')) == TransportFailureClass.TRANSIENT
    }
}
