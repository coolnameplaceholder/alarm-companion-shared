package com.openai.alarmcompanion.platform.context

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.openai.alarmcompanion.core.context.ContextClock
import org.json.JSONObject

internal interface ContextLocationProvider {
    fun request(request: LocationRequest, target: LocationCallback, success: () -> Unit, failure: () -> Unit)
    fun request(request: LocationRequest, target: PendingIntent, success: () -> Unit, failure: () -> Unit)
    fun remove(target: LocationCallback)
    fun remove(target: PendingIntent)
}

internal object ContextLocationProviders {
    @Volatile internal var factory: ((Context) -> ContextLocationProvider)? = null

    fun get(c: Context) = factory?.invoke(c) ?: object : ContextLocationProvider {
        private val client = LocationServices.getFusedLocationProviderClient(c)
        override fun request(request: LocationRequest, target: LocationCallback, success: () -> Unit, failure: () -> Unit) {
            try {
                client.requestLocationUpdates(request, target, Looper.getMainLooper())
                    .addOnSuccessListener { success() }.addOnFailureListener { failure() }
            } catch (_: SecurityException) {
                failure()
            }
        }
        override fun request(request: LocationRequest, target: PendingIntent, success: () -> Unit, failure: () -> Unit) {
            try {
                client.requestLocationUpdates(request, target).addOnSuccessListener { success() }.addOnFailureListener { failure() }
            } catch (_: SecurityException) {
                failure()
            }
        }
        override fun remove(target: LocationCallback) { client.removeLocationUpdates(target) }
        override fun remove(target: PendingIntent) { client.removeLocationUpdates(target) }
    }
}

/** Local, best-effort coverage when Android has not admitted a location foreground service. */
internal object ContextLocationFallback {
    private const val REQUEST = 201
    private const val ATTEMPT_MS = 45_000L
    private const val PASSIVE_TIMEOUT_MS = 30_000L
    private const val PASSIVE_RETRY_MS = 300_000L
    private var bootstrap: LocationCallback? = null
    private var bootstrapKey: String? = null
    private var bootstrapUntil = 0L
    private var bootstrapPrecision: ContextLocationPolicy.HighBudget? = null

    private fun prefs(c: Context) = c.getSharedPreferences(ContextSensorRegistry.PREFS, Context.MODE_PRIVATE)
    private fun token(c: Context) = "${ContextSensorRegistry.boot(c)}-${c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime}"

    fun accepts(c: Context, registration: String?): Boolean = registration != null && registration == token(c) &&
        ContextSensorRegistry.hasLocationPermission(c) && ContextSensorRegistry.hasPlaceCrossingInterest(c)

    private fun passive(c: Context, token: String, existing: Boolean): PendingIntent? {
        val intent = Intent(c, ContextEventReceiver::class.java).setAction(ContextSensorRegistry.ACTION_PASSIVE_LOCATION)
            .setData(Uri.parse("context://place-passive/$token/$REQUEST"))
        val flags = if (existing) PendingIntent.FLAG_NO_CREATE else PendingIntent.FLAG_UPDATE_CURRENT
        return PendingIntent.getBroadcast(c, REQUEST, intent, flags or PendingIntent.FLAG_MUTABLE)
    }

    @Synchronized fun reconcile(c: Context, genuineCue: Boolean = false) {
        if (ContextSensorRegistry.backendFactory != null && ContextLocationProviders.factory == null) return
        val targets = if (ContextSensorRegistry.hasLocationPermission(c)) ContextLocationPlans.targets(c).filter { it.crossing } else emptyList()
        val p = prefs(c)
        val now = SystemClock.elapsedRealtime()
        val previousToken = p.getString("place_passive_token", null)
        val token = token(c)
        if (previousToken != null && (previousToken != token || targets.isEmpty())) {
            passive(c, previousToken, existing = true)?.let { pending ->
                runCatching { ContextLocationProviders.get(c).remove(pending) }
                pending.cancel()
            }
            p.edit().remove("place_passive_token").remove("place_passive_status").remove("place_passive_retry").apply()
        }
        if (targets.isEmpty()) { cancelBootstrap(c); return }
        // Keep the passive PendingIntent so useful fixes can still arrive after process death.
        ensurePassive(c, token, now)
        val missing = targets.filter { it.testId != null || !it.row.cursor.hasFreshPlaceOrigin(now) }
        if (ContextConfirmationService.running) { cancelBootstrap(c); return }
        if (targets.any { it.row.mode == "live" && it.testId == null }) requestBackgroundWatch(c, token, now)
        val key = "$token:" + targets.map { it.scope }.sorted().joinToString()
        if (bootstrapKey != key || now >= bootstrapUntil) cancelBootstrap(c)
        if (genuineCue && bootstrapPrecision == null) cancelBootstrap(c)
        if (bootstrap != null || (missing.isEmpty() && !genuineCue)) return

        val same = p.getString("place_bootstrap_key", null) == key
        val retry = p.getLong("place_bootstrap_retry", 0L)
        if (same && retry > now && !genuineCue) { schedule(c, retry - now); return }
        val attempts = if (same) p.getInt("place_bootstrap_attempts", 0) + 1 else 1
        val delay = retryDelay(attempts)
        p.edit().putString("place_bootstrap_key", key)
            .putLong("place_bootstrap_retry", now + delay).putInt("place_bootstrap_attempts", attempts).apply()
        schedule(c, delay)
        requestBootstrap(c, key, now, genuineCue)
    }

