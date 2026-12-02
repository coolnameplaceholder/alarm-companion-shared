package com.openai.alarmcompanion.ui

import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.openai.alarmcompanion.core.AlarmMode
import com.openai.alarmcompanion.core.ScheduleEntityKind
import com.openai.alarmcompanion.reconcile.MutationScope
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** This phone's accepted calendar actions. It is a private UI audit, never alarm authority. */
enum class CalendarHistoryAction { CREATED, CANCELED, MOVED, EDITED, URGENCY_CHANGED, LINKED_ALERT }

data class CalendarHistoryEntry(
    val action: CalendarHistoryAction,
    val title: String,
    val detail: String,
    val changedAt: Long,
    val scope: MutationScope?,
    /** Stable primary key used when projecting legacy rows into the Activity timeline. */
    val localId: Long? = null
)

/** Pure formatting keeps personal details out of technical diagnostics. */
object CalendarHistoryText {
    private val timeFormat = DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a")
    private val allDayFormat = DateTimeFormatter.ofPattern("MMM d, yyyy")
    private fun time(item: ControlCenterItem): String = if (item.allDay)
        Instant.ofEpochMilli(item.startEpochMs).atZone(ZoneId.of("UTC")).format(allDayFormat) + " · All day"
    else Instant.ofEpochMilli(item.startEpochMs).atZone(ZoneId.systemDefault()).format(timeFormat)
    private fun title(value: String): String = value.trim().take(200).ifBlank { "Untitled item" }
    private fun policy(mode: AlarmMode?): String = ControlCenterLogic.policyLabel(mode)

    fun build(
        action: CalendarHistoryAction,
        before: ControlCenterItem?,
        after: ControlCenterItem?,
        scope: MutationScope? = null,
        changedAt: Long = System.currentTimeMillis()
    ): CalendarHistoryEntry? {
        val subject = after ?: before ?: return null
        val parts = mutableListOf<String>()
        when (action) {
            CalendarHistoryAction.CREATED -> {
                if (after == null) return null
                parts += "Scheduled ${time(after)}"
                parts += "Delivery: ${policy(after.mode)}"
                if (after.recurring) parts += "Repeating item"
            }
            CalendarHistoryAction.CANCELED -> {
                if (before == null) return null
                parts += "Was scheduled ${time(before)}"
            }
            CalendarHistoryAction.MOVED -> {
                if (before == null || after == null || before.startEpochMs == after.startEpochMs) return null
                parts += "${time(before)} → ${time(after)}"
            }
            CalendarHistoryAction.EDITED -> {
                if (before == null || after == null) return null
                if (before.title != after.title) parts += "Title: ${title(before.title)} → ${title(after.title)}"
                if (before.startEpochMs != after.startEpochMs) parts += "Time: ${time(before)} → ${time(after)}"
                if (before.endEpochMs != after.endEpochMs) parts += "End time changed"
                if (before.allDay != after.allDay) parts += if (after.allDay) "Changed to all day" else "Changed to timed"
                if (before.notes != after.notes) parts += "Notes changed"
                if (before.noteTitle != after.noteTitle) parts += "Note title changed"
                if (before.notesPreview != after.notesPreview) parts += "Notes preview changed"
                if (before.location != after.location) parts += "Location changed"
                if (before.mode != after.mode) parts += "Delivery: ${policy(before.mode)} → ${policy(after.mode)}"
                if (parts.isEmpty()) return null
            }
            CalendarHistoryAction.URGENCY_CHANGED -> {
                if (before == null || after == null || before.mode == after.mode) return null
                parts += "Delivery: ${policy(before.mode)} → ${policy(after.mode)}"
            }
            CalendarHistoryAction.LINKED_ALERT -> {
                if (after == null) return null
                parts += "Reminder linked for ${time(after)}"
                parts += "Delivery: ${policy(after.mode)}"
            }
        }
        return CalendarHistoryEntry(action, title(subject.title), parts.joinToString(" · ").take(700), changedAt, scope)
    }
}

object CalendarActivityHistory {
    private const val MAX_ROWS = 500
    private var storedHelper: Helper? = null
    private fun helper(context: Context): Helper = synchronized(this) {
        storedHelper ?: Helper(context.applicationContext).also { storedHelper = it }
    }

    /** Convenience for accepted creation responses, including a series without a first desired occurrence. */
    fun recordCreated(context: Context, draft: CreationDraft, calendarOnly: Boolean = false) {
        val mode = if (calendarOnly) AlarmMode.NONE else draft.policy
        val source = if (mode == AlarmMode.NONE) ControlItemSource.CALENDAR else ControlItemSource.ALARM_COMPANION
        val after = ControlCenterItem(
            stableId = "history", title = draft.title, startEpochMs = draft.startEpochMs, endEpochMs = draft.endEpochMs,
            source = source,
            entityKind = if (draft.kind == CreationKind.REMINDER) ScheduleEntityKind.REMINDER else ScheduleEntityKind.EVENT,
            mode = mode, allDay = draft.allDay, notes = draft.notes, location = draft.location,
            calendarRecurring = draft.recurrence != RecurrenceChoice.NONE
        )
        record(context, CalendarHistoryAction.CREATED, null, after)
    }

