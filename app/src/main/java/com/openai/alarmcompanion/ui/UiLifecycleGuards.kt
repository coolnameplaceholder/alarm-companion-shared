package com.openai.alarmcompanion.ui

/** Small deterministic guard for callbacks racing an Activity/display handoff. */
internal object UiLifecycleGuards {
    fun canScheduleRefresh(
        destroyedForRefresh:Boolean,
        finishing:Boolean,
        destroyed:Boolean,
        executorShutdown:Boolean,
    ):Boolean=!destroyedForRefresh&&!finishing&&!destroyed&&!executorShutdown
}
