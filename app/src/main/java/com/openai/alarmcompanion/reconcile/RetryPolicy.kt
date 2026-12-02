package com.openai.alarmcompanion.reconcile

enum class TransportFailureClass {
    TRANSIENT,
    PERMANENT
}

/**
 * Shared deterministic classification for bridge transport failures.
 *
 * Transient failures remain durable and are retried with capped exponential backoff.
 * Authentication/protocol/client failures are retained for diagnostics but do not hot-loop.
 */
object TransportRetryPolicy {
    private const val BASE_DELAY_MS = 1_000L
    private const val MAX_DELAY_MS = 15L * 60L * 1_000L

    fun classify(code: String): TransportFailureClass {
        if (code in setOf(
                "offline", "io", "timeout", "network_failure", "connection_open_failed", "response_lost",
                "http_408", "http_425", "http_429"
            )) return TransportFailureClass.TRANSIENT
        if (code.startsWith("http_")) {
            val status = code.removePrefix("http_").toIntOrNull()
            if (status != null && status in 500..599) return TransportFailureClass.TRANSIENT
        }
        return TransportFailureClass.PERMANENT
    }

    /** attemptCount is the number of attempts already made. */
    fun delayAfterAttempt(attemptCount: Int): Long {
        if (attemptCount <= 0) return 0L
        val shift = (attemptCount - 1).coerceAtMost(20)
        val candidate = if (shift >= 20) MAX_DELAY_MS else BASE_DELAY_MS shl shift
        return candidate.coerceAtMost(MAX_DELAY_MS)
    }

    fun retryAt(lastAttemptAtEpochMs: Long?, attemptCount: Int): Long? {
        if (lastAttemptAtEpochMs == null || attemptCount <= 0) return null
        return lastAttemptAtEpochMs + delayAfterAttempt(attemptCount)
    }
}
