package com.openai.alarmcompanion.time

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class AlarmTimeException(val code: String, message: String) : IllegalArgumentException(message)

data class ResolvedLocalAlarmTime(
    val epochMs: Long,
    val zoneId: String,
    val offset: String
)

enum class SystemClockChangeKind {
    WALL_CLOCK_SET,
    TIMEZONE_CHANGED
}

enum class SystemClockChangeAction {
    REARM_FUTURE_AT_STORED_INSTANT,
    KEEP_EXISTING_REGISTRATIONS
}

/**
 * Time rules for v1 one-time alarms.
 *
 * fireAtEpochMs is authoritative. displayTimezone is presentation/audit metadata only.
 * A timezone change never moves an existing alarm. A manual/network wall-clock correction
 * may cause future registrations to be idempotently re-registered at the same stored instant.
 */
object OneTimeAlarmTime {
    fun parseRfc3339Instant(raw: String): Long = try {
        OffsetDateTime.parse(raw).toInstant().toEpochMilli()
    } catch (e: DateTimeException) {
        throw AlarmTimeException("invalid_timestamp", "Timestamp must be RFC3339 with an explicit offset")
    } catch (e: ArithmeticException) {
        throw AlarmTimeException("invalid_timestamp", "Timestamp is outside the supported epoch-millisecond range")
    }

    fun requireDisplayTimezone(raw: String): ZoneId {
        if (raw !in ZoneId.getAvailableZoneIds()) {
            throw AlarmTimeException("invalid_display_timezone", "display_timezone must be a known IANA timezone ID")
        }
        return try {
            ZoneId.of(raw)
        } catch (_: DateTimeException) {
            throw AlarmTimeException("invalid_display_timezone", "display_timezone must be a known IANA timezone ID")
        }
    }

    fun formatAtDisplayTimezone(epochMs: Long, displayTimezone: String): String {
        val zone = requireDisplayTimezone(displayTimezone)
        return Instant.ofEpochMilli(epochMs).atZone(zone).toOffsetDateTime().toString()
    }

    fun resolveLocalWallTime(
        localDateTime: LocalDateTime,
        displayTimezone: String,
        explicitOffset: String? = null
    ): ResolvedLocalAlarmTime {
        val zone = requireDisplayTimezone(displayTimezone)
        val validOffsets = zone.rules.getValidOffsets(localDateTime)
        if (validOffsets.isEmpty()) {
            throw AlarmTimeException(
                "nonexistent_local_time",
                "Local time does not exist in $displayTimezone because of an offset transition"
            )
        }

        val requestedOffset = explicitOffset?.let {
            try {
                ZoneOffset.of(it)
            } catch (_: DateTimeException) {
                throw AlarmTimeException("invalid_explicit_offset", "Explicit offset is invalid")
            }
        }

        val chosen: ZoneOffset = when {
            validOffsets.size == 1 && requestedOffset == null -> validOffsets.single()
            validOffsets.size == 1 && requestedOffset == validOffsets.single() -> requestedOffset
            validOffsets.size == 1 -> throw AlarmTimeException(
                "offset_not_valid_for_local_time",
                "Explicit offset is not valid for this local time and timezone"
            )
            requestedOffset == null -> throw AlarmTimeException(
                "ambiguous_local_time_requires_offset",
                "Ambiguous local time requires an explicit UTC offset"
            )
            requestedOffset in validOffsets -> requestedOffset
            else -> throw AlarmTimeException(
                "offset_not_valid_for_local_time",
                "Explicit offset is not one of the valid offsets for this ambiguous local time"
            )
        }

        val instant = localDateTime.toInstant(chosen)
        return ResolvedLocalAlarmTime(instant.toEpochMilli(), zone.id, chosen.id)
    }

    fun actionForSystemClockChange(kind: SystemClockChangeKind): SystemClockChangeAction = when (kind) {
        SystemClockChangeKind.WALL_CLOCK_SET -> SystemClockChangeAction.REARM_FUTURE_AT_STORED_INSTANT
        SystemClockChangeKind.TIMEZONE_CHANGED -> SystemClockChangeAction.KEEP_EXISTING_REGISTRATIONS
    }
}
