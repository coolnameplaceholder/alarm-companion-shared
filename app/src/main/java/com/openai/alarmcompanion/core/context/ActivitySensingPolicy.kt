package com.openai.alarmcompanion.core.context

data class ActivitySensingState(val boot: String, val until: Long = 0, val budgetStarted: Long = 0,
    val usedMs: Long = 0, val lastStarted: Long = Long.MIN_VALUE, val reason: String = "ready")

/** Low-frequency watch plus shared, budgeted three-minute verification bursts. */
object ActivitySensingPolicy {
    const val INTERVAL_MS = 15_000L
    const val WATCH_INTERVAL_MS = 120_000L
    const val WATCHDOG_MS = 600_000L
    const val BURST_MS = 180_000L
    const val HOURLY_BUDGET_MS = 600_000L
    fun request(before: ActivitySensingState, boot: String, elapsed: Long): ActivitySensingState {
        val state = if (before.boot == boot) before else ActivitySensingState(boot)
        if (state.until > elapsed) return state // repeated transitions never extend a burst
        val reset = elapsed - state.budgetStarted >= 3_600_000L || elapsed < state.budgetStarted
        val used = if (reset) 0 else state.usedMs
        val start = if (reset) elapsed else state.budgetStarted
        if (used + BURST_MS > HOURLY_BUDGET_MS) return state.copy(until = 0, reason = "gap")
        if (state.lastStarted != Long.MIN_VALUE && elapsed - state.lastStarted < BURST_MS + 60_000L) return state.copy(until = 0)
        return ActivitySensingState(boot, elapsed + BURST_MS, start, used + BURST_MS, elapsed, "verifying")
    }
    fun interval(state: ActivitySensingState, boot: String, elapsed: Long, eligible: Boolean): Long =
        if (!eligible) 0 else if (state.boot == boot && elapsed < state.until) INTERVAL_MS else WATCH_INTERVAL_MS

    /** Only an explicit user test may extend coverage. Charge every added millisecond;
     * an ordinary transition still cannot prolong an existing burst. */
    fun requestManual(before: ActivitySensingState, boot: String, elapsed: Long): ActivitySensingState {
        val state = if (before.boot == boot) before else ActivitySensingState(boot)
        val reset = elapsed - state.budgetStarted >= 3_600_000L || elapsed < state.budgetStarted
        val used = if (reset) 0 else state.usedMs
        val covered = if (reset) 0 else (state.until - elapsed).coerceIn(0, BURST_MS)
        val additional = BURST_MS - covered
        if (used + additional > HOURLY_BUDGET_MS) return state.copy(reason = "gap")
        return ActivitySensingState(boot, elapsed + BURST_MS, if (reset) elapsed else state.budgetStarted,
            used + additional, elapsed, "verifying")
    }
    fun retryAt(state:ActivitySensingState,elapsed:Long):Long? = when {
        state.until>elapsed -> null
        elapsed-state.budgetStarted<3_600_000L && state.usedMs+BURST_MS>HOURLY_BUDGET_MS -> state.budgetStarted+3_600_000L
        state.lastStarted!=Long.MIN_VALUE && elapsed-state.lastStarted<BURST_MS+60_000L -> state.lastStarted+BURST_MS+60_000L
        else -> null
    }
}