    /** Call only after a UI mutation has been accepted. Recording failure cannot fail the action. */
    fun record(
        context: Context,
        action: CalendarHistoryAction,
        before: ControlCenterItem?,
        after: ControlCenterItem?,
        scope: MutationScope? = null
    ) {
        runCatching {
            val entry = CalendarHistoryText.build(action, before, after, scope) ?: return
            val db = helper(context).writableDatabase
            db.beginTransaction()
            try {
                db.insertOrThrow("calendar_history", null, ContentValues().apply {
                    put("action", entry.action.name)
                    put("title", entry.title)
                    put("detail", entry.detail)
                    put("changed_at", entry.changedAt)
                    put("scope", entry.scope?.name)
                })
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    fun recent(context: Context, limit: Int = MAX_ROWS): List<CalendarHistoryEntry> = runCatching {
        helper(context).readableDatabase.query(
            "calendar_history", arrayOf("id", "action", "title", "detail", "changed_at", "scope"),
            null, null, null, null, "changed_at DESC, id DESC", limit.coerceIn(1, MAX_ROWS).toString()
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val action = CalendarHistoryAction.entries.firstOrNull { it.name == cursor.getString(1) } ?: continue
                    val scope = cursor.getString(5)?.let { value -> MutationScope.entries.firstOrNull { it.name == value } }
                    add(CalendarHistoryEntry(action, cursor.getString(2), cursor.getString(3), cursor.getLong(4), scope, cursor.getLong(0)))
                }
            }
        }
    }.getOrDefault(emptyList())

    /** Bounded keyset page. Existing v1 rows keep their IDs and text exactly as stored. */
    fun page(context: Context, beforeChangedAt: Long? = null, beforeId: Long? = null, limit: Int = 50, fromEpochMs: Long? = null, toEpochMs: Long? = null): List<CalendarHistoryEntry> = runCatching {
        val predicates = mutableListOf<String>(); val args = mutableListOf<String>()
        if (fromEpochMs != null) { predicates += "changed_at >= ?"; args += fromEpochMs.toString() }
        if (toEpochMs != null) { predicates += "changed_at <= ?"; args += toEpochMs.toString() }
        if (beforeChangedAt != null && beforeId != null) { predicates += "(changed_at < ? OR (changed_at = ? AND id < ?))"; args += beforeChangedAt.toString(); args += beforeChangedAt.toString(); args += beforeId.toString() }
        val selection = predicates.takeIf { it.isNotEmpty() }?.joinToString(" AND ")
        helper(context).readableDatabase.query(
            "calendar_history", arrayOf("id", "action", "title", "detail", "changed_at", "scope"),
            selection, args.takeIf { it.isNotEmpty() }?.toTypedArray(), null, null, "changed_at DESC, id DESC", limit.coerceIn(1, 200).toString()
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val action = CalendarHistoryAction.entries.firstOrNull { it.name == cursor.getString(1) } ?: continue
                    val scope = cursor.getString(5)?.let { value -> MutationScope.entries.firstOrNull { it.name == value } }
                    add(CalendarHistoryEntry(action, cursor.getString(2), cursor.getString(3), cursor.getLong(4), scope, cursor.getLong(0)))
                }
            }
        }
    }.getOrDefault(emptyList())

    fun show(context: Context) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val rows = recent(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(12), dp(22), dp(16)) }
        if (rows.isEmpty()) body.addView(TextView(context).apply { text = "No activity recorded on this phone yet."; textSize = 16f })
        val timestamp = DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a")
        rows.forEach { entry ->
            val scope = when (entry.scope) {
                MutationScope.THIS_OCCURRENCE -> " · This occurrence"
                MutationScope.THIS_AND_FOLLOWING -> " · This and following"
                null -> ""
            }
            val whenText = Instant.ofEpochMilli(entry.changedAt).atZone(ZoneId.systemDefault()).format(timestamp)
            body.addView(TextView(context).apply {
                text = "${entry.action.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }} · ${entry.title}"
                textSize = 17f
                setPadding(0, dp(12), 0, dp(3))
            })
            body.addView(TextView(context).apply { text = entry.detail; textSize = 15f })
            body.addView(TextView(context).apply { text = "$whenText$scope"; textSize = 12f; setPadding(0, dp(2), 0, dp(10)) })
        }
        AlertDialog.Builder(context)
            .setTitle("Calendar activity on this phone")
            .setView(ScrollView(context).apply { addView(body, ViewGroup.LayoutParams(-1, -2)) })
            .setPositiveButton("Done", null)
            .show()
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, "calendar_activity_history_v1.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE calendar_history(id INTEGER PRIMARY KEY AUTOINCREMENT, action TEXT NOT NULL, title TEXT NOT NULL, detail TEXT NOT NULL, changed_at INTEGER NOT NULL, scope TEXT)")
            db.execSQL("CREATE INDEX idx_calendar_history_time ON calendar_history(changed_at DESC, id DESC)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
}
