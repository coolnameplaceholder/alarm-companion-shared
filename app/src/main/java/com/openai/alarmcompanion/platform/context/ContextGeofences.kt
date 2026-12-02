package com.openai.alarmcompanion.platform.context

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.openai.alarmcompanion.core.context.ContextClock
import org.json.JSONObject

internal interface ContextGeofenceBackend {
    fun add(request: GeofencingRequest, pending: PendingIntent, success: () -> Unit, failure: () -> Unit)
    fun remove(pending: PendingIntent)
}

/** Google Play Services keeps this registration across ordinary process death. */
internal object ContextGeofences {
    const val APPROACH_SUFFIX = ":approach"
    private const val REQUEST = 200
    private const val TIMEOUT = 30_000L
    @Volatile internal var backendFactory: ((Context) -> ContextGeofenceBackend)? = null

    private fun backend(c: Context) = backendFactory?.invoke(c) ?: object : ContextGeofenceBackend {
        private val client = LocationServices.getGeofencingClient(c)
        override fun add(request: GeofencingRequest, pending: PendingIntent, success: () -> Unit, failure: () -> Unit) {
            try {
                client.addGeofences(request, pending).addOnSuccessListener { success() }.addOnFailureListener { failure() }
            } catch (_: SecurityException) {
                failure()
            }
        }
        override fun remove(pending: PendingIntent) { client.removeGeofences(pending) }
    }

    private fun prefs(c: Context) = c.getSharedPreferences(ContextSensorRegistry.PREFS, Context.MODE_PRIVATE)
    fun generation(c: Context) = prefs(c).getLong("geofence_generation", 0L)

    private fun pending(c: Context, generation: Long, existing: Boolean = false, legacy: Boolean = false): PendingIntent? {
        val authority = if (legacy) "registration" else "place-registration"
        val intent = Intent(c, ContextEventReceiver::class.java).setAction(ContextSensorRegistry.ACTION_GEOFENCE)
            .setData(Uri.parse("context://$authority/$generation/$REQUEST"))
        val flags = if (existing) PendingIntent.FLAG_NO_CREATE else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(c, REQUEST, intent, flags or PendingIntent.FLAG_MUTABLE)
    }

    fun current(c: Context, generation: Long): Boolean = generation > 0 && generation == generation(c) &&
        prefs(c).getString("geofence_boot", "") == ContextSensorRegistry.boot(c)

    fun matchingTargets(c: Context, ids: Set<String>): List<ContextLocationPlans.Target> =
        ContextLocationPlans.targets(c, includeWaiting = true).filter { target ->
            target.places.any { it.fenceId in ids || (target.crossing && it.fenceId + APPROACH_SUFFIX in ids) }
        }

