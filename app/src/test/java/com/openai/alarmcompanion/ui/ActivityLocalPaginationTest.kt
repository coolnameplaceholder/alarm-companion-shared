package com.openai.alarmcompanion.ui

import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteDatabase
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.AlarmDatabase
import com.openai.alarmcompanion.data.SqliteAlarmStore
import com.openai.alarmcompanion.reconcile.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ActivityLocalPaginationTest {
    private lateinit var app: Context
    private lateinit var db: SQLiteDatabase
    private val from = 1_000L
    private val to = 100_000L
    private fun query(limit: Int = 50, search: String = "", filters: Map<String, String> = emptyMap()) = ActivityQuery(from, to, limit = limit, search = search, filters = filters)

    @Before fun setup() {
        resetHistoryHelper()
        app = RuntimeEnvironment.getApplication()
        db = AlarmDatabase.get(app).writableDatabase
        db.delete("device_report_outbox", null, null)
        db.delete("alarm_events", null, null)
        db.delete("alarms", null, null)
        CalendarActivityHistory.page(app)
        historyDb().use { it.delete("calendar_history", null, null) }
    }

    // Robolectric supplies a new database directory per test; release the app singleton.
    @After fun resetHistoryHelper() {
        val field = CalendarActivityHistory.javaClass.getDeclaredField("storedHelper").apply { isAccessible = true }
        (field.get(null) as? SQLiteOpenHelper)?.close()
        field.set(null, null)
    }

    private fun historyDb() = SQLiteDatabase.openDatabase(app.getDatabasePath("calendar_activity_history_v1.db").path, null, SQLiteDatabase.OPEN_READWRITE)
    private fun alarm(id: String, title: String = id, mode: AlarmMode = AlarmMode.LOUD) {
        SqliteAlarmStore(AlarmDatabase.get(app)).persistSchedule(ScheduleAlarmCommand(id, 1, 10_000, "UTC", title, mode, null), 500)
    }
    private fun lifecycle(id: String, type: String, at: Long): String {
        db.execSQL("INSERT INTO alarm_events(alarm_id,revision,event_type,at_epoch_ms,detail) VALUES(?,1,?,?,NULL)", arrayOf(id, type, at))
        val seq = db.rawQuery("SELECT last_insert_rowid()", null).use { it.moveToFirst(); it.getLong(0) }
        return "phone:$id:$seq"
    }
    private fun history(action: String, title: String, at: Long): String = historyDb().use { h ->
        h.execSQL("INSERT INTO calendar_history(action,title,detail,changed_at,scope) VALUES(?,?,'legacy detail',?,NULL)", arrayOf(action, title, at))
        val id = h.rawQuery("SELECT last_insert_rowid()", null).use { it.moveToFirst(); it.getLong(0) }
        "local-calendar-history:$id"
    }

    @Test fun firstFilteredLifecyclePageReachesPastMoreThanFiftyNewestNonMatches() {
        alarm("old", "target reminder")
        val expected = lifecycle("old", "DISMISSED", 2_000)
        alarm("noise")
        repeat(175) { lifecycle("noise", "FIRED", 3_000L + it) }
        val page = ActivityRepository(app, null).load(query(search = "target", filters = mapOf("action" to "dismiss")))
        assertEquals(listOf(expected), page.result.events.map { it.eventId })
        assertNull(page.localCursor)
        assertFalse(page.result.truncated)
    }

    @Test fun sparseLifecycleMatchesAcrossChunksPaginateExactlyOnceIncludingTimestampTies() {
        alarm("same")
        val expected = mutableListOf<String>()
        repeat(430) { index ->
            val match = index in setOf(0, 105, 210, 315, 429)
            val id = lifecycle("same", if (match) "DISMISSED" else "FIRED", 5_000L + index / 2)
            if (match) expected.add(0, id)
        }
        val repository = ActivityRepository(app, null)
        val q = query(limit = 2, filters = mapOf("action" to "dismiss"))
        val first = repository.load(q)
        assertEquals(expected.take(2), first.result.events.map { it.eventId })
        assertNotNull(first.localCursor)
        val second = repository.load(q, first.localCursor)
        assertEquals(expected.drop(2).take(2), second.result.events.map { it.eventId })
        val third = repository.load(q, second.localCursor)
        assertEquals(expected.takeLast(1), third.result.events.map { it.eventId })
        assertNull(third.localCursor)
        val all = (first.result.events + second.result.events + third.result.events).map { it.eventId }
        assertEquals(expected, all)
        assertEquals(all.size, all.toSet().size)
    }

    @Test fun legacyHistoryFiltersAndSearchBeforeLimitAcrossSparseChunks() {
        val expected = mutableListOf<String>()
        repeat(380) { index ->
            val match = index in setOf(0, 110, 220)
            val id = history(if (match) "EDITED" else "CREATED", if (match) "target history" else "noise", 4_000L + index / 2)
            if (match) expected.add(0, id)
        }
        val repository = ActivityRepository(app, null)
        val q = query(limit = 2, search = "target", filters = mapOf("action" to "edit,cancel"))
        val first = repository.load(q)
        assertEquals(expected.take(2), first.result.events.map { it.eventId })
        val second = repository.load(q, first.localCursor)
        assertEquals(expected.takeLast(1), second.result.events.map { it.eventId })
        assertNull(second.localCursor)
        assertFalse(second.result.truncated)
    }

    @Test fun exhaustedSourceStaysExhaustedWhileOtherSourceContinues() {
        alarm("only-native")
        val native = lifecycle("only-native", "DISMISSED", 5_000)
        val legacy = (1..3).map { history("EDITED", "legacy", 6_000) }.reversed()
        val repo = ActivityRepository(app, null)
        val q = query(limit = 1, filters = mapOf("action" to "dismiss,edit"))
        val first = repo.load(q)
        assertEquals(listOf(legacy[0], native), first.result.events.map { it.eventId })
        val second = repo.load(q, first.localCursor)
        assertEquals(listOf(legacy[1]), second.result.events.map { it.eventId })
        val third = repo.load(q, second.localCursor)
        assertEquals(listOf(legacy[2]), third.result.events.map { it.eventId })
        assertNull(third.localCursor)
        assertEquals(4, (first.result.events + second.result.events + third.result.events).map { it.eventId }.toSet().size)
    }

    @Test fun localCacheAndRemoteAgreeOnSnoozeOrDismissAndHighWithSearch() {
        val remote = listOf(
            "hs" to ("snooze" to "urgent"), "hd" to ("dismiss" to "urgent"),
            "ld" to ("dismiss" to "gentle"), "hf" to ("fire" to "urgent")
        ).map { (id, pair) ->
            alarm(id, "target $id", if (pair.second == "urgent") AlarmMode.LOUD else AlarmMode.GENTLE)
            lifecycle(id, when (pair.first) { "snooze" -> "SNOOZED"; "dismiss" -> "DISMISSED"; else -> "FIRED" }, 5_000)
            ActivityEvent("remote:$id", entityId = id, happenedAtEpochMs = 5_000, action = pair.first, provenance = ActivityProvenance.PHONE_OBSERVED,
                source = ActivitySource.WORKER, sourceValue = "alarm_history", title = "target $id", alertPolicy = pair.second)
        }
        var lastWire = emptyMap<String, String>()
        val transport = object : BridgeTransport {
            override fun fetchDesired() = emptyList<DesiredAlarmSnapshot>()
            override fun uploadReport(report: DeviceReportEnvelope) = Unit
            override fun fetchActivity(query: Map<String, String>): String {
                lastWire = query
                val selected = remote.filter { e ->
                    (query["action"]?.split(',')?.contains(e.action) ?: true) &&
                        (query["alert_policy"]?.split(',')?.contains(e.alertPolicy) ?: true) &&
                        (query["search"]?.let { e.title.orEmpty().contains(it, true) } ?: true)
                }
                return JSONObject().put("events", JSONArray(selected.map { it.toJson() })).put("scanned", selected.size)
                    .put("coverage", JSONObject().put("status", "available").put("lifecycle", "available").put("mutations", "available")).toString()
            }
        }
        val online = ActivityRepository(app, transport)
        online.load(query()) // Cache includes non-matching rows too.
        val q = query(search = " target ", filters = mapOf("action" to "snooze,dismiss", "delivery" to "high"))
        val result = online.load(q).result.events
        assertEquals("dismiss,snooze", lastWire["action"])
        assertEquals("urgent", lastWire["alert_policy"])
        val expected = setOf("hs", "hd")
        assertEquals(expected, result.filter { it.source == ActivitySource.PHONE }.map { it.entityId }.toSet())
        assertEquals(expected, result.filter { it.source == ActivitySource.WORKER }.map { it.entityId }.toSet())
        val offline = ActivityRepository(app, null).load(q).result.events
        assertEquals(expected, offline.filter { it.source == ActivitySource.PHONE }.map { it.entityId }.toSet())
        assertEquals(expected, offline.filter { it.source == ActivitySource.WORKER }.map { it.entityId }.toSet())
    }

    @Test fun lifecycleScanCapIsPartialAndResumableInsteadOfExhausted() {
        alarm("cap")
        val expected = lifecycle("cap", "DISMISSED", 2_000)
        repeat(2_100) { lifecycle("cap", "FIRED", 3_000L + it) }
        val repo = ActivityRepository(app, null)
        val q = query(filters = mapOf("action" to "dismiss"))
        val first = repo.load(q)
        assertTrue(first.result.events.isEmpty())
        assertEquals(2_000, first.result.scanned)
        assertTrue(first.result.truncated)
        assertEquals("partial", first.result.coverage.status)
        assertTrue(first.result.coverage.reason.orEmpty().contains("scan limit"))
        assertTrue(first.result.error.orEmpty().contains("scan limit"))
        assertNotNull(first.localCursor)
        val next = repo.load(q, first.localCursor)
        assertEquals(listOf(expected), next.result.events.map { it.eventId })
        assertNull(next.localCursor)
    }

    @Test fun historyScanCapIsPartialAndResumableInsteadOfExhausted() {
        val expected = history("EDITED", "target", 2_000)
        repeat(2_100) { history("CREATED", "noise", 3_000L + it) }
        val repo = ActivityRepository(app, null)
        val q = query(filters = mapOf("action" to "edit"))
        val first = repo.load(q)
        assertTrue(first.result.truncated)
        assertEquals(2_000, first.result.scanned)
        assertNotNull(first.localCursor)
        val next = repo.load(q, first.localCursor)
        assertEquals(listOf(expected), next.result.events.map { it.eventId })
        assertNull(next.localCursor)
    }
}
