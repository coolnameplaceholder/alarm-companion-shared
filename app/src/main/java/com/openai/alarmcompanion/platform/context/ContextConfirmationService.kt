package com.openai.alarmcompanion.platform.context

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.openai.alarmcompanion.core.context.ContextActivity
import com.openai.alarmcompanion.core.context.ContextClock
import com.openai.alarmcompanion.core.context.ContextEvidence
import com.openai.alarmcompanion.core.context.EvidenceKind
import com.openai.alarmcompanion.core.context.GeoPoint
import com.openai.alarmcompanion.core.context.PlaceGeometry
import com.openai.alarmcompanion.core.context.PlaceSide
import com.openai.alarmcompanion.reconcile.ConditionalRuntime
import org.json.JSONObject

/** Quiet location watch. Geofences and activity transitions start it; measured fixes decide sampling. */
class ContextConfirmationService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val provider by lazy { ContextLocationProviders.get(this) }
    private val recheck = Runnable { reconcileSampling() }
    private var callback: LocationCallback? = null
    private var rate: ContextLocationRate? = null
    private var latest: Location? = null
    private var movementAnchor: Location? = null
    private var stationarySince = 0L
    private var lastReliableFix = 0L
    private var requestStarted = 0L
    private var requestDeadline = 0L
    private var retryAt = 0L
    private var precision: ContextLocationPolicy.HighBudget? = null
    private val preciseUntil get() = precision?.until ?: 0L
    private var preciseRetryAt = 0L
    private var urgentUntil = 0L
    private var cueReserveRequested = false
    private var legacyUntil = 0L
    private var foregroundReady = false
    private var budgetReported = false
    private val approaches = mutableMapOf<String, Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("context_confirmation", "Context sensing", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Location checks while an eligible place reminder is waiting"
            setSound(null, null)
            enableVibration(false)
        })
        val notification = NotificationCompat.Builder(this, "context_confirmation")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation).setContentTitle("Watching for place reminders")
            .setContentText("Location checks are active").setOngoing(true).setSilent(true).build()
        foregroundReady = runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(0xC071, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(0xC071, notification)
        }.isSuccess
        if (foregroundReady) active = this
        else degraded(this, "foreground_promotion_failed", "fused")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val targets = ContextLocationPlans.targets(this)
        if (!foregroundReady || !ContextSensorRegistry.hasLocationPermission(this) || targets.isEmpty()) {
            if (!foregroundReady) ContextLocationFallback.reconcile(this, genuineCue = true)
            stopSelf()
            return START_NOT_STICKY
        }
        val now = SystemClock.elapsedRealtime()
        val source = intent?.getStringExtra("source") ?: if (intent == null) "fused" else "user"
        val ids = intent?.getStringArrayListExtra("fences").orEmpty()
        val direction = intent?.getStringExtra("direction")
        val near = proximity(targets, now)
        if (source == "geofence") {
            ids.filter { it.endsWith(ContextGeofences.APPROACH_SUFFIX) }.forEach { id ->
                if (direction == "enter" || direction == "dwell") approaches[id] = now + APPROACH_HINT_MS
                else approaches.remove(id)
            }
        }
        val configuredFence = source == "geofence" && ids.any { !it.endsWith(ContextGeofences.APPROACH_SUFFIX) }
        val motionStart = source == "activity_transition" && intent?.getBooleanExtra("moving_transition", false) == true
        if (configuredFence || (motionStart && (near.near || !near.hasFix))) {
            priorityCue("$source:$direction:${ids.sorted().joinToString()}", now,
                intent?.getLongExtra("event_elapsed", now) ?: now)
        } else if ((near.near || !near.hasFix) && urgentUntil <= now) {
            urgentUntil = now + ContextLocationPolicy.HIGH_CUE_MS
        }
        if (targets.none { it.crossing } && legacyUntil <= now) legacyUntil = now + LEGACY_CHECK_MS
        ContextLocationFallback.reconcile(this)
        reconcileSampling()
        return if (targets.any { it.crossing && it.testId == null }) START_STICKY else START_NOT_STICKY
    }

    private data class Proximity(val near: Boolean, val approach: Boolean, val hasFix: Boolean)

    private fun priorityCue(key: String, now: Long, event: Long) {
        if (!ContextLocationPolicy.admitCue(this, key, now, event)) return
        urgentUntil = maxOf(urgentUntil, now + ContextLocationPolicy.HIGH_CUE_MS)
        // Normal coverage and overlapping cues share an active request. A new cue can
        // bypass cooldown or the exhausted routine budget when no precise request is active.
        if (preciseUntil - now < MIN_PRECISION_FOR_CUE_MS) cueReserveRequested = true
    }

    private fun proximity(targets: List<ContextLocationPlans.Target>, now: Long): Proximity {
        val fix = latest?.takeIf { now - elapsed(it) in 0..FIX_TTL_MS && it.accuracy <= PROXIMITY_ACCURACY_M }
        val refs = targets.filter { it.crossing }.flatMap { it.places }.distinct()
        approaches.entries.removeAll { it.value <= now }
        var approach = refs.any { (approaches[it.fenceId + ContextGeofences.APPROACH_SUFFIX] ?: 0) > now }
        var near = false
        if (fix != null) for (ref in refs) {
            val place = ContextLocationPlans.place(this, ref) ?: continue
            val distance = PlaceGeometry.distance(place.shape.center, GeoPoint(fix.latitude, fix.longitude)) - fix.accuracy
            if (distance <= place.approachRadius) approach = true
            if (distance <= place.nearRadius) near = true
        }
        return Proximity(near, approach, fix != null)
    }

    private fun reconcileSampling() {
        if (!foregroundReady) return
        handler.removeCallbacks(recheck)
        val targets = ContextLocationPlans.targets(this)
        val now = SystemClock.elapsedRealtime()
        val crossing = targets.any { it.crossing }
        if (targets.isEmpty() || !ContextSensorRegistry.hasLocationPermission(this) || (!crossing && now >= legacyUntil)) {
            stopSelf()
            return
        }
        if (preciseUntil != 0L && now >= preciseUntil) {
            precision = null
            preciseRetryAt = maxOf(preciseRetryAt, now + ContextLocationPolicy.HIGH_COOLDOWN_MS)
        }
        val proximity = proximity(targets, now)
        val moving = (motion?.let { now - it.elapsed in 0..MOTION_TTL_MS && it.moving } == true) ||
            (latest?.let { now - elapsed(it) in 0..MOTION_TTL_MS && it.hasSpeed() && it.speed >= 1.2f } == true)
        val knownStill = motion?.let { now - it.elapsed in 0..MOTION_TTL_MS && !it.moving } == true
        val stationary = stationarySince > 0 && now - stationarySince >= (if (knownStill) 30_000L else STATIONARY_MS)
        val cue = now < urgentUntil || !crossing
        val nearAndActive = proximity.near && (!stationary || moving)
        val wantsHigh = nearAndActive || cue
        if (!wantsHigh) { endPrecision(now); budgetReported = false }
        if (wantsHigh && preciseUntil == 0L && (now >= preciseRetryAt || cueReserveRequested) && now >= retryAt) {
            val burst = if (proximity.near) ContextLocationPolicy.HIGH_BURST_MS else ContextLocationPolicy.HIGH_CUE_MS
            val routine = ContextLocationPolicy.reserveHigh(this, now, burst)
            val budget = if (routine.until - now < MIN_PRECISION_FOR_CUE_MS && cueReserveRequested) {
                ContextLocationPolicy.returnUnused(this, routine, now)
                ContextLocationPolicy.reserveHigh(this, now, ContextLocationPolicy.HIGH_CUE_MS, forCue = true)
            } else routine
            cueReserveRequested = false
            if (budget.until == 0L) {
                preciseRetryAt = budget.retryAt
                if (!budgetReported) degraded(this, "high_accuracy_budget", "fused")
                budgetReported = true
            } else { precision = budget; preciseRetryAt = 0L; budgetReported = false }
        }
        val selected = ContextLocationPolicy.rate(nearAndActive,
            proximity.near || (proximity.approach && (!stationary || moving)), moving, cue, preciseUntil > now)
        val deadline = if (selected == ContextLocationRate.PRECISE) preciseUntil else 0L
        if ((callback == null || rate != selected || requestDeadline != deadline) && now >= retryAt) {
            subscribe(selected, now, deadline)
        }
        val timeWithoutFix = now - maxOf(requestStarted, lastReliableFix)
        val timeout = maxOf(NO_FIX_MS, (rate ?: selected).intervalMs * 2)
        val stalled = callback
        if (stalled != null && timeWithoutFix > timeout) {
            providerFailed(stalled, "provider_timeout")
            return
        }
        val next = listOfNotNull(now + RECHECK_MS,
            preciseUntil.takeIf { it > now }, preciseRetryAt.takeIf { it > now }, retryAt.takeIf { it > now },
            urgentUntil.takeIf { it > now }, legacyUntil.takeIf { !crossing && it > now },
            targets.filter { it.testId == null }.mapNotNull { it.row.cursor.activeOccurrenceEndsAtMs }
                .filter { it != Long.MAX_VALUE }.minOrNull()?.let { now + maxOf(1L, it - ContextClock.wall()) }).min()
        handler.postDelayed(recheck, maxOf(1L, next - now))
    }

    private fun subscribe(requested: ContextLocationRate, now: Long, deadline: Long) {
        callback?.let { runCatching { provider.remove(it) } }
        requestStarted = now
        requestDeadline = deadline
        val samplingResult = if (requested == ContextLocationRate.PRECISE) "high_accuracy" else "balanced"
        var acknowledged = false
        val next = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                if (callback !== this) return
                result.locations.forEach { location ->
                    val now = SystemClock.elapsedRealtime()
                    if (rejection(location, now) == null &&
                        (latest == null || elapsed(location) > elapsed(latest!!))) {
                        val anchor = movementAnchor
                        val displacement = anchor?.let { PlaceGeometry.distance(GeoPoint(location.latitude, location.longitude),
                            GeoPoint(it.latitude, it.longitude)) }
                        val snapshot = Location(location)
                        latest = snapshot
                        val moved = anchor != null && displacement != null &&
                            displacement >= maxOf(12.0, (anchor.accuracy + location.accuracy).toDouble() * 0.6)
                        if (anchor == null || moved || location.accuracy * 2 < anchor.accuracy) {
                            movementAnchor = snapshot
                            stationarySince = 0L
                            if (moved && proximity(ContextLocationPlans.targets(this@ContextConfirmationService), now).near)
                                priorityCue("location_movement", now, elapsed(location))
                        } else if (stationarySince == 0L) {
                            stationarySince = elapsed(anchor)
                        }
                        lastReliableFix = now
                    }
                    val activeSampling = samplingResult.takeIf { acknowledged && (deadline == 0L || now < deadline) }
                    observe(this@ContextConfirmationService, location, "fused", emptySet(), activeSampling)
                }
                reconcileSampling()
            }
        }
        callback = next
        rate = requested
        val request = LocationRequest.Builder(requested.priority, requested.intervalMs)
            .setMinUpdateIntervalMillis(requested.intervalMs).setMaxUpdateAgeMillis(0).setMaxUpdateDelayMillis(0)
            .apply { if (deadline != 0L) setDurationMillis(maxOf(1L, deadline - now)) }.build()
        LocationTrace.recordAll(this, "sampling_changed", JSONObject().put("source", "fused")
            .put("interval_ms", requested.intervalMs).put("result", "requested"))
        val accepted = {
            handler.post {
                if (callback === next) {
                    acknowledged = true
                    LocationTrace.recordAll(this, "sampling_changed", JSONObject().put("source", "fused")
                        .put("interval_ms", requested.intervalMs).put("result", samplingResult))
                }
            }
            Unit
        }
        val failed = { handler.post { providerFailed(next) }; Unit }
        runCatching { provider.request(request, next, accepted, failed) }.onFailure { failed() }
    }

    private fun providerFailed(failed: LocationCallback, reason: String = "provider_request_failed") {
        if (callback !== failed) return
        runCatching { provider.remove(failed) }
        callback = null
        val now = SystemClock.elapsedRealtime()
        if (rate == ContextLocationRate.PRECISE) {
            endPrecision(now)
            preciseRetryAt = now + 30_000L
        } else retryAt = now + 30_000L
        LocationTrace.recordAll(this, "provider_failure", JSONObject().put("source", "fused").put("reason", reason))
        reconcileSampling()
    }

    override fun onDestroy() {
        if (active === this) active = null
        foregroundReady = false
        handler.removeCallbacksAndMessages(null)
        callback?.let { runCatching { provider.remove(it) } }
        callback = null
        endPrecision(SystemClock.elapsedRealtime())
        LocationTrace.recordAll(this, "sampling_changed", JSONObject().put("source", "fused").put("result", "off"))
        super.onDestroy()
    }

    private fun endPrecision(now: Long) {
        precision?.let { ContextLocationPolicy.returnUnused(this, it, now) }
        precision = null
    }

    companion object {
        private const val MAX_FIX_AGE_MS = 120_000L
        private const val FIX_TTL_MS = 180_000L
        private const val MOTION_TTL_MS = 180_000L
        private const val STATIONARY_MS = 60_000L
        private const val APPROACH_HINT_MS = 900_000L
        private const val PROXIMITY_ACCURACY_M = 300f
        private const val LEGACY_CHECK_MS = 120_000L
        private const val NO_FIX_MS = 45_000L
        private const val RECHECK_MS = 30_000L
        private const val MIN_PRECISION_FOR_CUE_MS = 25_000L
        private data class Motion(val elapsed: Long, val moving: Boolean)
        @Volatile private var motion: Motion? = null
        @Volatile private var active: ContextConfirmationService? = null
        internal val running get() = active != null

        internal fun targetsChanged() {
            active?.let { service ->
                service.handler.removeCallbacks(service.recheck)
                service.handler.post(service.recheck)
            }
        }

        internal fun motion(observation: MotionObservation) {
            if (observation.confidence < 50 || observation.activity == ContextActivity.UNKNOWN) return
            val moving = observation.activity in setOf(ContextActivity.WALKING, ContextActivity.ON_FOOT,
                ContextActivity.RUNNING, ContextActivity.IN_VEHICLE) && observation.transition != "exit"
            if (observation.elapsed >= (motion?.elapsed ?: -1L)) motion = Motion(observation.elapsed, moving)
            targetsChanged()
        }

        fun startForUser(c: Context) = start(c, "user")

        internal fun start(c: Context, source: String, ids: Set<String> = emptySet(), direction: String? = null,
                           moving: Boolean = false, eventElapsed: Long = SystemClock.elapsedRealtime()) {
            if (ContextLocationPlans.targets(c).none { target -> ids.isEmpty() || target.places.any {
                    it.fenceId in ids || (target.crossing && it.fenceId + ContextGeofences.APPROACH_SUFFIX in ids)
                } }) return
            if (!ContextSensorRegistry.hasLocationPermission(c)) { degraded(c, "permission_missing", source); return }
            val intent = Intent(c, ContextConfirmationService::class.java).putExtra("source", source)
                .putStringArrayListExtra("fences", ArrayList(ids)).putExtra("direction", direction).putExtra("moving_transition", moving)
                .putExtra("event_elapsed", eventElapsed)
            runCatching { c.startForegroundService(intent) }.onFailure {
                degraded(c, "foreground_start_denied", source)
                ContextDiagnostics.event(c, "location_service_restricted")
                val now = SystemClock.elapsedRealtime()
                val cue = moving || (source == "geofence" && ids.any { !it.endsWith(ContextGeofences.APPROACH_SUFFIX) })
                val preciseCue = cue && ContextLocationPolicy.admitCue(c, "$source:$direction:${ids.sorted().joinToString()}",
                    now, eventElapsed)
                ContextLocationFallback.reconcile(c, genuineCue = preciseCue)
            }
        }

        private fun elapsed(location: Location) = location.elapsedRealtimeNanos / 1_000_000L

        private fun rejection(location: Location, received: Long): String? = when {
            !location.hasAccuracy() -> "missing_accuracy"
            !location.accuracy.isFinite() || location.accuracy <= 0 || location.latitude !in -90.0..90.0 ||
                location.longitude !in -180.0..180.0 -> "invalid_sample"
            elapsed(location) > received -> "future"
            elapsed(location) < 0 || received - elapsed(location) > MAX_FIX_AGE_MS -> "stale"
            else -> null
        }

        fun observe(context: Context, location: Location) = observe(context, location, "fused")

        internal fun observe(context: Context, location: Location, source: String, ids: Set<String> = emptySet()) =
            observe(context, location, source, ids, null)

        private fun observe(context: Context, location: Location, source: String, ids: Set<String>, activeSampling: String?) {
            val targets = ContextLocationPlans.targets(context)
            val received = SystemClock.elapsedRealtime()
            val event = elapsed(location)
            val rejection = rejection(location, received)
            val fix = GeoPoint(location.latitude, location.longitude)
            val wall = ContextClock.wall() - (received - event)
            fun traceFields() = JSONObject().put("source", source).apply {
                if (event in 1..received && wall > 0L) put("fix_at", wall).put("delay_ms", received - event)
            }
            val store = ConditionalRuntime.store(context)
            for (target in targets) {
                val row = target.row
                for (ref in target.places) {
                    if (ids.isNotEmpty() && ref.fenceId !in ids && ref.fenceId + ContextGeofences.APPROACH_SUFFIX !in ids) continue
                    if (rejection != null) {
                        if (target.crossing) LocationTrace.record(context, row.planId, "location_rejected",
                            traceFields().put("reason", rejection))
                        continue
                    }
                    val shape = ContextLocationPlans.place(context, ref)?.shape ?: continue
                    val assessment = PlaceGeometry.assess(shape, fix, location.accuracy.toDouble())
                    if (target.crossing) LocationTrace.record(context, row.planId, "location_observed", traceFields()
                        .put("result", activeSampling)
                        .put("side", assessment.side.name).put("accuracy_m", location.accuracy.toDouble())
                        .put("distance_m", PlaceGeometry.distance(shape.center, fix)))
                    val prior = if (target.kind == "property_departure_vehicle" && ref == target.places.first()) {
                        store.evidence(ContextConditionTest.evidenceKey(context, row.planId)).lastOrNull {
                            it.kind == EvidenceKind.PLACE && it.placeId == ref.id && it.placeRevision == ref.revision &&
                                it.generation == row.cursor.generation && it.bootId == row.cursor.bootId &&
                                it.stageId == target.stage.getString("stage_id") && it.elapsedMs < event &&
                                it.placeSide == PlaceSide.INSIDE && it.latitude != null && it.longitude != null
                        }
                    } else null
                    val displacement = prior?.let { PlaceGeometry.distance(GeoPoint(it.latitude!!, it.longitude!!), fix).toFloat() }
                    // The same measured fix may come from a geofence, passive or foreground callback.
                    // One evidence source identity deduplicates the repeated timestamp and values.
                    val evidence = ContextEvidence(EvidenceKind.PLACE, "fused", row.cursor.generation, row.cursor.bootId,
                        event, received, wall, row.hash, target.stage.getString("stage_id"), ref.id, ref.revision,
                        assessment.side, accuracyMeters = location.accuracy, distanceBeyondOuterMeters = assessment.distanceBeyondOuterMeters.toFloat(),
                        displacementFromInsideMeters = displacement, latitude = fix.latitude, longitude = fix.longitude)
                    if (target.testId != null) ContextConditionTest.acceptBatch(context, row.planId, listOf(evidence))
                    else ConditionalRuntime.evidence(context, row.planId, evidence)
                }
            }
        }

        private fun degraded(c: Context, reason: String, source: String) {
            LocationTrace.recordAll(c, "sensing_degraded", JSONObject().put("source", source).put("reason", reason))
        }
    }
}