    @Synchronized fun reconcile(c: Context) {
        if (ContextSensorRegistry.backendFactory != null && backendFactory == null) return
        val p = prefs(c)
        val targets = if (ContextSensorRegistry.hasLocationPermission(c)) ContextLocationPlans.targets(c, includeWaiting = true) else emptyList()
        val references = targets.flatMap { it.places }.distinct().sortedBy { it.fenceId }
        val crossings = targets.filter { it.crossing }.flatMap { it.places }.toSet()
        val places = references.mapNotNull { ref -> ContextLocationPlans.place(c, ref)?.let { ref to it } }
        val boot = ContextSensorRegistry.boot(c)
        val packageUpdate = c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime
        val fingerprint = "$boot:$packageUpdate:" + places.joinToString { (ref, _) ->
            ref.fenceId + if (ref in crossings) APPROACH_SUFFIX else ""
        }
        val previous = generation(c)
        val status = p.getString("geofence_status", "off")
        val now = SystemClock.elapsedRealtime()
        val existing = pending(c, previous, existing = true)
        val changed = p.getString("geofence_fingerprint", null) != fingerprint ||
            (status == "registered" && existing == null)
        if (places.isEmpty() && !changed) return
        if (!changed && status == "registered") return
        if (!changed && status == "requested") {
            val deadline = p.getLong("geofence_requested_at", now) + TIMEOUT
            if (now >= deadline) failed(c, previous, "registration_timeout")
            else schedule(c, deadline - now)
            return
        }
        if (!changed) {
            val retry = p.getLong("geofence_retry_at", 0L)
            if (retry > now) { schedule(c, retry - now); return }
        }

        val generation = previous + 1
        val client by lazy { backend(c) }
        // An upgrade may have the old, motion-scoped registration in its preferences.
        if (previous == 0L) pending(c, ContextSensorRegistry.registrationGeneration(c), existing = true, legacy = true)?.let {
            runCatching { client.remove(it) }
        }
        p.edit().putString("geofence_fingerprint", fingerprint).putString("geofence_boot", boot)
            .putLong("geofence_generation", generation).putLong("geofence_requested_at", now)
            .putLong("geofence_retry_at", 0L).putString("geofence_status", if (places.isEmpty()) "off" else "requested")
            .apply()
        if (changed) p.edit().putInt("geofence_attempts", 0).apply()
        if (places.isEmpty()) {
            existing?.let { runCatching { client.remove(it) } }
            return
        }
        val fences = places.map { (ref, place) -> makeFence(ref.fenceId, place, place.wakeRadius) } +
            places.filter { it.first in crossings }.map { (ref, place) -> makeFence(ref.fenceId + APPROACH_SUFFIX, place, place.approachRadius) }
        // Initial readings can request sampling, but native transitions never qualify a crossing.
        val request = GeofencingRequest.Builder().setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
            .addGeofences(fences.take(100)).build()
        val issued = pending(c, generation)!!
        trace(c, generation, "requested")
        schedule(c, TIMEOUT)
        runCatching {
            client.add(request, issued, {
                synchronized(this) {
                    if (!current(c, generation)) {
                        runCatching { client.remove(issued) }
                    } else if (p.getString("geofence_status", "off") == "requested") {
                        p.edit().putString("geofence_status", "registered").putInt("geofence_attempts", 0).apply()
                        trace(c, generation, "registered")
                        ContextDiagnostics.event(c, "geofence_registered")
                        ContextReceiptWake.enqueue(c)
                    }
                }
            }, { failed(c, generation, "registration_failed") })
        }.onFailure { failed(c, generation, "registration_failed") }
        existing?.let { runCatching { client.remove(it) } }
    }

    @Synchronized fun failureFromCallback(c: Context, generation: Long, error: Int) {
        val reason = if (error == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) "geofence_unavailable" else "registration_failed"
        if (current(c, generation)) LocationTrace.recordAll(c, "geofence_callback", JSONObject().put("source", "geofence")
            .put("generation", generation).put("result", "failed").put("reason", reason))
        failed(c, generation, reason)
    }

    @Synchronized private fun failed(c: Context, generation: Long, reason: String) {
        if (!current(c, generation)) return
        val p = prefs(c)
        if (p.getString("geofence_status", "off") in setOf("failed", "off")) return
        val attempts = p.getInt("geofence_attempts", 0) + 1
        val delay = when (attempts) { 1 -> 60_000L; 2 -> 300_000L; else -> 900_000L }
        p.edit().putString("geofence_status", "failed").putInt("geofence_attempts", attempts)
            .putLong("geofence_retry_at", SystemClock.elapsedRealtime() + delay).apply()
        trace(c, generation, "failed", reason)
        ContextDiagnostics.event(c, "geofence_callback_failed")
        ContextReceiptWake.enqueue(c)
        schedule(c, delay)
    }

    fun retry(c: Context) {
        prefs(c).edit().remove("geofence_fingerprint").putLong("geofence_retry_at", 0L).apply()
    }

    private fun makeFence(id: String, place: ContextLocationPlans.Place, radius: Double) = Geofence.Builder()
        .setRequestId(id).setCircularRegion(place.shape.center.latitude, place.shape.center.longitude, radius.toFloat())
        .setExpirationDuration(Geofence.NEVER_EXPIRE)
        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT).build()

    private fun schedule(c: Context, delay: Long) = ContextControlWake.schedule(c, ContextClock.wall() + maxOf(1L, delay))

    private fun trace(c: Context, generation: Long, result: String, reason: String? = null) {
        LocationTrace.recordAll(c, "registration_changed", JSONObject().put("generation", generation)
            .put("source", "geofence").put("result", result).apply { if (reason != null) put("reason", reason) })
    }
}
