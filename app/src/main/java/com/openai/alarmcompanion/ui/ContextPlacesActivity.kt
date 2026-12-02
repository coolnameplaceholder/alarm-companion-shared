package com.openai.alarmcompanion.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.platform.context.ContextSensorRegistry
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import com.openai.alarmcompanion.reconcile.ReconcileTrigger
import com.openai.alarmcompanion.reconcile.ReconciliationRuntime
import org.json.JSONObject
import java.util.concurrent.Executors

/** Foreground location capture is one bounded request; saving a place never starts continuous GPS. */
class ContextPlacesActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor()
    private var locationRequest: CancellationTokenSource? = null
    private var afterPermission: (() -> Unit)? = null
    private var placeEditor: AlertDialog? = null
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); render(); if (savedInstanceState == null && intent.getBooleanExtra("create_place", false)) editor(null) }
    override fun onResume() { super.onResume(); render() }
    override fun onPause() { locationRequest?.cancel(); locationRequest = null; super.onPause() }
    override fun onDestroy() { locationRequest?.cancel(); executor.shutdownNow(); super.onDestroy() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun text(value: String, size: Float = 15f) = TextView(this).apply { text = value; textSize = size; setPadding(0, dp(7), 0, dp(5)) }
    private fun button(value: String, action: () -> Unit) = Button(this).apply { text = value; isAllCaps = false; minHeight = dp(48); setOnClickListener { action() } }
    private fun render() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(20)) }
        root.addView(text("Saved places", 27f))
        root.addView(text("Choose places by name. A saved area describes your surroundings, not a building’s interior."))
        root.addView(Switch(this).apply {
            text = "Enable silent condition sensing"
            isChecked = ContextSensorRegistry.optedIn(this@ContextPlacesActivity)
            setOnCheckedChangeListener { _, checked -> ContextSensorRegistry.setOptIn(this@ContextPlacesActivity, checked) }
        })
        root.addView(text("Silent simulation records detections without output. Testing a condition gives one brief vibration. Live contextual alarms remain disabled."))
        val activityReady = ContextSensorRegistry.hasActivityPermission(this)
        root.addView(text("Motion detection: ${if (activityReady) "Permission ready ✓" else "Permission needed"}"))
        if (!activityReady) root.addView(button("Allow motion detection") { if (Build.VERSION.SDK_INT >= 29) requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), ACTIVITY_PERMISSION) })
        root.addView(text("Place detection in the background: ${if (ContextSensorRegistry.hasLocationPermission(this)) "Permission ready ✓" else "Location access needed for place reminders"}"))
        root.addView(button("Review permissions") { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(button("Add a saved place") { editor(null) })
        val places = ConditionalRuntime.store(this).places().distinctBy { it.getString("place_id") }
        if (places.isEmpty()) list.addView(text("Save Home or another place using your current location. Then use its name when creating a reminder."))
        places.forEach { place ->
            val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(14), 0, dp(14)) }
            card.addView(text(place.optString("alias", "Place").replaceFirstChar { it.uppercase() }, 20f))
            card.addView(text(if (place.optString("category") == "regional") "Town / larger area" else "Saved location area"))
            card.addView(text(if (place.optString("calibration_status") == "calibrated") "Boundary checked ✓" else "Boundary check recommended before live use"))
            card.addView(button("Edit boundary") { editor(place) })
            list.addView(card)
        }
        setContentView(root)
    }
    private fun editor(existing: JSONObject?) {
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(10), dp(20), dp(16)) }
        fun field(parent: LinearLayout, name: String, value: String): EditText {
            val edit = EditText(this).apply { hint = name; setText(value); setSingleLine(true) }
            parent.addView(text(name)); parent.addView(edit); return edit
        }
        val alias = field(layout, "Place name", existing?.optString("alias")?.replaceFirstChar { it.uppercase() } ?: intent.getStringExtra("place_name") ?: "Home")
        val locationLabel = text(if (existing == null) "Choose where this place is." else "Using this place’s saved location.")
        layout.addView(locationLabel)
        val advanced = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val center = existing?.optJSONObject("center")
        val latitude = field(advanced, "Latitude", center?.optDouble("latitude")?.toString().orEmpty())
        val longitude = field(advanced, "Longitude", center?.optDouble("longitude")?.toString().orEmpty())
        val radius = field(advanced, "Coarse boundary radius (meters)", existing?.optDouble("radius_m")?.toString() ?: "150")
        val confirmation = field(advanced, "Confirmation radius (meters)", existing?.optDouble("confirmation_radius_m")?.toString() ?: "60")
        val outer = field(advanced, "Outside margin (meters)", existing?.optDouble("outer_margin_m")?.toString() ?: "30")
        val categories = listOf("property", "nearby", "regional", "road")
        val category = Spinner(this).apply { adapter = ArrayAdapter(this@ContextPlacesActivity, android.R.layout.simple_spinner_dropdown_item, categories); setSelection(categories.indexOf(existing?.optString("category") ?: "property").coerceAtLeast(0)) }
        advanced.addView(text("Place category")); advanced.addView(category)
        layout.addView(button("Use my current location") {
            val capture: () -> Unit = {
                locationRequest?.cancel()
                val cancel = CancellationTokenSource(); locationRequest = cancel
                locationLabel.text = "Finding this place… (up to 20 seconds)"
                val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY).setDurationMillis(20_000).setMaxUpdateAgeMillis(30_000).build()
                try {
                    LocationServices.getFusedLocationProviderClient(this).getCurrentLocation(request, cancel.token)
                        .addOnSuccessListener { location ->
                            if (cancel.token.isCancellationRequested) return@addOnSuccessListener
                            locationRequest = null
                            if (location == null || !location.hasAccuracy() || location.accuracy > 100f) { locationLabel.text = "Could not get a precise location. Try again outside or choose Advanced."; return@addOnSuccessListener }
                            latitude.setText(location.latitude.toString()); longitude.setText(location.longitude.toString())
                            locationLabel.text = "Current-location area selected ✓"
                        }.addOnFailureListener { if (!cancel.token.isCancellationRequested) { locationRequest = null; locationLabel.text = "Location could not be received. Check location access and try again." } }
                } catch (_: SecurityException) { locationRequest = null; locationLabel.text = "Location access is needed. Tap Use my current location to try again." }
                Unit
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) capture()
            else { afterPermission = capture; requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), LOCATION_PERMISSION) }
        })
        layout.addView(text("Current location is used only to save this place. Nearby homes and cabins may need a boundary check to tell them apart."))
        layout.addView(button("Choose boundary size") {
            AlertDialog.Builder(this).setTitle("Surrounding area").setItems(arrayOf("Small nearby area", "Nearby area (default)", "Larger property", "Town / larger area")) { _, i ->
                val sizes = listOf(100.0 to 45.0, 150.0 to 60.0, 250.0 to 150.0, 1500.0 to 1200.0)
                radius.setText(sizes[i].first.toString()); confirmation.setText(sizes[i].second.toString()); outer.setText(if (i == 3) "100" else "30")
                if (i == 3) category.setSelection(categories.indexOf("regional")) else if (category.selectedItem == "regional") category.setSelection(categories.indexOf("property"))
                locationLabel.text = "${listOf("Small nearby", "Nearby", "Larger property", "Town / larger")[i]} area selected. Location ${if (latitude.text.isNotBlank()) "saved" else "still needed"}."
            }.show()
        })
        layout.addView(button("Advanced") { advanced.visibility = if (advanced.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        advanced.addView(text("Manual geometry is available for calibrated boundaries. Existing polygon boundaries are preserved unless the center or size changes; changing geometry requires a new field check."))
        layout.addView(advanced)
        val dialog = AlertDialog.Builder(this).setTitle(if (existing == null) "Save a place" else "Edit ${existing.optString("alias").replaceFirstChar { it.uppercase() }}")
            .setView(ScrollView(this).apply { addView(layout) }).setNegativeButton("Cancel", null).setPositiveButton("Save", null).create()
        placeEditor = dialog
        val retry = ContextMutationRetry()
        dialog.setOnDismissListener { locationRequest?.cancel(); locationRequest = null; afterPermission = null; placeEditor = null }
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val built = runCatching {
                val lat = latitude.text.toString().toDoubleOrNull() ?: error("Use my current location or choose a location in Advanced")
                val lon = longitude.text.toString().toDoubleOrNull() ?: error("Use my current location or choose a location in Advanced")
                val r = radius.text.toString().toDoubleOrNull() ?: error("Choose a boundary size")
                val c = confirmation.text.toString().toDoubleOrNull() ?: error("Choose a confirmation boundary")
                val margin = outer.text.toString().toDoubleOrNull() ?: error("Choose an outside margin")
                require(r.isFinite() && r in 100.0..100000.0 && c.isFinite() && c > 0 && c <= r && margin.isFinite() && margin > 0 && margin <= 100000) { "Use a coarse radius of at least 100 meters, a confirmation radius within it and a positive outside margin." }
                ContextConsumerModels.place(alias.text.toString(), lat, lon, category.selectedItem.toString(), existing).apply {
                    val geometryChanged = existing == null || existing.optJSONObject("center")?.optDouble("latitude") != lat || existing.optJSONObject("center")?.optDouble("longitude") != lon || existing.optDouble("radius_m") != r || existing.optDouble("confirmation_radius_m") != c || existing.optDouble("outer_margin_m") != margin || existing.optString("category") != category.selectedItem.toString()
                    put("radius_m", r).put("confirmation_radius_m", c).put("outer_margin_m", margin)
                    if (geometryChanged) { remove("polygon"); put("calibration_status", "uncalibrated") }
                }
            }
            if (built.isFailure) { show(built.exceptionOrNull()?.message ?: "Check your saved place"); return@setOnClickListener }
            val body = retry.request(JSONObject().put("expected_revision", existing?.optLong("revision") ?: 0).put("place", built.getOrThrow()))
            locationRequest?.cancel(); locationRequest = null
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
            dialog.setCancelable(false); dialog.setCanceledOnTouchOutside(false)
            fun enable(view: View, enabled: Boolean) { view.isEnabled = enabled; if (view is ViewGroup) for (i in 0 until view.childCount) enable(view.getChildAt(i), enabled) }
            enable(layout, false)
            executor.execute {
                val result = runCatching { ServiceLocator.bridgeTransport(this)?.configurePlace(body) ?: error("Pair this phone before saving a place") }
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        if (result.isSuccess) ReconciliationRuntime.requestAsync(applicationContext, ReconcileTrigger.MANUAL)
                        return@runOnUiThread
                    }
                    if (result.isSuccess) {
                        runCatching { JSONObject(result.getOrThrow()).optJSONObject("place") }.getOrNull()?.let { saved ->
                            if (saved.has("place_id") && saved.optLong("revision") > 0) ConditionalRuntime.store(this).putPlaces(listOf(saved))
                        }
                        dialog.dismiss(); ReconciliationRuntime.requestAsync(this, ReconcileTrigger.MANUAL)
                        Toast.makeText(this, "Saved. Waiting reminders will pick up the updated place after sync.", Toast.LENGTH_LONG).show()
                        if (intent.getBooleanExtra("create_place", false)) finish() else render()
                    } else {
                        enable(layout, true)
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true; dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                        dialog.setCancelable(true); dialog.setCanceledOnTouchOutside(true)
                        show(ContextConsumerModels.saveError(result.exceptionOrNull(), "Could not save this place."))
                    }
                }
            }
        } }
        dialog.show()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCATION_PERMISSION) {
            val follow = afterPermission; afterPermission = null
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) follow?.invoke()
            else show("Precise location access is needed to save a nearby place. Allow it in app permissions, or use Advanced to choose the location.")
        }
        if (requestCode == ACTIVITY_PERMISSION) { ContextSensorRegistry.reconcile(this); render() }
    }
    private fun show(message: String) = AlertDialog.Builder(this).setMessage(message).setPositiveButton("OK", null).show()
    companion object { private const val LOCATION_PERMISSION = 801; private const val ACTIVITY_PERMISSION = 802 }
}
