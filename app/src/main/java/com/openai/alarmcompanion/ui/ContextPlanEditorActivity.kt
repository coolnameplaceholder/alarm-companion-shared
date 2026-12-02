package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors

/** Intention-first editor. Technical escape hatches stay behind Advanced. */
class ContextPlanEditorActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var root: LinearLayout
    private lateinit var titleField: EditText
    private lateinit var notesField: EditText
    private lateinit var timezoneField: EditText
    private lateinit var delivery: Spinner
    private var executionChoice: Spinner? = null
    private var executionHint: TextView? = null
    private lateinit var stages: LinearLayout
    private val forms = mutableListOf<StageForm>()
    private var planId: String? = null
    private var revision: Long? = null
    private var previous: JSONObject? = null
    private var advancedInitially = false
    private var saving = false
    private val saveRetry = ContextMutationRetry()
    private lateinit var saveButton: Button
    private var selectedIntention = ContextIntention.WALK
    private val places get() = ConditionalRuntime.store(this).places().distinctBy { it.getString("place_id") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        planId = intent.getStringExtra("plan_id")
        val stored = planId?.let { ConditionalRuntime.store(this).get(it) }
        revision = stored?.revision
        previous = savedInstanceState?.getString("draft")?.let(::JSONObject) ?: stored?.let { JSONObject(it.definitionJson) }
        selectedIntention = previous?.optJSONArray("stages")?.optJSONObject(0)?.optJSONObject("condition")?.let(ContextIntention::fromCondition) ?: ContextIntention.WALK
        if (previous == null) showIntentions() else renderEditor()
    }
    override fun onDestroy() { executor.shutdownNow(); super.onDestroy() }
    override fun onSaveInstanceState(outState: Bundle) {
        if (::titleField.isInitialized) runCatching { buildDefinition() }.getOrNull()?.let { outState.putString("draft", it.toString()) }
        super.onSaveInstanceState(outState)
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(24)) }
    private fun text(value: String, size: Float = 15f) = TextView(this).apply { text = value; textSize = size; setPadding(0, dp(8), 0, dp(5)) }
    private fun button(value: String, clicked: () -> Unit) = Button(this).apply { text = value; isAllCaps = false; minHeight = dp(48); setOnClickListener { clicked() } }
    private fun input(hint: String, value: String = "", multiline: Boolean = false) = EditText(this).apply { this.hint = hint; setText(value); setSingleLine(!multiline); if (multiline) minLines = 3 }
    private fun spinner(values: List<String>, selected: Int = 0) = Spinner(this).apply { adapter = ArrayAdapter(this@ContextPlanEditorActivity, android.R.layout.simple_spinner_dropdown_item, values); setSelection(selected.coerceIn(0, values.lastIndex)) }
    private fun field(parent: LinearLayout, caption: String, view: View) { parent.addView(text(caption)); parent.addView(view) }
    private fun page(layout: LinearLayout) { setContentView(ScrollView(this).apply { addView(layout) }) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun showIntentions() {
        val screen = column()
        screen.addView(text("Remind me when…", 28f))
        screen.addView(text("Choose what you want to wait for."))
        ContextIntention.entries.forEach { intention -> screen.addView(button(intention.label) { selectedIntention = intention; renderEditor() }) }
        screen.addView(button("Advanced") { advancedInitially = true; renderEditor() })
        page(screen)
    }
    private fun renderEditor() {
        forms.clear()
        root = column()
        root.addView(text(if (planId == null) "Remind me when…" else "Edit waiting reminder", 26f))
        val outputAvailable = com.openai.alarmcompanion.core.context.ContextOutputRelease.gate().enabled()
        root.addView(text(if (outputAvailable)
            "Choose what to wait for. Supported alarms use the normal Snooze and Dismiss controls. Condition tests give one brief vibration only."
            else "Silent simulation: saves a detection without making an alarm. “Test this condition” on the waiting card gives one brief vibration."))
        titleField = input("What should I remind you about?", previous?.optString("label").orEmpty())
        field(root, "Reminder", titleField)
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        notesField = input("Optional details", previous?.optString("notes")?.takeUnless { previous?.isNull("notes") == true }.orEmpty(), true)
        field(details, "Details", notesField)
        root.addView(button("Details (optional)") { details.visibility = if (details.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        root.addView(details)
        stages = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; root.addView(stages)
        val oldStages = previous?.optJSONArray("stages")
        if (oldStages != null) for (i in 0 until oldStages.length()) addStage(oldStages.getJSONObject(i)) else addStage(null)
        executionChoice = if (outputAvailable) spinner(listOf("Alarm me", "Record only (no alarm)"),
            if (previous?.optString("mode") == "dry_run" || (previous == null && selectedIntention != ContextIntention.WALK)) 1 else 0)
            .also { field(root, "When detected", it) } else null
        executionHint = if (outputAvailable) text("").also { root.addView(it) } else null
        val advanced = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = if (advancedInitially) View.VISIBLE else View.GONE }
        timezoneField = input("Timezone", previous?.optString("timezone") ?: ZoneId.systemDefault().id)
        field(advanced, "Timezone (normally this phone’s timezone)", timezoneField)
        val oldDelivery = previous?.optJSONObject("delivery")
        val deliveryIndex = when { oldDelivery?.optBoolean("calendar_only") == true || oldDelivery?.optString("alert_policy") == "none" -> 3; oldDelivery?.optString("alert_policy") == "urgent" || oldDelivery?.optString("urgency") == "high" -> 2; oldDelivery?.optString("alert_policy") == "gentle" || oldDelivery?.optString("urgency") == "low" -> 1; else -> 0 }
        delivery = spinner(listOf("Vibration", "Low", "High", "Calendar only"), deliveryIndex)
        field(if (outputAvailable) root else advanced,
            if (outputAvailable) "Alarm delivery" else "Future delivery preference (live output remains disabled)", delivery)
        advanced.addView(button("Add a fallback condition") { if (forms.size < 8) addStage(null, fallback = true) else show("Use at most eight conditions.") })
        root.addView(button("Advanced") { advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        root.addView(advanced)
        saveButton = button("Save waiting reminder") { save() }
        root.addView(saveButton)
        page(root)
        refreshOutputHint()
    }
    private fun refreshOutputHint() {
        val hint = executionHint ?: return
        if (!::timezoneField.isInitialized || forms.isEmpty()) return
        val supported = runCatching {
            val definition = JSONObject().put("stages", JSONArray(forms.map { it.json() }))
            com.openai.alarmcompanion.core.context.ContextOutputRelease.gate().allowsDefinition(definition.toString())
        }.getOrDefault(false)
        hint.text = if (supported) "Alarm me is available for this selection. New place reminders start as Record only; choose Alarm me to enable vibration or your selected delivery."
            else "Alarm me is not available for this selection. Choose Record only, or select an approved place and Any time. First or steady walking also supports Any time."
    }
    private fun addStage(old: JSONObject?, fallback: Boolean = false) { val form = StageForm(old, fallback); forms += form; stages.addView(form.box); refreshOutputHint() }
    private inner class StageForm(val old: JSONObject?, fallback: Boolean) {
        val box = LinearLayout(this@ContextPlanEditorActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(14), 0, dp(14)) }
        private val stableId = old?.optString("stage_id")?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        private val oldCondition = old?.optJSONObject("condition")
        private val oldWindow = old?.optJSONObject("windows")
        private var intention = oldCondition?.let(ContextIntention::fromCondition) ?: selectedIntention
        private val intentionChoice = spinner(ContextIntention.entries.map { it.label }, intention.ordinal)
        private val walkingBox = LinearLayout(this@ContextPlanEditorActivity).apply { orientation = LinearLayout.VERTICAL }
        private val walkingChoice = spinner(listOf("First walking detected", "Steady walking (about a minute)"), if (oldCondition?.optString("kind") == "sustained_activity") 1 else 0)
        private val placeBox = LinearLayout(this@ContextPlanEditorActivity).apply { orientation = LinearLayout.VERTICAL }
        private lateinit var placeChoice: Spinner
        private var placeOptions = emptyList<JSONObject>()
        private var placeId = oldCondition?.optString(if (intention == ContextIntention.LEAVE_HOME) "property" else "place")?.takeIf(String::isNotBlank)
        private val timeBox = LinearLayout(this@ContextPlanEditorActivity).apply { orientation = LinearLayout.VERTICAL }
        private val windowChoice = spinner(listOf("Any time", "On a day", "Repeating time window"), when (oldWindow?.optString("kind")) { "once" -> 1; "recurring" -> 2; else -> if (fallback) 1 else 0 })
        private var day = runCatching { LocalDate.parse(oldWindow?.optString("date")?.takeIf(String::isNotBlank) ?: oldWindow?.optString("start_date")) }.getOrNull() ?: LocalDate.now()
        private var start = runCatching { LocalTime.parse(oldWindow?.optString("start")) }.getOrNull() ?: LocalTime.of(10, 0)
        private var end = runCatching { LocalTime.parse(oldWindow?.optString("end")) }.getOrNull() ?: LocalTime.of(13, 0)
        private var repeatKind = oldWindow?.optJSONObject("recurrence")?.optString("kind") ?: "daily"
        private val weekdays = oldWindow?.optJSONObject("recurrence")?.optJSONArray("weekdays")?.let { a -> (0 until a.length()).map { a.getInt(it) }.toMutableSet() } ?: mutableSetOf(day.dayOfWeek.value)
        private var occurrences = oldWindow?.optInt("max_occurrences", 3)?.coerceIn(1, 3660) ?: 3
        private var finite = oldWindow?.has("max_occurrences") ?: fallback
        private var endDate = oldWindow?.optString("end_date")?.takeIf { it.isNotBlank() && it != "null" }?.let(LocalDate::parse)
        private val expiry = input("Optional expiry instant", old?.optString("expires_at").orEmpty())
        private val already = CheckBox(this@ContextPlanEditorActivity).apply { text = "Include being here already when this condition starts"; isChecked = oldCondition?.optBoolean("allow_already_inside", false) ?: false }
        private val roadOptions = places.filter { it.optString("category") == "road" }
        private val roadChoice: Spinner
        private val startOffset = input("Optional explicit UTC offset", oldWindow?.optString("start_offset").orEmpty())
        private val endOffset = input("Optional explicit UTC offset", oldWindow?.optString("end_offset").orEmpty())
        private val stageAdvanced = LinearLayout(this@ContextPlanEditorActivity).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        init {
            box.addView(text(if (forms.isEmpty()) "Waiting for" else "If the earlier condition is missed, wait for", 18f))
            box.addView(intentionChoice)
            field(walkingBox, "Walking detection", walkingChoice)
            walkingBox.addView(text("First detection needs three close-together steps or Android recognizing walking. No minute-long walk is needed. A quiet monitoring notification stays visible while this option is waiting."))
            box.addView(walkingBox)
            box.addView(placeBox)
            box.addView(text("When")); box.addView(windowChoice); box.addView(timeBox)
            roadChoice = spinner(listOf("No additional road boundary") + roadOptions.map { it.optString("alias").replaceFirstChar { c -> c.uppercase() } }, roadOptions.indexOfFirst { it.optString("place_id") == oldCondition?.optString("road_exit") } + 1)
            stageAdvanced.addView(already)
            field(stageAdvanced, "Road boundary for leaving in a vehicle", roadChoice)
            field(stageAdvanced, "Expiry before moving to another condition (ISO instant)", expiry)
            field(stageAdvanced, "Start offset on an ambiguous clock change", startOffset)
            field(stageAdvanced, "End offset on an ambiguous clock change", endOffset)
            box.addView(button("More condition options") { stageAdvanced.visibility = if (stageAdvanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
            box.addView(stageAdvanced)
            if (old != null || fallback) box.addView(button("Remove condition") { if (forms.size > 1) { forms.remove(this@StageForm); stages.removeView(box); refreshOutputHint() } })
            intentionChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { intention = ContextIntention.entries[position]; renderPlaces() }
            }
            windowChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { renderWindow() }
            }
            already.setOnCheckedChangeListener { _, _ -> refreshOutputHint() }
            walkingChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) { refreshOutputHint() }
            }
            renderPlaces(); renderWindow()
        }
        private fun renderPlaces() {
            placeBox.removeAllViews()
            walkingBox.visibility = if (intention == ContextIntention.WALK) View.VISIBLE else View.GONE
            if (intention == ContextIntention.WALK) { refreshOutputHint(); return }
            placeOptions = places.filter { intention != ContextIntention.LEAVE_HOME || it.optString("category") == "property" }
            placeChoice = spinner(listOf("Choose a saved place") + placeOptions.map { it.optString("alias").replaceFirstChar { c -> c.uppercase() } }, placeOptions.indexOfFirst { it.optString("place_id") == placeId } + 1)
            field(placeBox, if (intention == ContextIntention.LEAVE_HOME) "Home / property" else "Saved place", placeChoice)
            placeBox.addView(button("Use my current location / save a place") { startActivity(Intent(this@ContextPlanEditorActivity, ContextPlacesActivity::class.java).putExtra("create_place", true).putExtra("place_name", if (intention == ContextIntention.LEAVE_HOME) "Home" else "")) })
            placeChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    placeId = placeOptions.getOrNull(position - 1)?.optString("place_id")
                    refreshOutputHint()
                }
            }
            if (intention == ContextIntention.LEAVE) placeBox.addView(text("Waits for your next departure across the saved place boundary, including walking. Being outside already does not count."))
            if (intention == ContextIntention.LEAVE_HOME) placeBox.addView(text("Waits for leaving the area and sustained vehicle travel. Includes travel as a passenger; walking to the road or moving a car nearby is not enough."))
            if (intention == ContextIntention.ARRIVE) placeBox.addView(text("Waits for your next arrival after this condition starts. Being here already does not count unless you choose it in More condition options."))
        }
        fun refreshPlaces() { if (::placeChoice.isInitialized && placeChoice.selectedItemPosition > 0) placeId = placeOptions.getOrNull(placeChoice.selectedItemPosition - 1)?.optString("place_id"); renderPlaces() }
        private fun pickDay(initial: LocalDate, done: (LocalDate) -> Unit) = DatePickerDialog(this@ContextPlanEditorActivity, { _, y, m, d -> val selected = LocalDate.of(y, m + 1, d); if (selected != initial) { startOffset.setText(""); endOffset.setText("") }; done(selected); renderWindow() }, initial.year, initial.monthValue - 1, initial.dayOfMonth).show()
        private fun pickTime(initial: LocalTime, done: (LocalTime) -> Unit) = TimePickerDialog(this@ContextPlanEditorActivity, { _, hour, minute -> val selected = LocalTime.of(hour, minute); if (selected != initial) { startOffset.setText(""); endOffset.setText("") }; done(selected); renderWindow() }, initial.hour, initial.minute, android.text.format.DateFormat.is24HourFormat(this@ContextPlanEditorActivity)).show()
        private fun renderWindow() {
            refreshOutputHint()
            timeBox.removeAllViews()
            if (windowChoice.selectedItemPosition == 0) return
            val timeFormat = DateTimeFormatter.ofPattern(if (android.text.format.DateFormat.is24HourFormat(this@ContextPlanEditorActivity)) "HH:mm" else "h:mm a")
            timeBox.addView(button(day.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy"))) { pickDay(day) { day = it } })
            timeBox.addView(button("From ${start.format(timeFormat)}") { pickTime(start) { start = it } })
            timeBox.addView(button("Until ${end.format(timeFormat)}${if (end <= start) " (next day)" else ""}") { pickTime(end) { end = it } })
            val zone = if (::timezoneField.isInitialized) timezoneField.text.toString() else ZoneId.systemDefault().id
            timeBox.addView(text("Times use ${java.util.TimeZone.getTimeZone(zone).getDisplayName(false, java.util.TimeZone.SHORT)}."))
            if (windowChoice.selectedItemPosition != 2) return
            timeBox.addView(button("Repeats: ${when (repeatKind) { "weekdays" -> "Weekdays"; "weekly" -> "Selected weekdays"; "daily" -> "Every day"; else -> "Saved custom repeat" }}") {
                AlertDialog.Builder(this@ContextPlanEditorActivity).setTitle("Repeat").setItems(arrayOf("Every day", "Weekdays", "Selected weekdays")) { _, i -> repeatKind = listOf("daily", "weekdays", "weekly")[i]; renderWindow() }.show()
            })
            if (repeatKind == "weekly") timeBox.addView(button("Days: ${weekdays.sorted().joinToString { java.time.DayOfWeek.of(it).getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()) }}") {
                val labels = (1..7).map { java.time.DayOfWeek.of(it).getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault()) }.toTypedArray()
                val selected = weekdays.toMutableSet()
                AlertDialog.Builder(this@ContextPlanEditorActivity).setTitle("Repeat on").setMultiChoiceItems(labels, (1..7).map { it in selected }.toBooleanArray()) { _, i, checked -> if (checked) selected += i + 1 else selected -= i + 1 }
                    .setPositiveButton("Done") { _, _ -> if (selected.isNotEmpty()) { weekdays.clear(); weekdays.addAll(selected); renderWindow() } else show("Choose at least one day.") }.setNegativeButton("Cancel", null).show()
            })
            timeBox.addView(button(if (endDate != null) "Repeat until ${endDate}" else if (finite) "Try $occurrences time windows" else "Keep repeating until detected") {
                AlertDialog.Builder(this@ContextPlanEditorActivity).setTitle("Stop repeating").setItems(arrayOf("When detected", "After a number of time windows", "On a date")) { _, i -> when (i) {
                    0 -> { finite = false; endDate = null; renderWindow() }
                    1 -> { val count = input("Number of time windows", occurrences.toString()).apply { inputType = InputType.TYPE_CLASS_NUMBER }; AlertDialog.Builder(this@ContextPlanEditorActivity).setTitle("Try how many windows?").setView(count).setPositiveButton("Done") { _, _ -> val n = count.text.toString().toIntOrNull(); if (n != null && n in 1..3660) { occurrences = n; finite = true; endDate = null; renderWindow() } else show("Choose 1 to 3,660 windows.") }.setNegativeButton("Cancel", null).show() }
                    2 -> pickDay(endDate ?: day.plusDays(7)) { endDate = it; finite = false }
                } }.show()
            })
        }
        fun json(): JSONObject {
            val selectedPlace = if (intention == ContextIntention.WALK) null else placeOptions.getOrNull(placeChoice.selectedItemPosition - 1)?.optString("place_id")
            val zone = timezoneField.text.toString().trim()
            val window = when (windowChoice.selectedItemPosition) {
                1 -> ContextConsumerModels.onceWindow(day, start, end, zone).apply {
                    if (startOffset.text.isNotBlank()) put("start_offset", startOffset.text.toString().trim())
                    if (endOffset.text.isNotBlank()) put("end_offset", endOffset.text.toString().trim())
                }
                2 -> JSONObject().put("kind", "recurring").put("start_date", day.toString()).put("start", start.toString()).put("end", end.toString())
                    .put("recurrence", ContextConsumerModels.recurrence(repeatKind, weekdays, oldWindow?.optJSONObject("recurrence")))
                    .put("dst", oldWindow?.optJSONObject("dst")?.let { JSONObject(it.toString()) } ?: JSONObject().put("gap", "skip_occurrence").put("overlap", "earlier_offset"))
                    .apply { if (endDate != null) put("end_date", endDate.toString()) else if (finite) put("max_occurrences", occurrences) }
                else -> JSONObject().put("kind", "always")
            }
            return ContextConsumerModels.stage(intention, selectedPlace, old, window, firstWalking = walkingChoice.selectedItemPosition == 0).apply {
                put("stage_id", stableId)
                remove("expires_at"); if (expiry.text.isNotBlank()) put("expires_at", expiry.text.toString().trim())
                val c = getJSONObject("condition")
                if (intention == ContextIntention.ARRIVE) c.put("allow_already_inside", already.isChecked)
                if (intention == ContextIntention.LEAVE_HOME) {
                    c.remove("road_exit")
                    roadOptions.getOrNull(roadChoice.selectedItemPosition - 1)?.let { c.put("road_exit", it.getString("place_id")) }
                }
            }
        }
    }
    override fun onResume() { super.onResume(); forms.forEach { it.refreshPlaces() } }
    private fun buildDefinition(): JSONObject {
        val chosenDelivery = when (delivery.selectedItemPosition) { 1 -> JSONObject().put("urgency", "low"); 2 -> JSONObject().put("urgency", "high"); 3 -> JSONObject().put("calendar_only", true); else -> JSONObject().put("urgency", "no_urgency") }
        val stages = forms.map { it.json() }
        stages.dropLast(1).forEach { stage -> val w = stage.getJSONObject("windows"); require((w.optString("kind") != "always" || stage.has("expires_at")) && (w.optString("kind") != "recurring" || w.has("max_occurrences") || w.has("end_date"))) { "Give each earlier condition an end time so the next one can start." } }
        val mode = executionChoice?.let { if (it.selectedItemPosition == 0) "live" else "dry_run" }
            ?: previous?.optString("mode", "dry_run") ?: "dry_run"
        return ContextConsumerModels.definition(titleField.text.toString(), notesField.text.toString(), stages, previous, timezoneField.text.toString().trim(), chosenDelivery, mode).also {
            if (mode == "live" && executionChoice != null) require(com.openai.alarmcompanion.core.context.ContextOutputRelease.gate().allowsDefinition(it.toString())) {
                "Alarm me is not available for this condition and place. Choose Record only, or an approved place with Any time. First or steady walking also supports Any time."
            }
        }
    }
    private fun save() {
        if (saving) return
        val result = runCatching { buildDefinition() }
        if (result.isFailure) { show(result.exceptionOrNull()?.message ?: "Check your reminder"); return }
        val request = JSONObject()
        if (planId == null) request.put("definition", result.getOrThrow()) else request.put("plan_id", planId).put("expected_revision", revision).put("patch", result.getOrThrow())
        saving = true; saveButton.isEnabled = false
        executor.execute {
            val response = runCatching { ServiceLocator.bridgeTransport(this)?.mutateConditional(if (planId == null) "create" else "update", saveRetry.request(request)) ?: error("Pair this phone before saving a reminder") }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    if (response.isSuccess) ReconciliationRuntime.requestAsync(applicationContext, ReconcileTrigger.MANUAL)
                    return@runOnUiThread
                }
                if (response.isSuccess) { ReconciliationRuntime.requestAsync(this, ReconcileTrigger.MANUAL); Toast.makeText(this,
                    if (result.getOrThrow().optString("mode") == "live") "Saved. Syncing the alarm; check its waiting card for readiness."
                    else "Saved. Syncing the waiting reminder; no alarm output.", Toast.LENGTH_LONG).show(); finish() } else { saving = false; saveButton.isEnabled = true; show(ContextConsumerModels.saveError(response.exceptionOrNull(), "Could not save this reminder.")) } }
        }
    }
    private fun show(message: String) = AlertDialog.Builder(this).setMessage(message).setPositiveButton("OK", null).show()
}