    private fun requestBackgroundWatch(c: Context, token: String, now: Long) {
        // A timed window can open with the phone already inside both native
        // fences. Try the exempt background path without waiting for a transition.
        if (Build.VERSION.SDK_INT >= 31 &&
            c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) != true) return
        val p = prefs(c)
        val same = p.getString("place_watch_token", null) == token
        val retry = p.getLong("place_watch_retry", 0L)
        if (same && retry > now) { schedule(c, retry - now); return }
        val attempts = if (same) p.getInt("place_watch_attempts", 0) + 1 else 1
        val delay = retryDelay(attempts)
        // Persist the cooldown first because a denied start requests fallback again.
        p.edit().putString("place_watch_token", token).putLong("place_watch_retry", now + delay)
            .putInt("place_watch_attempts", attempts).apply()
        schedule(c, delay)
        ContextConfirmationService.start(c, "bootstrap")
    }

    private fun ensurePassive(c: Context, token: String, now: Long) {
        val p = prefs(c)
        val status = p.getString("place_passive_status", "off")
        if (status == "registered" && passive(c, token, existing = true) != null) return
        val deadline = p.getLong("place_passive_retry", 0L)
        if (now < deadline) { schedule(c, deadline - now); return }
        val pending = passive(c, token, existing = false)!!
        val epoch = p.getLong("place_passive_epoch", 0L) + 1L
        p.edit().putString("place_passive_token", token).putString("place_passive_status", "requested")
            .putLong("place_passive_retry", now + PASSIVE_TIMEOUT_MS).putLong("place_passive_epoch", epoch).apply()
        schedule(c, PASSIVE_TIMEOUT_MS)
        val provider = ContextLocationProviders.get(c)
        val request = LocationRequest.Builder(Priority.PRIORITY_PASSIVE, 120_000L)
            .setMinUpdateIntervalMillis(10_000L).setMaxUpdateAgeMillis(0).build()
        val failure = {
            synchronized(this) {
                if (p.getString("place_passive_token", null) == token && p.getLong("place_passive_epoch", 0L) == epoch &&
                    p.getString("place_passive_status", null) == "requested") {
                    p.edit().putString("place_passive_status", "failed")
                        .putLong("place_passive_retry", SystemClock.elapsedRealtime() + PASSIVE_RETRY_MS).apply()
                    providerFailure(c, "passive")
                    schedule(c, PASSIVE_RETRY_MS)
                }
            }
        }
        runCatching {
            provider.request(request, pending, {
                synchronized(this) {
                    if (p.getString("place_passive_token", null) != token) runCatching { provider.remove(pending) }
                    else if (p.getLong("place_passive_epoch", 0L) == epoch && p.getString("place_passive_status", null) == "requested") {
                        p.edit().putString("place_passive_status", "registered").remove("place_passive_retry").apply()
                    }
                }
            }, failure)
        }.onFailure { failure() }
    }

    private fun requestBootstrap(c: Context, key: String, now: Long, genuineCue: Boolean) {
        val provider = ContextLocationProviders.get(c)
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                if (!current(this)) return
                result.locations.forEach { ContextConfirmationService.observe(c, it, "bootstrap") }
            }
        }
        val precision = if (genuineCue) {
            val normal = ContextLocationPolicy.reserveHigh(c, now, ATTEMPT_MS)
            if (normal.until - now < 25_000L) {
                ContextLocationPolicy.returnUnused(c, normal, now)
                ContextLocationPolicy.reserveHigh(c, now, ATTEMPT_MS, forCue = true)
            } else normal
        } else null
        val duration = precision?.let { it.until - now } ?: ATTEMPT_MS
        bootstrap = callback
        bootstrapKey = key
        bootstrapUntil = now + duration
        bootstrapPrecision = precision
        val priority = if (precision != null) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY
        val request = LocationRequest.Builder(priority, 5_000L)
            .setMinUpdateIntervalMillis(3_000L).setMaxUpdateAgeMillis(0).setDurationMillis(duration).build()
        val failure = {
            synchronized(this) {
                if (bootstrap === callback) { cancelBootstrap(c); providerFailure(c, "bootstrap") }
            }
        }
        runCatching { provider.request(request, callback, {}, failure) }.onFailure { failure() }
    }

    @Synchronized private fun current(callback: LocationCallback) = bootstrap === callback && SystemClock.elapsedRealtime() < bootstrapUntil

    private fun cancelBootstrap(c: Context) {
        bootstrap?.let { callback -> runCatching { ContextLocationProviders.get(c).remove(callback) } }
        bootstrap = null
        bootstrapKey = null
        bootstrapUntil = 0
        bootstrapPrecision?.let { ContextLocationPolicy.returnUnused(c, it, SystemClock.elapsedRealtime()) }
        bootstrapPrecision = null
    }

    @Synchronized fun retry(c: Context) {
        cancelBootstrap(c)
        prefs(c).edit().remove("place_bootstrap_key").remove("place_passive_retry").remove("place_watch_token").apply()
    }

    private fun retryDelay(attempts: Int): Long = when (attempts) { 1 -> 120_000L; 2 -> 300_000L; else -> 900_000L }

    private fun schedule(c: Context, delay: Long) = ContextControlWake.schedule(c, ContextClock.wall() + maxOf(1L, delay))

    private fun providerFailure(c: Context, source: String) {
        LocationTrace.recordAll(c, "provider_failure", JSONObject().put("source", source).put("reason", "provider_request_failed"))
    }
}
