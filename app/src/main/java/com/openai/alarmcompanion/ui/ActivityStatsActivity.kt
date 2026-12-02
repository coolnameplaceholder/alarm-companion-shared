package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.openai.alarmcompanion.ServiceLocator
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

class ActivityStatsActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var repository: ActivityRepository
    private lateinit var body: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var prefs: android.content.SharedPreferences
    private var selectedTab = Tab.ACTIVITY
    private var rangeFrom: Long = 0
    private var rangeTo: Long = 0
    private var rangeDays = 30
    private var filters = linkedMapOf<String, String>()
    private var visibleFilters = ActivityFilterPresentation.defaults.toSet()
    private val events = mutableListOf<ActivityEvent>()
    private var workerCursor: String? = null
    private var localCursor: LocalActivityCursor? = null
    private var canLoadMore = false
    private var pageIndex = 0
    private var stale = false
    private var feedCoverage = ActivityCoverage()
    private var stats: ActivityStats? = null
    private var statsError: String? = null
    private var lastSuccessfulQueryKey: String? = null
    private var lastStatsQueryKey: String? = null
    private var showMoreStats = false
    private var busy = false
    private var firstCustomDate: LocalDate? = null

    private enum class Tab { ACTIVITY, STATS }
    private val zone get() = ZoneId.systemDefault()
    private val timestamp = DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("activity_stats_preferences_v1", MODE_PRIVATE)
        repository = ActivityRepository(this, ServiceLocator.bridgeTransport(this))
        visibleFilters = ActivityFilterPresentation.visible(if (prefs.contains("visible_filters")) prefs.getStringSet("visible_filters", emptySet()) else null)
        runCatching { org.json.JSONObject(prefs.getString("filter_values", "{}") ?: "{}") }.getOrNull()?.let { saved ->
            ActivityFilterPresentation.dimensions.keys.forEach { key ->
                val value = saved.optString(key).take(200)
                if (value.isNotBlank() && ActivityFilterPolicy.isValidSelection(key, value)) filters[key] = value
            }
        }
        rangeDays = prefs.getInt("range_days", 30).coerceIn(1, 366)
        val savedFrom = prefs.getLong("range_from", -1L); val savedTo = prefs.getLong("range_to", -1L)
        if (savedFrom >= 0 && savedTo >= savedFrom && savedTo - savedFrom <= 366L * 86_400_000L) { rangeFrom = savedFrom; rangeTo = savedTo }
        else setRangeDays(rangeDays)
        render(); refresh(reset = true)
    }

    override fun onDestroy() { io.shutdownNow(); super.onDestroy() }

    private fun render() {
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(24)); setBackgroundColor(Color.rgb(246, 247, 250)) }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(body) }
        setContentView(scroll)
        body.addView(label("Activity", 28, true))
        body.addView(label("A private timeline of accepted changes and observed phone events.", 14, false))
        body.addView(row {
            addView(button("Timeline", selectedTab == Tab.ACTIVITY) { selectedTab = Tab.ACTIVITY; render(); refresh(reset = true) }, weight = 1f)
            addView(button("Stats", selectedTab == Tab.STATS) { selectedTab = Tab.STATS; render(); refresh(reset = true) }, weight = 1f)
        })
        if (selectedTab == Tab.ACTIVITY) renderTimeline() else renderStats()
    }

    private fun renderTimeline() {
        body.addView(row {
            addView(button(rangeLabel(), false) { chooseRange() }, weight = 1f)
            addView(button("Filters${ActivityFilterPresentation.active(filters).size.takeIf { it > 0 }?.let { " · $it" }.orEmpty()}") { showFilters() }, weight = 1f)
        })
        body.addView(label(ActivityFilterPresentation.summary(filters, visibleFilters), 13, false))
        if ("search" in visibleFilters) {
            searchInput = EditText(this).apply {
                hint = "Search activity"; setSingleLine(true); setText(this@ActivityStatsActivity.filters["search"] ?: ""); contentDescription = "Search activity text"
            }
            body.addView(searchInput, LinearLayout.LayoutParams(-1, dp(54)))
            body.addView(button("Search", true) { val value = searchInput.text.toString().trim().take(200); if (value.isBlank()) filters.remove("search") else filters["search"] = value; refresh(reset = true) })
        }
        body.addView(label(ActivityStatsPolicy.coverageLabel(feedCoverage, stale), 13, false).apply { setPadding(0, dp(8), 0, dp(8)) })
        if (stale) body.addView(label("Saved rows remain visible. ${statsError.orEmpty()}", 13, false))
        if (busy && events.isEmpty()) body.addView(label("Loading activity…", 16, false))
        if (events.isEmpty() && !busy) body.addView(label(if (canLoadMore) "No matching activity found yet. Load more to continue." else if (!feedCoverage.isAvailable) "No activity is available for this range." else "No matching activity in this range.", 16, false))
        val start = pageIndex * 50
        events.drop(start).take(50).forEach { event -> body.addView(eventCard(event)) }
        if (pageIndex > 0 || events.size > start + 50 || canLoadMore) body.addView(row {
            if (pageIndex > 0) addView(button("Previous", false) { pageIndex--; render() }, weight = 1f)
            if (events.size > start + 50) addView(button("Next page", true) { pageIndex++; render() }, weight = 1f)
            else if (canLoadMore) addView(button(if (busy) "Loading…" else "Load more", true) { if (!busy) refresh(reset = false) }, weight = 1f)
        })
    }

    private fun eventCard(event: ActivityEvent): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(13), dp(16), dp(13)); background = panel()
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(6), 0, dp(6)) }
        val title = event.title?.takeIf(String::isNotBlank) ?: "Untitled item"
        val action = event.action.replace('_', ' ').replaceFirstChar { it.uppercase() }
        addView(label("$action · $title", 17, true))
        val whenText = event.happenedAtEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).format(timestamp) } ?: "Time unknown"
        val provenance = event.provenance.wireValue.replace('_', ' ')
        val source = when (event.source) { ActivitySource.WORKER -> "Server activity"; ActivitySource.PHONE -> "This phone"; ActivitySource.LEGACY_CALENDAR_HISTORY -> "Legacy local history"; else -> "Source unknown" }
        val domainSource = event.sourceValue?.takeUnless { it in setOf("worker", "phone", "legacy_calendar_history", "unknown") }?.let { " · ${it.replace('_', ' ')}" }.orEmpty()
        addView(label("$whenText · $source$domainSource · $provenance", 12, false))
        if (event.action.equals("snooze", true) || event.action.equals("snoozed", true)) addView(label(ActivityStatsPolicy.snoozeLine(event, zone), 14, false))
        else if (!event.outcome.isNullOrBlank()) addView(label("Outcome: ${event.outcome}", 13, false))
        if (!event.coverageReason.isNullOrBlank()) addView(label("Coverage: ${event.coverageReason}", 12, false))
        isClickable = true; isFocusable = true; setOnClickListener { showDetail(event) }
        contentDescription = "$action, $title, $whenText, $source, $provenance. Open details."
    }

    private fun showDetail(event: ActivityEvent) {
        val whenText = event.happenedAtEpochMs?.let { Instant.ofEpochMilli(it).atZone(zone).format(timestamp) } ?: "Unknown"
        val lines = mutableListOf("${event.action.replace('_', ' ').replaceFirstChar { it.uppercase() }} · ${event.title ?: "Untitled item"}", "When: $whenText", "Evidence: ${event.provenance.wireValue}", "Source: ${event.source.name.lowercase().replace('_', ' ')}")
        event.titleSource.takeIf { it != "unknown" }?.let { lines += "Title: ${it.replace('_', ' ')}" }
        event.revision?.let { lines += "Revision: $it" }
        event.entityKind?.let { lines += "Type: $it" }
        event.alertPolicy?.let { lines += "Delivery: $it" }
        event.recurring?.let { lines += "Recurring: ${if (it) "Yes" else "No"}" }
        event.linked?.let { lines += "Calendar link: ${if (it) "Linked" else "Unlinked"}" }
        if (event.provenance == ActivityProvenance.ACCEPTED_MUTATION) {
            val deltas = ActivityStatsPolicy.mutationDeltaLines(event, zone)
            if (deltas.isNotEmpty()) lines += deltas else if (event.before == null && event.after == null) lines += "Limited historical detail · no structured snapshot available."
        }
        event.before?.get("summary")?.let { lines += "Before: $it" }
        event.after?.get("summary")?.let { lines += "After: $it" }
        if (event.action.equals("snooze", true) || event.action.equals("snoozed", true)) lines += ActivityStatsPolicy.snoozeLine(event, zone)
        event.coverageReason?.let { lines += "Coverage: $it" }
        AlertDialog.Builder(this).setTitle("Activity details").setMessage(lines.joinToString("\n\n")).setPositiveButton("Done", null).show()
    }

    private fun renderStats() {
        body.addView(row {
            addView(button(rangeLabel(), false) { chooseRange() }, weight = 1f)
            addView(button("Customize", false) { customizeStats() }, weight = 1f)
        })
        body.addView(label("Observed phone activity · ${rangeLabel()}", 15, true).apply { setPadding(0, dp(10), 0, dp(4)) })
        val status = when {
            statsError != null && stats?.coverage?.mutations == "unavailable" -> "Server stats unavailable; showing this phone's known observations only. ${stats?.coverage?.reason.orEmpty()}"
            statsError != null && stats != null -> "Showing saved stats; latest refresh failed: $statsError"
            statsError != null -> "Stats unavailable: $statsError"
            else -> ActivityStatsPolicy.coverageLabel(stats?.coverage ?: ActivityCoverage("unavailable"), stale)
        }
        body.addView(label(status, 13, false))
        val preference = loadMetricPreference()
        val chosen = preference.selected.ifEmpty { ActivityStatsPolicy.defaultMetrics.toSet() }
        preference.metricOrder.filter { it in chosen }.forEach { key ->
            val metric = stats?.metrics?.get(key)
            val value = ActivityStatsPolicy.metricDisplay(key, metric, stats?.coverage?.isAvailable == true, stats?.truncated == true)
            val footSummary = when {
                stats == null -> "No server aggregate available. Local observations remain in Activity."
                metric?.sampleN != null -> "Sample n=${metric.sampleN}${metric.numeratorN?.let { " · fired with snooze n=$it" } ?: ""}${metric.denominatorN?.let { " · denominator n=$it" } ?: ""}${metric.unknownN?.let { " · unknown n=$it" } ?: ""}${metric.incompleteN?.let { " · incomplete n=$it" } ?: ""}${metric.knownCountGap?.let { " · known count gap $it" } ?: ""}"
                metric?.denominatorN != null -> "Denominator n=${metric.denominatorN}"
                else -> "${metric?.coverage ?: "Coverage unknown"}"
            }
            val foot = metric?.let { "$footSummary · ${ActivityStatsPolicy.metricCoverageNote(key, it)}" } ?: footSummary
            body.addView(metricCard(ActivityStatsPolicy.metricLabel(key), value, foot))
        }
        if (stats?.truncated == true) body.addView(label("Stats sample was truncated; affected metrics are partial or unknown.", 13, false))
        body.addView(button(if (showMoreStats) "Less stats" else "More stats", false) { showMoreStats = !showMoreStats; render() })
        if (showMoreStats) renderMoreStats()
        if (busy && stats == null) body.addView(label("Loading stats…", 15, false))
        body.addView(button("Refresh stats", true) { refresh(reset = true) })
    }

    private fun renderMoreStats() {
        val value = stats
        body.addView(label("Breakdowns", 19, true).apply { setPadding(0, dp(12), 0, dp(4)) })
        fun section(title: String, values: Map<String, Long>) {
            body.addView(label(title, 15, true).apply { setPadding(0, dp(8), 0, dp(2)) })
            if (values.isEmpty()) body.addView(label("Unknown · no aggregate coverage", 13, false))
            else values.toSortedMap().forEach { (name, count) -> body.addView(label("${name.replace('_', ' ')} · $count observed", 14, false)) }
        }
        if (value == null) body.addView(label("Unknown · no Stats response", 14, false)) else {
            section("By delivery", value.byDelivery)
            section("By recurrence", value.byRecurrence)
            section("By type", value.byEntityKind)
            body.addView(label("Most snoozed occurrences", 15, true).apply { setPadding(0, dp(10), 0, dp(2)) })
            if (value.mostSnoozedOccurrences.isEmpty()) body.addView(label("Unknown · no ranked snooze evidence", 13, false))
            else value.mostSnoozedOccurrences.take(10).forEach { row -> body.addView(label("${row.title ?: "Untitled item"} · ${row.snoozeCount} observed snoozes", 14, false)) }
            body.addView(label("Day trends", 15, true).apply { setPadding(0, dp(10), 0, dp(2)) })
            if (value.dayTrends.isEmpty()) body.addView(label("Unknown · no trend coverage", 13, false))
            else value.dayTrends.takeLast(30).forEach { day -> body.addView(label("${day.date} · ${day.firings} fires · ${day.snoozes} snoozes · ${day.failures} failures · ${day.dismissals} dismissals", 13, false)) }
        }
    }

    private fun metricCard(title: String, value: String, foot: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(17), dp(15), dp(17), dp(15)); background = panel()
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(7), 0, dp(7)) }
        addView(label(title, 15, true)); addView(label(value, 29, true).apply { setPadding(0, dp(5), 0, dp(2)) }); addView(label(foot, 12, false))
    }

    private fun refresh(reset: Boolean) {
        prefs.edit().putString("filter_values", org.json.JSONObject(filters as Map<*, *>).toString()).apply()
        if (busy) return
        if (reset) { workerCursor = null; localCursor = null; canLoadMore = false; pageIndex = 0; stale = false }
        busy = true; render()
        val cursor = workerCursor
        val previousLocal = localCursor
        val query = query(cursor)
        io.execute {
            if (selectedTab == Tab.ACTIVITY) {
                val page = repository.load(query, previousLocal)
                runOnUiThread {
                    val currentKey = queryKey(query)
                    val sameQuery = currentKey == lastSuccessfulQueryKey
                    if (reset && (!page.result.stale || !sameQuery)) events.clear()
                    events += page.result.events
                    events.sortWith(compareByDescending<ActivityEvent> { it.happenedAtEpochMs ?: Long.MIN_VALUE }.thenByDescending { it.eventId })
                    events.distinctBy { it.eventId }.also { events.clear(); events.addAll(it) }
                    if (!reset && events.isNotEmpty()) pageIndex = (events.size - 1) / 50
                    workerCursor = page.result.nextCursor; localCursor = page.localCursor; canLoadMore = workerCursor != null || localCursor != null
                    feedCoverage = page.result.coverage; stale = page.result.stale; statsError = page.result.error
                    if (!page.result.stale) lastSuccessfulQueryKey = currentKey
                    busy = false; render()
                }
            } else {
                val (value, error) = repository.stats(query(null))
                runOnUiThread {
                    val currentKey = queryKey(query(null))
                    if (error == null && value != null) { stats = value; lastStatsQueryKey = currentKey }
                    else if (value != null && (stats == null || lastStatsQueryKey != currentKey)) { stats = value; lastStatsQueryKey = currentKey }
                    else if (lastStatsQueryKey != currentKey) stats = null
                    statsError = error; stale = error != null; busy = false; render()
                }
            }
        }
    }

    private fun query(cursor: String?): ActivityQuery = ActivityQuery(rangeFrom, rangeTo, 50, cursor, filters["search"].orEmpty(), filters - "search")
    private fun queryKey(query: ActivityQuery) = "${query.fromEpochMs}:${query.toEpochMs}:${query.search}:${query.filters.toSortedMap()}"

    private fun showFilters() {
        val keys = ActivityFilterPresentation.dimensions.keys.filter { it in visibleFilters }
        val labels = keys.map { key ->
            val count = ActivityFilterPolicy.selectedValues(key, filters[key]).size
            ActivityFilterPresentation.dimensions.getValue(key) + if (count == 0) "" else " · $count"
        } + "More filters${ActivityFilterPresentation.hiddenActive(filters, visibleFilters).size.takeIf { it > 0 }?.let { " · $it active" }.orEmpty()}" + "Choose visible filters"
        AlertDialog.Builder(this).setTitle("Filter activity")
            .setMessage(null)
            .setItems(labels.toTypedArray()) { _, index ->
                when (index) {
                    keys.size -> showMoreFilters()
                    keys.size + 1 -> chooseVisibleFilters()
                    else -> editFilter(keys[index])
                }
            }
            .setNeutralButton("Clear all") { _, _ -> filters.clear(); refresh(reset = true); showFilters() }
            .setNegativeButton("Done", null).show()
    }

    private fun showMoreFilters() {
        val keys = ActivityFilterPresentation.dimensions.keys.filter { it !in visibleFilters }
        if (keys.isEmpty()) { chooseVisibleFilters(); return }
        val labels = keys.map { key -> ActivityFilterPresentation.dimensions.getValue(key) + if (!filters[key].isNullOrBlank()) " · active" else "" }
        AlertDialog.Builder(this).setTitle("More filters").setItems(labels.toTypedArray()) { _, index -> editFilter(keys[index]) }
            .setNeutralButton("Choose visible filters") { _, _ -> chooseVisibleFilters() }.setNegativeButton("Back") { _, _ -> showFilters() }.show()
    }

    private fun chooseVisibleFilters() {
        val keys = ActivityFilterPresentation.dimensions.keys.toList()
        val selected = visibleFilters.toMutableSet()
        AlertDialog.Builder(this).setTitle("Choose visible filters")
            .setMultiChoiceItems(keys.map { ActivityFilterPresentation.dimensions.getValue(it) }.toTypedArray(), keys.map { it in selected }.toBooleanArray()) { _, index, checked ->
                if (checked) selected += keys[index] else selected -= keys[index]
            }.setPositiveButton("Done") { _, _ ->
                visibleFilters = selected.toSet(); prefs.edit().putStringSet("visible_filters", visibleFilters).apply(); render(); showFilters()
            }.setNeutralButton("Reset layout") { _, _ ->
                visibleFilters = ActivityFilterPresentation.defaults.toSet(); prefs.edit().putStringSet("visible_filters", visibleFilters).apply(); render(); showFilters()
            }.setNegativeButton("Back") { _, _ -> showFilters() }.show()
    }

    private fun editFilter(key: String) {
        val groupName = ActivityFilterPresentation.dimensions.getValue(key)
        val values = ActivityFilterPolicy.options[key].orEmpty()
        if (key == "item" || key == "search" || key == "series") {
            val field = EditText(this).apply { hint = when (key) { "item" -> "Item ID"; "series" -> "Series ID"; else -> "Search activity" }; setSingleLine(true); setText(this@ActivityStatsActivity.filters[key].orEmpty()) }
            AlertDialog.Builder(this).setTitle(groupName).setView(field).setPositiveButton("Apply") { _, _ ->
                val value = field.text.toString().trim().take(200)
                if (value.isBlank()) filters.remove(key) else filters[key] = value
                refresh(reset = true); showFilters()
            }.setNeutralButton("Clear") { _, _ -> filters.remove(key); refresh(reset = true); showFilters() }.setNegativeButton("Back") { _, _ -> showFilters() }.show()
        } else if (key == "time_range") {
            AlertDialog.Builder(this).setTitle("Time range").setItems(arrayOf("Today", "Last 7 days", "Last 30 days", "Custom dates")) { _, i ->
                filters.remove(key); when (i) { 0 -> setToday(); 1 -> setRangeDays(7); 2 -> setRangeDays(30); else -> chooseCustomRange() }; refresh(reset = true)
            }.setNegativeButton("Back") { _, _ -> showFilters() }.show()
        } else {
            val selected = ActivityFilterPolicy.selectedValues(key, filters[key]).toMutableSet()
            AlertDialog.Builder(this).setTitle(groupName).setMultiChoiceItems(values.map(::filterChoiceLabel).toTypedArray(), values.map { it in selected }.toBooleanArray()) { _, which, checked ->
                if (checked && selected.size < ActivityFilterPolicy.MAX_SELECTIONS) selected += values[which] else if (!checked) selected -= values[which]
            }.setPositiveButton("Apply") { _, _ ->
                val serialized = ActivityFilterPolicy.serializeSelection(key, selected)
                if (serialized.isBlank()) filters.remove(key) else filters[key] = serialized
                refresh(reset = true); showFilters()
            }.setNeutralButton("Clear this filter") { _, _ -> filters.remove(key); refresh(reset = true); showFilters() }
                .setNegativeButton("Back") { _, _ -> showFilters() }.show()
        }
    }

    private fun filterChoiceLabel(value: String): String = value.replace('_', ' ').replaceFirstChar { it.uppercase() }

    private fun chooseRange() {
        AlertDialog.Builder(this).setTitle("Activity range").setItems(arrayOf("Today", "Last 7 days", "Last 30 days", "Custom dates")) { _, which ->
            when (which) { 0 -> setToday(); 1 -> setRangeDays(7); 2 -> setRangeDays(30); else -> chooseCustomRange() }
            filters.remove("time_range"); refresh(reset = true)
        }.show()
    }

    private fun chooseCustomRange() {
        val now = LocalDate.now(zone); firstCustomDate = now.minusDays(6)
        pickDate(firstCustomDate!!) { start -> firstCustomDate = start; pickDate(maxOf(start, now)) { end ->
            val adjustedEnd = maxOf(start, end)
            val days = java.time.temporal.ChronoUnit.DAYS.between(start, adjustedEnd) + 1
            val candidateFrom = start.atStartOfDay(zone).toInstant().toEpochMilli()
            val candidateTo = adjustedEnd.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
            if (days > 366 || candidateTo - candidateFrom + 1 > 366L * 86_400_000L) {
                AlertDialog.Builder(this).setTitle("Range too large").setMessage("Choose no more than 366 days.").setPositiveButton("Done", null).show()
                return@pickDate
            }
            rangeFrom = candidateFrom; rangeTo = candidateTo
            rangeDays = days.toInt(); persistRange(); refresh(reset = true)
        } }
    }

    private fun pickDate(initial: LocalDate, done: (LocalDate) -> Unit) {
        DatePickerDialog(this, { _, y, m, d -> done(LocalDate.of(y, m + 1, d)) }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
    }

    private fun customizeStats() {
        val pref = loadMetricPreference(); val selected = pref.selected.toMutableSet()
        val labels = ActivityStatsPolicy.availableMetrics.map(ActivityStatsPolicy::metricLabel).toTypedArray()
        val checked = ActivityStatsPolicy.availableMetrics.map { it in selected }.toBooleanArray()
        AlertDialog.Builder(this).setTitle("Choose Stats cards").setMultiChoiceItems(labels, checked) { _, which, value ->
            val key = ActivityStatsPolicy.availableMetrics[which]; if (value) selected += key else selected -= key
        }.setPositiveButton("Save") { _, _ ->
            val order = pref.metricOrder.filter { it in selected } + ActivityStatsPolicy.availableMetrics.filter { it in selected && it !in pref.metricOrder }
            showMetricOrder(selected, order.toMutableList())
        }.setNeutralButton("Default cards") { _, _ ->
            prefs.edit().putStringSet("metrics", ActivityStatsPolicy.defaultMetrics.toSet()).putString("metric_order", ActivityStatsPolicy.defaultMetrics.joinToString(",")).apply(); render()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun showMetricOrder(selected: Set<String>, order: MutableList<String>) {
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)) }
        lateinit var dialog: AlertDialog
        fun redraw() {
            content.removeAllViews()
            order.forEachIndexed { index, key ->
                content.addView(row {
                    addView(label(ActivityStatsPolicy.metricLabel(key), 14, true), weight = 1f)
                    addView(button("↑", index > 0) { if (index > 0) { order.add(index - 1, order.removeAt(index)); redraw() } }, weight = .4f)
                    addView(button("↓", index < order.lastIndex) { if (index < order.lastIndex) { order.add(index + 1, order.removeAt(index)); redraw() } }, weight = .4f)
                })
            }
        }
        redraw()
        dialog = AlertDialog.Builder(this).setTitle("Order Stats cards").setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Save") { _, _ -> prefs.edit().putStringSet("metrics", selected).putString("metric_order", order.joinToString(",")).apply(); render() }
            .setNegativeButton("Cancel", null).create()
        dialog.show()
    }

    private fun loadMetricPreference(): ActivityStatsPreference {
        val selected = prefs.getStringSet("metrics", null)?.toSet() ?: ActivityStatsPolicy.defaultMetrics.toSet()
        val order = prefs.getString("metric_order", null)?.split(',')?.filter { it in ActivityStatsPolicy.availableMetrics }?.distinct().orEmpty()
        return ActivityStatsPreference((order + ActivityStatsPolicy.availableMetrics.filterNot { it in order }).filter { it in selected }, rangeDays, selected)
    }

    private fun setToday() {
        val today = LocalDate.now(zone); rangeFrom = today.atStartOfDay(zone).toInstant().toEpochMilli(); rangeTo = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1; rangeDays = 1; persistRange()
    }
    private fun setRangeDays(days: Int) {
        rangeDays = days.coerceIn(1, 366); val today = Instant.now().atZone(zone).toLocalDate()
        rangeTo = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        rangeFrom = today.minusDays(rangeDays.toLong() - 1).atStartOfDay(zone).toInstant().toEpochMilli()
        if (rangeTo - rangeFrom + 1 > 366L * 86_400_000L && rangeDays > 1) {
            rangeDays--; rangeFrom = today.minusDays(rangeDays.toLong() - 1).atStartOfDay(zone).toInstant().toEpochMilli()
        }
        persistRange()
    }
    private fun persistRange() { prefs.edit().putInt("range_days", rangeDays).putLong("range_from", rangeFrom).putLong("range_to", rangeTo).apply() }
    private fun rangeLabel(): String = if (rangeDays == 1) "Today" else "Last $rangeDays days"

    private fun label(value: String, size: Int, bold: Boolean) = TextView(this).apply { text = value; textSize = size.toFloat(); setTextColor(Color.rgb(38, 48, 64)); if (bold) setTypeface(typeface, Typeface.BOLD) }
    private fun button(value: String, selected: Boolean = false, action: () -> Unit) = Button(this).apply {
        text = value; isAllCaps = false; minHeight = dp(50); setTextColor(Color.rgb(30, 61, 51)); setBackgroundColor(if (selected) Color.rgb(218, 239, 227) else Color.WHITE); setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, -2).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) }
    }
    private fun row(content: LinearLayout.() -> Unit) = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; content() }
    private fun LinearLayout.addView(view: android.view.View, weight: Float) { addView(view, LinearLayout.LayoutParams(0, -2, weight)) }
    private fun panel() = android.graphics.drawable.GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(18).toFloat(); setStroke(dp(1), Color.rgb(229, 233, 239)) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
