package com.openai.alarmcompanion.core

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Process-local serialization for mutations that can change an alarm's durable state or
 * AlarmManager PendingIntent. All production Android components run in the default app process.
 * Durable revision checks remain authoritative across process death; these fixed stripes close
 * same-process schedule/cancel/recovery/fire races without retaining an unbounded map of alarm IDs.
 */
object AlarmMutationLocks {
    private const val STRIPE_COUNT = 64
    private val locks = Array(STRIPE_COUNT) { ReentrantLock() }

    fun <T> withAlarmLock(alarmId: String, block: () -> T): T =
        locks[(alarmId.hashCode() and 0x7fffffff) % STRIPE_COUNT].withLock(block)
}
