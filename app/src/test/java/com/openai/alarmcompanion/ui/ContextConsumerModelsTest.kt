package com.openai.alarmcompanion.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.openai.alarmcompanion.reconcile.BridgeTransportException
import java.time.LocalDate
import java.time.LocalTime

@RunWith(RobolectricTestRunner::class)
class ContextConsumerModelsTest {
    @Test fun commonWalkingNeedsOnlyTitleAndIntention() {
        val plan = ContextConsumerModels.definition("Take a break", "", listOf(ContextConsumerModels.stage(ContextIntention.WALK)))
        assertEquals("dry_run", plan.getString("mode"))
        assertEquals("no_urgency", plan.getJSONObject("delivery").getString("urgency"))
        val stage = plan.getJSONArray("stages").getJSONObject(0)
        assertEquals("always", stage.getJSONObject("windows").getString("kind"))
        assertEquals("WALKING", stage.getJSONObject("condition").getString("activity"))
        assertFalse(stage.getJSONObject("condition").has("latitude"))
    }
    @Test fun firstModeIsDefaultButExistingSustainedPlanPreservesItsModeAndStageIdentity() {
        val fresh = ContextConsumerModels.stage(ContextIntention.WALK)
        assertEquals("walking_start", fresh.getJSONObject("condition").getString("kind"))
        val legacy = ContextConsumerModels.stage(ContextIntention.WALK, firstWalking = false)
        val preserved = ContextConsumerModels.stage(ContextIntention.WALK, previous = legacy)
        assertEquals("sustained_activity", preserved.getJSONObject("condition").getString("kind"))
        assertEquals(legacy.getString("stage_id"), preserved.getString("stage_id"))
        assertEquals("Steady walking (about a minute)", ContextConsumerModels.waitingFor(preserved, emptyList()))
        val changed = ContextConsumerModels.stage(ContextIntention.WALK, previous = legacy, firstWalking = true)
        assertEquals("walking_start", changed.getJSONObject("condition").getString("kind"))
        assertEquals(legacy.getString("stage_id"), changed.getString("stage_id"))
        assertEquals("Start walking", ContextConsumerModels.waitingFor(changed, emptyList()))
    }
    @Test fun homeArrivalAndDepartureUseSavedNameWithoutManualGeometry() {
        val savedHome = ContextConsumerModels.place("Home", 40.0, -74.0).put("place_id", "saved-home")
        assertEquals("property", savedHome.getString("category"))
        val arrival = ContextConsumerModels.stage(ContextIntention.ARRIVE, savedHome.getString("place_id"))
        assertFalse(arrival.getJSONObject("condition").getBoolean("allow_already_inside"))
        val leave = ContextConsumerModels.stage(ContextIntention.LEAVE_HOME, savedHome.getString("place_id"))
        assertEquals("driver_or_passenger", leave.getJSONObject("condition").getString("travel_role"))
        assertEquals("saved-home", leave.getJSONObject("condition").getString("property"))
        assertEquals("Leave Home and travel in a vehicle", ContextConsumerModels.waitingFor(leave, listOf(savedHome)))
    }
    @Test fun leavingSomewhereIncludesWalkingWithoutVehicleRequirements() {
        val place = ContextConsumerModels.place("Cabin", 40.0, -74.0).put("place_id", "saved-cabin")
        val stage = ContextConsumerModels.stage(ContextIntention.LEAVE, place.getString("place_id"))
        val condition = stage.getJSONObject("condition")
        assertEquals("place_exit", condition.getString("kind"))
        assertEquals("saved-cabin", condition.getString("place"))
        assertFalse(condition.has("property"))
        assertFalse(condition.has("travel_role"))
        assertFalse(condition.has("allow_already_inside"))
        assertEquals(ContextIntention.LEAVE, ContextIntention.fromCondition(condition))
        assertEquals("Leave Cabin (including on foot)", ContextConsumerModels.waitingFor(stage, listOf(place)))
        assertTrue(ContextIntention.LEAVE_HOME.label.contains("vehicle"))
    }
    @Test fun releaseAndCalibrationErrorsExplainHowToSaveWithoutOutput() {
        for (code in listOf("context_output_release_required", "place_calibration_required")) {
            val message = ContextConsumerModels.saveError(BridgeTransportException(code, code), "Could not save.")
            assertTrue(message.contains("Record only"))
            assertFalse(message.contains(code))
        }
        val message = ContextConsumerModels.saveError(BridgeTransportException("device_update_required", "device_update_required"), "Could not save.")
        assertTrue(message.contains("Update and sync this phone"))
        assertFalse(message.contains("first-walking"))
    }
    @Test fun walkingNearUsesConjunctionVocabularyWithoutTechnicalInput() {
        val stage = ContextConsumerModels.stage(ContextIntention.WALK_NEAR, "saved-cabin")
        val condition = stage.getJSONObject("condition")
        assertEquals("place_and_walking", condition.getString("kind"))
        assertEquals("WALKING", condition.getString("activity"))
        assertEquals("saved-cabin", condition.getString("place"))
    }
    @Test fun unrelatedEditPreservesNoteBodyTitlePreviewAndStageId() {
        val oldStage = ContextConsumerModels.stage(ContextIntention.ARRIVE, "saved-home")
        oldStage.getJSONObject("condition").put("place_revision", 27)
        val previous = ContextConsumerModels.definition("Old title", "Line one\nLine two", listOf(oldStage)).put("note_title", "Checklist").put("notes_preview", "title")
        val updated = ContextConsumerModels.definition("New title", previous.getString("notes"), listOf(ContextConsumerModels.stage(ContextIntention.ARRIVE, "saved-home", oldStage)), previous)
        assertEquals("Line one\nLine two", updated.getString("notes"))
        assertEquals("Checklist", updated.getString("note_title"))
        assertEquals("title", updated.getString("notes_preview"))
        val newStage = updated.getJSONArray("stages").getJSONObject(0)
        assertEquals(oldStage.getString("stage_id"), newStage.getString("stage_id"))
        assertFalse(newStage.getJSONObject("condition").has("place_revision"))
        assertEquals("Line one\nLine two", previous.getString("notes"))
    }
    @Test fun unrelatedEditKeepsLegacyNullAndAbsentNotesDistinct() {
        val old = ContextConsumerModels.definition("Old title", "", listOf(ContextConsumerModels.stage(ContextIntention.WALK))).put("notes", JSONObject.NULL)
        val next = ContextConsumerModels.definition("New title", "", listOf(ContextConsumerModels.stage(ContextIntention.WALK)), old)
        assertTrue(next.isNull("notes"))
        old.remove("notes")
        val without = ContextConsumerModels.definition("New title", "", listOf(ContextConsumerModels.stage(ContextIntention.WALK)), old)
        assertFalse(without.has("notes"))
    }
    @Test fun currentLocationDefaultsUseBoundedUncalibratedConfirmationAreas() {
        val home = ContextConsumerModels.place("Home", 40.0, -74.0)
        assertEquals(150.0, home.getDouble("radius_m"), 0.0)
        assertEquals(60.0, home.getDouble("confirmation_radius_m"), 0.0)
        assertEquals("uncalibrated", home.getString("calibration_status"))
        assertEquals("home", home.getString("alias"))
    }
    @Test fun placeUnrelatedEditPreservesPolygonAndStripsServerRevision() {
        val old = ContextConsumerModels.place("Home", 40.0, -74.0).put("place_id", "id").put("revision", 8).put("polygon", JSONArray("[{\"latitude\":40,\"longitude\":-74},{\"latitude\":40.1,\"longitude\":-74},{\"latitude\":40,\"longitude\":-74.1}]"))
        val next = ContextConsumerModels.place("House", 40.0, -74.0, previous = old)
        assertEquals(old.getJSONArray("polygon").toString(), next.getJSONArray("polygon").toString())
        assertEquals("id", next.getString("place_id"))
        assertFalse(next.has("revision"))
    }
    @Test fun oneShotDstFoldUsesEarlierOffsetWithoutAskingUserForOffsets() {
        val window = ContextConsumerModels.onceWindow(LocalDate.of(2026, 11, 1), LocalTime.of(1, 15), LocalTime.of(2, 15), "America/New_York")
        assertEquals("-04:00", window.getString("start_offset"))
        assertEquals("-05:00", window.getString("end_offset"))
    }
    @Test fun skippedClockTimeHasPlainEnglishError() {
        val error = runCatching { ContextConsumerModels.onceWindow(LocalDate.of(2026, 3, 8), LocalTime.of(2, 15), LocalTime.of(3, 15), "America/New_York") }.exceptionOrNull()
        assertTrue(error?.message?.contains("skipped when clocks change") == true)
    }
    @Test fun allDimensionsCanBeHiddenWithoutDroppingSelectedValues() {
        assertEquals(FILTER_DIMENSIONS, ActivityFilterPresentation.dimensions.keys)
        val filters = linkedMapOf("action" to "dismiss,snooze", "delivery" to "high", "source" to "alarm_history")
        val hidden = ActivityFilterPresentation.visible(emptySet())
        assertTrue(hidden.isEmpty())
        assertEquals(filters.keys, ActivityFilterPresentation.hiddenActive(filters, hidden))
        assertEquals("3 active filters · 3 hidden", ActivityFilterPresentation.summary(filters, hidden))
        assertEquals("dismiss,snooze", filters["action"])
        assertEquals(setOf("action", "delivery"), ActivityFilterPresentation.visible(null))
    }
    @Test fun hiddenFilterSummaryIgnoresBlankValuesAndUnknownDimensions() {
        val values = mapOf("search" to "", "unknown" to "value", "action" to "dismiss,snooze")
        assertEquals("1 active filter", ActivityFilterPresentation.summary(values, setOf("action")))
        assertEquals("No filters applied", ActivityFilterPresentation.summary(emptyMap(), emptySet()))
    }
    @Test fun normalErrorsDoNotExposeRevisionCodesOrUnrestrictedTransportMessages() {
        assertEquals("This item changed elsewhere. Reopen it before saving your changes.", ContextConsumerModels.saveError(BridgeTransportException("revision_conflict", "revision_conflict"), "Could not save."))
        assertEquals("Could not save. Check your connection and try again.", ContextConsumerModels.saveError(BridgeTransportException("unexpected", "unrestricted transport detail"), "Could not save."))
    }
    @Test fun unchangedSaveRetryRetainsCommandIdentityAfterLostResponse() {
        val retry = ContextMutationRetry()
        val payload = JSONObject().put("expected_revision", 0).put("place", ContextConsumerModels.place("Home", 40.0, -74.0))
        val original = retry.request(payload)
        val retried = retry.request(JSONObject(payload.toString()))
        assertEquals(original, retried)
        assertEquals("1", JSONObject(retried).getString("version"))
        payload.getJSONObject("place").put("alias", "cabin")
        assertNotEquals(JSONObject(original).getString("request_id"), JSONObject(retry.request(payload)).getString("request_id"))
    }
}
