package com.openai.alarmcompanion.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.platform.context.ContextConditionTest
import com.openai.alarmcompanion.platform.context.ContextStepSensor
import com.openai.alarmcompanion.platform.context.ContextDiagnostics
import com.openai.alarmcompanion.platform.context.ContextSensorRegistry
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executors

/** Live, privacy-bounded status explains a waiting condition without exposing implementation fields. */
class ContextPlansActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val cards = linkedMapOf<String, CardViews>()
    private var renderedIdentity: String? = null
    private val refresh = object : Runnable {
        override fun run() { updateDiagnostics(); handler.postDelayed(this, 1_000) }
    }
    private data class CardViews(val status: TextView, val observation: TextView, val progress: TextView, val outcome: TextView, val test: Button?, val pause: Button?, val retry: Button?)
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); render() }
    override fun onResume() { super.onResume(); render(); handler.removeCallbacks(refresh); handler.post(refresh) }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }
    override fun onDestroy() { handler.removeCallbacks(refresh); executor.shutdownNow(); super.onDestroy() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float = 15f) = TextView(this).apply { text = value; textSize = size; setPadding(0, dp(6), 0, dp(4)) }
    private fun button(value: String, action: () -> Unit) = Button(this).apply { text = value; isAllCaps = false; minHeight = dp(48); setOnClickListener { action() } }
    private fun visiblePlans() = ContextRoutinePresentation.visible(ConditionalRuntime.store(this).all(), System.currentTimeMillis())
    private fun identity() = visiblePlans().joinToString("|") { "${it.planId}:${it.revision}:${it.consumed}:${it.canceled}:${it.cursor.stageOrdinal}:${it.cursor.state}" }
    private fun render() {
        renderedIdentity = identity(); cards.clear()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(20)) }
        root.addView(text("Waiting reminders", 27f))
        root.addView(button("Remind me when…") { startActivity(Intent(this, ContextPlanEditorActivity::class.java)) })
        root.addView(text(if (com.openai.alarmcompanion.core.context.ContextOutputRelease.gate().enabled())
            "Walking alarms use the normal alarm delivery. Silent simulation records detections. “Test this condition” gives one brief vibration only."
            else "Live contextual alarms are disabled. Silent simulation records detections. “Test this condition” gives one brief vibration only."))
        root.addView(button("Saved places and sensing") { startActivity(Intent(this, ContextPlacesActivity::class.java)) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val plans = visiblePlans()
        val places = ConditionalRuntime.store(this).places().distinctBy { it.getString("place_id") }
        if (plans.isEmpty()) list.addView(text("Choose “Remind me when…” to wait for walking, an arrival, or another condition."))
        for (row in plans) {
            val cycle = ContextRoutinePresentation.cycle(row)
            val definition = runCatching { JSONObject(row.definitionJson) }.getOrNull()
            val stage = definition?.optJSONArray("stages")?.optJSONObject(row.cursor.stageOrdinal)
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(16), 0, dp(20)) }
            card.addView(text(definition?.optString("label")?.takeIf(String::isNotBlank) ?: "Waiting reminder", 21f))
            card.addView(text("Waiting for: ${ContextConsumerModels.waitingFor(stage, places)}", 17f))
            if (cycle != null) {
                card.addView(text(ContextRoutinePresentation.window(row)))
                card.addView(text("First arrival, or at the cutoff if no arrival has fired. One reminder per day; snoozing remains available."))
            }
            card.addView(text(if (row.mode == "live") "Alarm · ${when (definition?.optJSONObject("delivery")?.optString("alert_policy")) {
                "urgent" -> "High"; "gentle" -> "Low"; "none" -> "Calendar only"
                else -> when (definition?.optJSONObject("delivery")?.optString("urgency")) { "high" -> "High"; "low" -> "Low"; else -> "Vibration" }
            }}" else "Silent simulation · No alarm", 13f))
            val status = text(""); val observation = text(""); val progress = text(""); val outcome = text("")
            card.addView(status); card.addView(observation); card.addView(progress); card.addView(outcome)
            var test: Button? = null; var pause: Button? = null; var retry: Button? = null
            if (cycle != null && !row.canceled) {
                card.addView(button("Why hasn’t this triggered?") { explain(row.planId) })
                card.addView(button("Cancel daily reminder") { cancel(cycle.routineId, null) })
            } else if (!row.consumed && !row.canceled) {
                test = button("Test this condition") {
                    if (!ContextConditionTest.start(this, row.planId)) {
                        val diagnostic = ContextDiagnostics.view(this, row.planId)
                        AlertDialog.Builder(this).setTitle("Condition test is not ready").setMessage(diagnostic.explanation).setPositiveButton("OK", null).show()
                    }
                    updateDiagnostics()
                }; card.addView(test)
                card.addView(button("Why hasn’t this triggered?") { explain(row.planId) })
                retry = button("Retry sensing") { ContextSensorRegistry.retry(this); updateDiagnostics() }
                card.addView(retry)
                card.addView(button("Edit") { startActivity(Intent(this, ContextPlanEditorActivity::class.java).putExtra("plan_id", row.planId)) })
                val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pause = button("Pause") {
                    val paused = ContextSensorRegistry.isPaused(this, row.planId)
                    if (!paused) ContextConditionTest.cancel(this, row.planId)
                    ContextSensorRegistry.setPaused(this, row.planId, !paused)
                    updateDiagnostics()
                }
                actions.addView(pause, LinearLayout.LayoutParams(0, -2, 1f))
                actions.addView(button("Cancel") { cancel(row.planId, row.revision) }, LinearLayout.LayoutParams(0, -2, 1f))
                card.addView(actions)
                card.addView(text("Pause stops sensing for this reminder on this phone. Cancel removes the reminder from your account.", 12f))
            }
            cards[row.planId] = CardViews(status, observation, progress, outcome, test, pause, retry)
            list.addView(card)
        }
        setContentView(root); updateDiagnostics()
    }
    private fun updateDiagnostics() {
        if (isFinishing || isDestroyed) return
        if (ContextConditionTest.expire(this)) ContextSensorRegistry.reconcile(this)
        if (renderedIdentity != identity()) { render(); return }
        for ((planId, card) in cards) {
            val snapshot = ContextDiagnostics.view(this, planId)
            card.status.text = if (snapshot.testing) "Condition test active · Vibration only" else if (snapshot.ready) "Ready ✓" else snapshot.status
            card.observation.text = "Last observation:\n${snapshot.lastObservation}"
            card.progress.text = listOf(snapshot.progress, snapshot.explanation).filter(String::isNotBlank).distinct().joinToString("\n")
            ConditionalRuntime.store(this).get(planId)?.let { row ->
                ContextRoutinePresentation.cycle(row)?.let { cycle ->
                    val alarm = ServiceLocator.store(this).getAlarm(cycle.alarmId)
                    val fired = ServiceLocator.store(this).dailyAlarm(cycle.alarmId, cycle.alarmRevision)?.firstFiredAtEpochMs != null
                    card.status.text = when {
                        row.canceled -> "Daily reminder canceled"
                        fired -> "This day’s reminder has fired"
                        row.consumed -> "Arrival detected · delivery pending"
                        else -> "Waiting for the first arrival"
                    }
                    card.progress.text = if (fired) "No second alert at this day’s cutoff. The routine repeats tomorrow." else
                        "Cutoff: ${ContextRoutinePresentation.cutoff(row)}\n" + when (alarm?.state) {
                            com.openai.alarmcompanion.core.AlarmState.ARMED -> "Cutoff is scheduled on this phone. ${snapshot.explanation}"
                            com.openai.alarmcompanion.core.AlarmState.DEFERRED -> "Cutoff will arm within the phone’s scheduling horizon."
                            com.openai.alarmcompanion.core.AlarmState.ERROR -> "Cutoff scheduling needs attention. Check Diagnostics / Setup."
                            com.openai.alarmcompanion.core.AlarmState.CANCELED -> "Cutoff canceled. Waiting for the routine to finish syncing."
                            else -> "Cutoff scheduling is pending. Keep this phone connected until it finishes syncing."
                        }
                }
            }
            card.outcome.visibility = if (snapshot.testOutcome.isNullOrBlank()) View.GONE else View.VISIBLE
            card.outcome.text = snapshot.testOutcome?.let { outcome ->
                val prefix = "Condition detected · "
                if (!outcome.startsWith(prefix)) outcome else runCatching {
                    prefix + Instant.parse(outcome.removePrefix(prefix)).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("MMM d · h:mm a"))
                }.getOrDefault(outcome)
            }
            val paused = ContextSensorRegistry.isPaused(this, planId)
            card.pause?.text = if (paused) "Resume" else "Pause"
            val state = ContextDiagnostics.snapshot(this, planId)
            val step = ContextStepSensor.snapshot(this)?.let(::JSONObject)
            val stepFailed = state.optString("walking_detection") == "first_detected" && !paused &&
                (step?.optString("registration") == "failed" || step?.optString("service") == "failed")
            card.retry?.visibility = if (state.optString("decision") == "registration_failed" || stepFailed) View.VISIBLE else View.GONE
            card.test?.text = if (snapshot.testing) "Stop condition test" else "Test this condition"
            card.test?.setOnClickListener {
                if (snapshot.testing) ContextConditionTest.cancel(this, planId)
                else if (!ContextConditionTest.start(this, planId)) explain(planId)
                updateDiagnostics()
            }
        }
    }
    private fun explain(planId: String) {
        val snapshot = ContextDiagnostics.view(this, planId)
        AlertDialog.Builder(this).setTitle("Why this reminder is waiting")
            .setMessage(listOf(snapshot.explanation, snapshot.progress, snapshot.testOutcome.orEmpty(), "Last observation: ${snapshot.lastObservation}").filter(String::isNotBlank).distinct().joinToString("\n\n"))
            .setPositiveButton("Done", null)
            .setNeutralButton("Review sensing") { _, _ -> startActivity(Intent(this, ContextPlacesActivity::class.java)) }
            .setNegativeButton("Advanced diagnostics") { _, _ -> showDiagnostics(planId) }.show()
    }
    private fun showDiagnostics(planId: String) {
        val data = ContextDiagnostics.snapshot(this, planId,includeMotion=true)
        fun value(key: String) = data.optString(key).takeUnless { it.isBlank() || it == "null" }?.replace('_', ' ') ?: "Not observed"
        fun on(key: String) = if (data.optBoolean(key)) "On" else "Off"
        val interval = data.optLong("raw_interval_ms")
        val test=data.optJSONObject("condition_test")
        val step=ContextStepSensor.snapshot(this)?.let(::JSONObject)
        val stepLines=if(data.optString("walking_detection")!="first_detected"||step==null)emptyList()else listOf(
            "Recent steps: ${data.optInt("progress_steps")} of 3",
            "Step detector available: ${step.optBoolean("available")}",
            "Wake-up step detector: ${if(step.isNull("wake_up"))"Unknown"else step.optBoolean("wake_up")}",
            "Step registration: ${step.optString("registration")}",
            "Walking background monitoring: ${step.optString("service")}",
            "Step events received / ignored: ${step.optLong("events_received")} / ${step.optLong("rejected_events")}",
            "Last step observation: ${step.optString("last_observed_at")}",
            "Last ignored step reason: ${step.optString("last_rejection")}"
        )
        val testLines=if(test==null)emptyList()else listOf(
            "Last condition test: ${test.optString("state")}",
            "Test started: ${test.optString("started_at")}",
            "Test activity observations: ${test.optLong("raw_received")}",
            "Test walking evidence: ${test.optInt("progress_seconds")} seconds",
            "Test registration: ${test.optString("raw_registration")}",
            "Temporary background check: ${test.optString("service")}",
            "Test decision: ${test.optString("decision").replace('_',' ')}",
            "Retained motion observations: ${test.optJSONArray("observations")?.toString()}"
        )
        val lines = listOf(
            "Sensing: ${on("sensing_enabled")}",
            "Motion permission: ${on("activity_permission")}",
            "Background place permission: ${on("location_permission")}",
            "Motion-change registration: ${value("transition_registration")}",
            "Activity sensing registration: ${value("raw_registration")}",
            "Registration generation: ${data.optLong("registration_generation")}",
            "Activity sampling: ${if(interval==120_000L)"watch"else if(interval>0)"temporary verification"else "not active"}${if(interval>0)"; requested every ${interval/1000} seconds, Android may delay or batch callbacks"else ""}",
            "Automatic listener restarts: ${data.optLong("watchdog_restarts")}",
            "Next automatic sensing check: ${value("next_sensing_check_at")}",
            "Motion-change callbacks: ${data.optLong("transitions_received")}",
            "Activity callbacks: ${data.optLong("raw_received")}",
            "Evidence accepted: ${data.optLong("evidence_admitted")}",
            "Evidence ignored: ${data.optLong("evidence_rejected")}",
            "Last ignored reason: ${value("last_rejection")}",
            "Decision: ${value("decision")}",
            "Walking evidence: ${data.optInt("progress_seconds")} seconds",
            "Last received motion classifications (may include delayed or ignored callbacks): ${data.optJSONArray("recent_motion") ?: "Not retained"}"
        )+stepLines+testLines
        AlertDialog.Builder(this).setTitle("Condition diagnostics").setMessage(lines.joinToString("\n\n")).setPositiveButton("Done", null).show()
    }
    private fun cancel(planId: String, revision: Long?) {
        AlertDialog.Builder(this).setMessage(if (revision == null) "Cancel this daily reminder, including its future cutoff alarms?" else "Cancel this waiting reminder?").setNegativeButton("Keep", null).setPositiveButton("Cancel reminder") { _, _ ->
            ContextConditionTest.cancel(this, planId)
            executor.execute {
                val result = runCatching {
                    val transport = ServiceLocator.bridgeTransport(this) ?: error("Pair this phone before canceling a reminder")
                    val currentRevision = revision ?: JSONObject(transport.fetchConditional(planId)).getLong("desired_revision")
                    val body = JSONObject().put("version", "1").put("request_id", UUID.randomUUID().toString()).put("plan_id", planId).put("expected_revision", currentRevision).toString()
                    transport.mutateConditional("cancel", body)
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        if (result.isSuccess) ReconciliationRuntime.requestAsync(applicationContext, ReconcileTrigger.MANUAL)
                        return@runOnUiThread
                    }
                    if (result.isSuccess) { ReconciliationRuntime.requestAsync(this, ReconcileTrigger.MANUAL); Toast.makeText(this, "Canceled. Syncing this phone…", Toast.LENGTH_LONG).show(); render() } else AlertDialog.Builder(this).setMessage(ContextConsumerModels.saveError(result.exceptionOrNull(), "Could not cancel this reminder.")).setPositiveButton("OK", null).show() }
            }
        }.show()
    }
}
