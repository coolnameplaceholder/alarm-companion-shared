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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Only fixed categories are accepted. Do not add titles, IDs, URLs, notes, or exception text. */
enum class CalendarDiagnosticEvent {
    CACHE_HIT, CACHE_MISS, CACHE_INVALIDATED, LOCAL_SNAPSHOT,
    SCHEDULE_FETCH, SCHEDULE_SEARCH, LINKED_CALENDAR_QUERY, RANGE_REFRESH, RECONCILIATION,
    UI_MUTATION, UI_STATE, DAILY_CONTROL, WEEK_CONTROL,
    WINDOW_RESIZED, REFRESH_SUPERSEDED, REFRESH_DEFERRED
}

enum class CalendarDiagnosticResult { OK, EMPTY, UNAVAILABLE, PERMISSION_DENIED, FAILED, SERVER_COMMITTED_LOCAL_PENDING }

data class CalendarDiagnosticSample(
    val event: CalendarDiagnosticEvent,
    val result: CalendarDiagnosticResult,
    val count: Int,
    val elapsedMs: Long,
    val atEpochMs: Long
) {
    companion object {
        const val MAX_COUNT = 10_000
        const val MAX_ELAPSED_MS = 10 * 60_000L
        fun bounded(event: CalendarDiagnosticEvent, result: CalendarDiagnosticResult, count: Int, elapsedMs: Long, atEpochMs: Long) =
            CalendarDiagnosticSample(event, result, count.coerceIn(0, MAX_COUNT), elapsedMs.coerceIn(0, MAX_ELAPSED_MS), atEpochMs.coerceAtLeast(0))
    }
}

/** Local, credential-protected, bounded and best-effort. Never participates in alarm execution. */
object CalendarDiagnostics {
    private const val MAX_ROWS = 256
    private var storedHelper: Helper? = null
    private fun helper(context: Context): Helper = synchronized(this) {
        storedHelper ?: Helper(context.applicationContext).also { storedHelper = it }
    }

    fun record(
        context: Context,
        event: CalendarDiagnosticEvent,
        result: CalendarDiagnosticResult,
        count: Int = 0,
        elapsedMs: Long = 0
    ) {
        runCatching {
            val sample = CalendarDiagnosticSample.bounded(event, result, count, elapsedMs, System.currentTimeMillis())
            val db = helper(context).writableDatabase
            db.beginTransaction()
            try {
                db.insertOrThrow("diagnostic_events", null, ContentValues().apply {
                    put("event_type", sample.event.name)
                    put("result_code", sample.result.name)
                    put("item_count", sample.count)
                    put("elapsed_ms", sample.elapsedMs)
                    put("at_epoch_ms", sample.atEpochMs)
                })
                db.execSQL("DELETE FROM diagnostic_events WHERE id NOT IN (SELECT id FROM diagnostic_events ORDER BY id DESC LIMIT $MAX_ROWS)")
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    fun recent(context: Context, limit: Int = 100): List<CalendarDiagnosticSample> = runCatching {
        helper(context).readableDatabase.query(
            "diagnostic_events", arrayOf("event_type", "result_code", "item_count", "elapsed_ms", "at_epoch_ms"),
            null, null, null, null, "id DESC", limit.coerceIn(1, 200).toString()
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val event = CalendarDiagnosticEvent.entries.firstOrNull { it.name == cursor.getString(0) } ?: continue
                    val result = CalendarDiagnosticResult.entries.firstOrNull { it.name == cursor.getString(1) } ?: continue
                    add(CalendarDiagnosticSample.bounded(event, result, cursor.getInt(2), cursor.getLong(3), cursor.getLong(4)))
                }
            }
        }
    }.getOrDefault(emptyList())

    fun show(context: Context) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val rows = recent(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(12), dp(22), dp(16)) }
        if (rows.isEmpty()) body.addView(TextView(context).apply { text = "No local diagnostic events yet."; textSize = 16f })
        val timestamp = DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a")
        rows.forEach { sample ->
            val whenText = Instant.ofEpochMilli(sample.atEpochMs).atZone(ZoneId.systemDefault()).format(timestamp)
            body.addView(TextView(context).apply {
                text = "${sample.event.name.replace('_', ' ')} · ${sample.result.name.replace('_', ' ')}"
                textSize = 15f
                setPadding(0, dp(10), 0, dp(2))
            })
            body.addView(TextView(context).apply { text = "$whenText · count ${sample.count} · ${sample.elapsedMs} ms"; textSize = 12f })
        }
        AlertDialog.Builder(context)
            .setTitle("Local calendar diagnostics")
            .setMessage("Technical activity on this phone. Entries contain only event categories, result codes, counts, and timing.")
            .setView(ScrollView(context).apply { addView(body, ViewGroup.LayoutParams(-1, -2)) })
            .setPositiveButton("Done", null)
            .show()
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, "calendar_diagnostics_v1.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE diagnostic_events(id INTEGER PRIMARY KEY AUTOINCREMENT, event_type TEXT NOT NULL, result_code TEXT NOT NULL, item_count INTEGER NOT NULL, elapsed_ms INTEGER NOT NULL, at_epoch_ms INTEGER NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }
}
