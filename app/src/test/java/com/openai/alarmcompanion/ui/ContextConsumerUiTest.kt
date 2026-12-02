package com.openai.alarmcompanion.ui

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import com.openai.alarmcompanion.reconcile.ConditionalProtocol
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class ContextConsumerUiTest {
    @Before fun resetBefore() { resetStore() }
    @After fun resetAfter() { resetStore() }
    private fun resetStore() {
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = null
        val field = ConditionalRuntime.javaClass.getDeclaredField("storeInstance").apply { isAccessible = true }
        (field.get(null) as? SqliteConditionalStore)?.close(); field.set(null, null)
    }
    @Test fun releasedWalkingCreationShowsDeliveryAndCreatesARealWaitingAlarmWithoutTechnicalFields() {
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = com.openai.alarmcompanion.core.context.ContextReleaseGate(false, true)
        val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup()
        val activity = controller.get(); click(root(activity), "Start walking")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        visible(root(activity)).filterIsInstance<EditText>().first().setText("Take my medication")
        val choices = visible(root(activity)).filterIsInstance<Spinner>()
        val delivery = choices.first { s -> (0 until s.count).any { s.getItemAtPosition(it) == "High" } }
        delivery.setSelection(2)
        val next = plan(activity)
        assertEquals("live", next.getString("mode")); assertEquals("high", next.getJSONObject("delivery").getString("urgency"))
        assertEquals("always", next.getJSONArray("stages").getJSONObject(0).getJSONObject("windows").getString("kind"))
        assertNoTechnicalFields(root(activity))
        controller.pause().stop().destroy()
    }
    @Test fun existingSimulationEditsStaySilentAndExistingLiveEditsKeepTheirModeAndUrgency() {
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = com.openai.alarmcompanion.core.context.ContextReleaseGate(false, true)
        for (mode in listOf("dry_run", "live")) {
            val old = ContextConsumerModels.definition("Old title", "Preserved notes", listOf(ContextConsumerModels.stage(ContextIntention.WALK)),
                delivery = JSONObject().put("urgency", "high"), executionMode = mode)
            val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup(Bundle().apply { putString("draft", old.toString()) })
            val activity = controller.get(); shadowOf(android.os.Looper.getMainLooper()).idle()
            visible(root(activity)).filterIsInstance<EditText>().first().setText("New title")
            val next = plan(activity)
            assertEquals(mode, next.getString("mode")); assertEquals("high", next.getJSONObject("delivery").getString("urgency"))
            assertEquals("Preserved notes", next.getString("notes"))
            controller.pause().stop().destroy()
        }
    }
    @Test fun oldSteadyWalkingChoiceIsPreservedUntilUserExplicitlySelectsFirstDetection() {
        val old = ContextConsumerModels.definition("Existing reminder", "Keep details", listOf(ContextConsumerModels.stage(ContextIntention.WALK, firstWalking = false)))
        val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup(Bundle().apply { putString("draft", old.toString()) })
        val activity = controller.get(); shadowOf(android.os.Looper.getMainLooper()).idle()
        fun kind() = plan(activity).getJSONArray("stages").getJSONObject(0).getJSONObject("condition").getString("kind")
        assertEquals("sustained_activity", kind())
        val choice = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "First walking detected" }
        assertEquals(1, choice.selectedItemPosition)
        choice.setSelection(0); shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("walking_start", kind()); assertNoTechnicalFields(root(activity))
        controller.pause().stop().destroy()
    }
    private fun all(view: View): List<View> = listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
    private fun visible(view: View): List<View> = if (view.visibility != View.VISIBLE) emptyList() else listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { visible(view.getChildAt(it)) } else emptyList()
    private fun click(root: View, label: String) = visible(root).filterIsInstance<Button>().first { it.text.toString() == label }.performClick()
    private fun root(activity: android.app.Activity) = activity.findViewById<View>(android.R.id.content)
    private fun plan(activity: ContextPlanEditorActivity): JSONObject = ContextPlanEditorActivity::class.java.getDeclaredMethod("buildDefinition").apply { isAccessible = true }.invoke(activity) as JSONObject
    private fun seedHome() {
        ConditionalRuntime.store(RuntimeEnvironment.getApplication()).putPlaces(listOf(ContextConsumerModels.place("Home", 40.0, -74.0).put("place_id", "12345678-1234-4123-8123-123456789012").put("revision", 1)))
    }
    private fun assertNoTechnicalFields(root: View) {
        val shown = visible(root).filterIsInstance<TextView>().joinToString("\n") { it.text.toString() + " " + it.hint?.toString().orEmpty() }.lowercase()
        listOf("latitude", "longitude", "coarse radius", "confirmation radius", "iana", "iso weekdays", "explicit utc", "revision").forEach { assertFalse("Visible engineering field: $it", shown.contains(it)) }
    }
    @Test fun creationStartsWithIntentionsAndWalkingUsesNoTechnicalFields() {
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = com.openai.alarmcompanion.core.context.ContextReleaseGate(false, false)
        val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup()
        val activity = controller.get()
        ContextIntention.entries.forEach { assertTrue(visible(root(activity)).filterIsInstance<Button>().any { button -> button.text.toString() == it.label }) }
        click(root(activity), "Start walking"); shadowOf(android.os.Looper.getMainLooper()).idle()
        visible(root(activity)).filterIsInstance<EditText>().first().setText("Stretch my legs")
        assertNoTechnicalFields(root(activity))
        assertEquals("walking_start", plan(activity).getJSONArray("stages").getJSONObject(0).getJSONObject("condition").getString("kind"))
        assertEquals("dry_run", plan(activity).getString("mode"))
        controller.pause().stop().destroy()
    }
    @Test fun homeArrivalAndDepartureAreCreatedUsingOnlySavedPlaceSelection() {
        seedHome()
        listOf("Arrive somewhere" to "place_enter", "Leave home in a vehicle" to "property_departure_vehicle", "Leave somewhere" to "place_exit").forEach { (label, kind) ->
            val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup()
            val activity = controller.get(); click(root(activity), label); shadowOf(android.os.Looper.getMainLooper()).idle()
            visible(root(activity)).filterIsInstance<EditText>().first().setText("Check the house")
            val placeSpinner = visible(root(activity)).filterIsInstance<Spinner>().first { it.adapter.count > 1 && it.adapter.getItem(0).toString() == "Choose a saved place" }
            placeSpinner.setSelection(1); shadowOf(android.os.Looper.getMainLooper()).idle()
            assertNoTechnicalFields(root(activity))
            val condition = plan(activity).getJSONArray("stages").getJSONObject(0).getJSONObject("condition")
            assertEquals(kind, condition.getString("kind"))
            controller.pause().stop().destroy()
        }
    }
    @Test fun placeAlarmSelectionValidatesCurrentPlaceAndWindowWithoutChangingSavedMode() {
        // A walking-only release must never convert a place simulation into live output.
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = com.openai.alarmcompanion.core.context.ContextReleaseGate(false, true)
        seedHome()
        val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup()
        val activity = controller.get(); click(root(activity), "Leave somewhere")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        visible(root(activity)).filterIsInstance<EditText>().first().setText("Check the house")
        val place = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "Choose a saved place" }
        place.setSelection(1); shadowOf(android.os.Looper.getMainLooper()).idle()
        val mode = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "Alarm me" }
        assertEquals(1, mode.selectedItemPosition)
        assertEquals("dry_run", plan(activity).getString("mode"))
        mode.setSelection(0); shadowOf(android.os.Looper.getMainLooper()).idle()
        val failure = runCatching { plan(activity) }.exceptionOrNull()
        assertTrue(failure?.cause?.message?.contains("Choose Record only") == true)
        // Changing the condition must preserve the user's explicit mode selection.
        val intention = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "Start walking" }
        intention.setSelection(ContextIntention.WALK.ordinal); shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("live", plan(activity).getString("mode"))
        val window = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "Any time" }
        window.setSelection(1); shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, mode.selectedItemPosition)
        assertTrue(runCatching { plan(activity) }.exceptionOrNull()?.cause?.message?.contains("Choose Record only") == true)
        mode.setSelection(1); shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("dry_run", plan(activity).getString("mode"))
        controller.pause().stop().destroy()
    }
    @Test fun approvedPlaceArrivalAndDepartureCanExplicitlyEnableVibrationAndRevalidateSelections() {
        val approved = "12345678-1234-4123-8123-123456789012"
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = com.openai.alarmcompanion.core.context.ContextReleaseGate(false, false, setOf(approved))
        seedHome()
        ConditionalRuntime.store(RuntimeEnvironment.getApplication()).putPlaces(listOf(
            ContextConsumerModels.place("Cabin", 41.0, -74.0).put("place_id", "22345678-1234-4123-8123-123456789012").put("revision", 1)))
        for (label in listOf("Arrive somewhere", "Leave somewhere")) {
            val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup()
            val activity = controller.get(); click(root(activity), label)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            visible(root(activity)).filterIsInstance<EditText>().first().setText("Check the house")
            val place = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "Choose a saved place" }
            val approvedIndex = (1 until place.count).first { place.getItemAtPosition(it) == "Home" }
            place.setSelection(approvedIndex); shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(visible(root(activity)).filterIsInstance<TextView>().any { it.text.startsWith("Alarm me is available") })
            val mode = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "Alarm me" }
            assertEquals("dry_run", plan(activity).getString("mode"))
            mode.setSelection(0); shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("live", plan(activity).getString("mode"))
            assertEquals("no_urgency", plan(activity).getJSONObject("delivery").getString("urgency"))
            place.setSelection((1 until place.count).first { place.getItemAtPosition(it) == "Cabin" })
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(visible(root(activity)).filterIsInstance<TextView>().any { it.text.startsWith("Alarm me is not available") })
            assertEquals(0, mode.selectedItemPosition)
            assertTrue(runCatching { plan(activity) }.exceptionOrNull()?.cause?.message?.contains("Choose Record only") == true)
            place.setSelection(approvedIndex); shadowOf(android.os.Looper.getMainLooper()).idle()
            val window = visible(root(activity)).filterIsInstance<Spinner>().first { it.getItemAtPosition(0) == "Any time" }
            window.setSelection(1); shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(runCatching { plan(activity) }.exceptionOrNull()?.cause?.message?.contains("Choose Record only") == true)
            window.setSelection(0); shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals("live", plan(activity).getString("mode"))
            controller.pause().stop().destroy()
        }
    }
    @Test fun approvedPlaceSimulationTitleEditStaysRecordOnly() {
        val approved = "12345678-1234-4123-8123-123456789012"
        com.openai.alarmcompanion.core.context.ContextOutputRelease.testGate = com.openai.alarmcompanion.core.context.ContextReleaseGate(false, false, setOf(approved))
        seedHome()
        val old = ContextConsumerModels.definition("Old title", "", listOf(ContextConsumerModels.stage(ContextIntention.LEAVE, approved)))
        val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup(Bundle().apply { putString("draft", old.toString()) })
        val activity = controller.get(); shadowOf(android.os.Looper.getMainLooper()).idle()
        visible(root(activity)).filterIsInstance<EditText>().first().setText("New title")
        assertEquals("dry_run", plan(activity).getString("mode"))
        assertEquals(approved, plan(activity).getJSONArray("stages").getJSONObject(0).getJSONObject("condition").getString("place"))
        controller.pause().stop().destroy()
    }
    @Test fun normalPlaceEditorOffersCurrentLocationAndHidesGeometry() {
        val controller = Robolectric.buildActivity(ContextPlacesActivity::class.java).setup()
        val activity = controller.get(); click(root(activity), "Add a saved place")
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val shown = dialog.window!!.decorView
        assertTrue(visible(shown).filterIsInstance<Button>().any { it.text.toString() == "Use my current location" })
        assertTrue(visible(shown).filterIsInstance<EditText>().any { it.text.toString() == "Home" })
        assertNoTechnicalFields(shown)
        click(shown, "Advanced")
        assertTrue(visible(shown).filterIsInstance<EditText>().any { it.hint.toString() == "Latitude" })
        dialog.dismiss(); controller.pause().stop().destroy()
    }
    @Test fun titleOnlyEditPreservesCustomRecurringPolicyAndOccurrenceInstants() {
        val windows = JSONObject().put("kind", "recurring").put("start_date", "2026-10-18").put("start", "01:15").put("end", "02:15").put("max_occurrences", 4)
            .put("recurrence", JSONObject().put("kind", "every_n_weeks").put("interval", 2).put("weekdays", JSONArray(listOf(7))))
            .put("dst", JSONObject().put("gap", "skip_occurrence").put("overlap", "earlier_offset"))
        val old = ContextConsumerModels.definition("Old title", "Keep these notes", listOf(ContextConsumerModels.stage(ContextIntention.WALK, windows = windows)), timezone = "America/New_York")
        val controller = Robolectric.buildActivity(ContextPlanEditorActivity::class.java).setup(Bundle().apply { putString("draft", old.toString()) })
        val activity = controller.get(); shadowOf(android.os.Looper.getMainLooper()).idle()
        visible(root(activity)).filterIsInstance<EditText>().first().setText("New title")
        val next = plan(activity)
        val nextWindows = next.getJSONArray("stages").getJSONObject(0).getJSONObject("windows")
        assertEquals(windows.getJSONObject("recurrence").toString(), nextWindows.getJSONObject("recurrence").toString())
        assertEquals(windows.getJSONObject("dst").toString(), nextWindows.getJSONObject("dst").toString())
        fun occurrences(definition: JSONObject) = ConditionalProtocol.desired(JSONObject().put("version", "1").put("places", JSONArray()).put("plans", JSONArray().put(
            JSONObject().put("plan_id", "12345678-1234-4123-8123-123456789012").put("desired_revision", 1).put("definition_hash", "hash").put("grant_id", "grant").put("device_id", "device").put("definition_json", definition.toString())
        )).toString()).plans.single().plan.stages.single().windows.occurrences(ZoneId.of("America/New_York"), Instant.parse("2026-12-01T00:00:00Z").toEpochMilli())
        assertEquals(occurrences(old), occurrences(next))
        assertTrue(occurrences(next).any { it.id == "2026-11-01" })
        controller.pause().stop().destroy()
    }
}
