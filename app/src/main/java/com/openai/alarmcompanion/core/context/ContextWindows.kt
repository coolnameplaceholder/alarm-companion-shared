package com.openai.alarmcompanion.core.context

import java.time.*
import java.time.temporal.ChronoUnit

data class ContextOccurrence(val id: String, val startsAtMs: Long, val endsAtMs: Long, val skipped: Boolean = false)

data class ContextRecurrence(
    val kind: String,
    val weekdays: Set<Int> = emptySet(),
    val interval: Int = 1,
    val dayOfMonth: Int? = null,
    val month: Int? = null
) {
    fun matches(date: LocalDate, start: LocalDate): Boolean {
        val weeks = ChronoUnit.WEEKS.between(start.with(java.time.DayOfWeek.MONDAY), date.with(java.time.DayOfWeek.MONDAY))
        val months = ChronoUnit.MONTHS.between(start.withDayOfMonth(1), date.withDayOfMonth(1))
        return when (kind) {
            "daily" -> true
            "weekdays" -> date.dayOfWeek.value <= 5
            "weekly" -> date.dayOfWeek.value in weekdays
            "every_n_weeks" -> weeks % interval == 0L && date.dayOfWeek.value in weekdays
            "monthly" -> date.dayOfMonth == dayOfMonth
            "every_n_months" -> months % interval == 0L && date.dayOfMonth == dayOfMonth
            "yearly" -> date.monthValue == month && date.dayOfMonth == dayOfMonth
            else -> false
        }
    }
}

sealed class ContextWindows {
    abstract val isUnbounded: Boolean
    abstract fun occurrences(zone: ZoneId, throughEpochMs: Long): List<ContextOccurrence>

    data class Always(val expiresAtMs: Long? = null) : ContextWindows() {
        override val isUnbounded get() = expiresAtMs == null
        override fun occurrences(zone: ZoneId, throughEpochMs: Long) = listOf(ContextOccurrence("always", Long.MIN_VALUE, expiresAtMs ?: Long.MAX_VALUE))
    }

    data class Once(
        val date: LocalDate,
        val start: LocalTime,
        val end: LocalTime,
        val startOffsetSeconds: Int? = null,
        val endOffsetSeconds: Int? = null
    ) : ContextWindows() {
        override val isUnbounded = false
        override fun occurrences(zone: ZoneId, throughEpochMs: Long): List<ContextOccurrence> {
            val endDate = if (end <= start) date.plusDays(1) else date
            val a = resolve(date, start, zone, false, startOffsetSeconds)
            val b = resolve(endDate, end, zone, false, endOffsetSeconds)
            require(a != null && b != null && b > a && b - a <= 90_000_000L) { "invalid_once_window" }
            return listOf(ContextOccurrence(date.toString(), a, b))
        }
    }

    data class Recurring(
        val startDate: LocalDate,
        val start: LocalTime,
        val end: LocalTime,
        val recurrence: ContextRecurrence,
        val maxOccurrences: Int? = null,
        val endDate: LocalDate? = null
    ) : ContextWindows() {
        init { require(maxOccurrences == null || maxOccurrences in 1..10_000); require(maxOccurrences == null || endDate == null) }
        override val isUnbounded get() = maxOccurrences == null && endDate == null
        override fun occurrences(zone: ZoneId, throughEpochMs: Long): List<ContextOccurrence> {
            val through = Instant.ofEpochMilli(throughEpochMs).atZone(zone).toLocalDate().plusDays(2)
            val last = listOfNotNull(endDate, through).minOrNull() ?: through
            if (last.isBefore(startDate)) return emptyList()
            require(ChronoUnit.DAYS.between(startDate, last) <= 36_600) { "recurrence_horizon_too_large" }
            val result = mutableListOf<ContextOccurrence>()
            var date = startDate
            while (!date.isAfter(last) && (maxOccurrences == null || result.size < maxOccurrences)) {
                if (recurrence.matches(date, startDate)) {
                    val endDay = if (end <= start) date.plusDays(1) else date
                    val a = resolve(date, start, zone, true, null)
                    val b = resolve(endDay, end, zone, true, null)
                    result += if (a == null || b == null || b <= a || b - a > 90_000_000L) {
                        ContextOccurrence(date.toString(), date.atTime(start).atZone(zone).toInstant().toEpochMilli(), endDay.atTime(end).atZone(zone).toInstant().toEpochMilli(), true)
                    } else ContextOccurrence(date.toString(), a, b)
                }
                date = date.plusDays(1)
            }
            return result
        }
    }
}

private fun resolve(date: LocalDate, time: LocalTime, zone: ZoneId, recurring: Boolean, explicitOffset: Int?): Long? {
    val local = LocalDateTime.of(date, time)
    val offsets = zone.rules.getValidOffsets(local)
    if (offsets.isEmpty()) { if (recurring) return null else throw IllegalArgumentException("nonexistent_local_time") }
    val chosen = when {
        offsets.size == 1 -> offsets.single().also { require(explicitOffset == null || it.totalSeconds == explicitOffset) }
        explicitOffset != null -> offsets.find { it.totalSeconds == explicitOffset } ?: throw IllegalArgumentException("invalid_ambiguous_offset")
        recurring -> offsets.first()
        else -> throw IllegalArgumentException("ambiguous_local_time_requires_offset")
    }
    return local.toInstant(chosen).toEpochMilli()
}
