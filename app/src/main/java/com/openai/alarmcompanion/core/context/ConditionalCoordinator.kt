package com.openai.alarmcompanion.core.context

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.platform.context.ContextDiagnostics
import com.openai.alarmcompanion.platform.context.ContextReceiptWake
import com.openai.alarmcompanion.platform.context.LocationTrace
import com.openai.alarmcompanion.platform.DailyArrivalWake
import com.openai.alarmcompanion.reconcile.ConditionalProtocol
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

interface ContextAlarmSink {
    fun current(alarmId:String):AlarmRecord?
    fun schedule(command:ScheduleAlarmCommand):DeviceMutationResult
    fun cancel(command:CancelAlarmCommand):DeviceMutationResult
    fun exactReady():Boolean
    fun dailyAlarm(cycle: ContextDailyCycle): DailyAlarmCheckpoint? = null
    fun queueDailyArrival(cycle: ContextDailyCycle, qualifiedAt: Long): Boolean = false
    fun recoverDailyArrival(cycle: ContextDailyCycle, now: Long) = Unit
    fun suppressDaily(cycle: ContextDailyCycle) = Unit
}

class AndroidContextAlarmSink(private val context:Context):ContextAlarmSink {
    override fun current(alarmId:String)=ServiceLocator.store(context).getAlarm(alarmId)
    override fun schedule(command:ScheduleAlarmCommand)=ServiceLocator.coordinator(context).schedule(command)
    override fun cancel(command:CancelAlarmCommand)=ServiceLocator.coordinator(context).cancel(command)
    override fun exactReady()=ServiceLocator.readiness(context).snapshot().exactAlarmCapable
    override fun dailyAlarm(cycle: ContextDailyCycle) = ServiceLocator.store(context).dailyAlarm(cycle.alarmId,cycle.alarmRevision)
    override fun queueDailyArrival(cycle: ContextDailyCycle,qualifiedAt:Long):Boolean =
        AlarmMutationLocks.withAlarmLock(cycle.alarmId) {
            val checkpoint = ServiceLocator.store(context).qualifyDailyArrival(
                cycle.alarmId,cycle.alarmRevision,cycle.alarm,qualifiedAt,qualifiedAt+5_000L
            ) ?: return@withAlarmLock false
            DailyArrivalWake.schedule(context,checkpoint,qualifiedAt)
        }
    override fun recoverDailyArrival(cycle: ContextDailyCycle,now:Long) {
        AlarmMutationLocks.withAlarmLock(cycle.alarmId) {
            val store = ServiceLocator.store(context)
            if (store.getHighestRevision(cycle.alarmId) == cycle.alarmRevision && store.getAlarm(cycle.alarmId)?.state == AlarmState.ARMED)
                store.dailyAlarm(cycle.alarmId,cycle.alarmRevision)?.let { DailyArrivalWake.schedule(context,it,now) }
        }
    }
    override fun suppressDaily(cycle: ContextDailyCycle) {
        AlarmMutationLocks.withAlarmLock(cycle.alarmId) {
            val store = ServiceLocator.store(context)
            store.suppressDailyAlarm(cycle.alarmId,cycle.alarmRevision,cycle.alarm)
            if ((store.getHighestRevision(cycle.alarmId) ?: 0) <= cycle.alarmRevision)
                runCatching { DailyArrivalWake.cancel(context,cycle.alarmId) }
        }
    }
}

class ConditionalCoordinator(
    private val context: Context,
    private val store: SqliteConditionalStore,
    private val reducer: ConditionalReducer = ConditionalReducer(),
    private val outputGate: ContextOutputGate = ContextOutputRelease.gate(),
    private val now: () -> Long = ContextClock::wall,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val alarmSink:ContextAlarmSink = AndroidContextAlarmSink(context)
) {
    companion object { private val locks = ConcurrentHashMap<String, Any>() }
    private fun <T> locked(id: String, block: () -> T): T = synchronized(locks.computeIfAbsent(id) { Any() }, block)
    private fun bootId(): String = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0).toString()
    private fun observedAt() = Instant.ofEpochMilli(now()).toString()
    private fun wakeReceipts(force: Boolean = true) { runCatching { ContextReceiptWake.enqueue(context,force) } }
    private fun trace(planId: String, code: String, fields: JSONObject = JSONObject()) {
        runCatching { LocationTrace.record(context, planId, code, fields) }
    }
    private fun traceState(planId: String, before: ContextState, after: ContextState) {
        if (before != after) trace(planId, "state_changed",
            JSONObject().put("previous_state", before.name).put("state", after.name))
    }
    private fun placeReady(plan:ContextPlan)=plan.stages.all { stage ->
        stage.condition.kind !in setOf(ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT) ||
            store.place(stage.condition.placeId ?: "",stage.condition.placeRevision ?: 0)?.optString("calibration_status")=="calibrated"
    }

    fun apply(desired: ConditionalProtocol.Desired): Boolean = locked(desired.plan.id) {
        val plan = desired.plan
        var old = store.get(plan.id)
        val oldPlan = old?.let(::parsePlan)
        if (old == null || plan.desiredRevision > old.revision) {
            val prior = oldPlan?.dailyCycle
            val revoked = if (plan.canceled) prior ?: plan.dailyCycle
                else prior?.takeIf { it.alarmRevision != plan.dailyCycle?.alarmRevision || it.alarmId != plan.dailyCycle.alarmId }
            revoked?.let(alarmSink::suppressDaily)
        }
        if (oldPlan != null && completeDaily(oldPlan)) old = store.get(plan.id)
        val generation = (old?.cursor?.generation ?: 0L) + 1L
        val unavailable = desired.mode == "live" && (!outputGate.allows(plan)||!placeReady(plan))
        val outputUnavailable = desired.mode == "live" && plan.delivery != "calendar_only" && !alarmSink.exactReady()
        val state = when { plan.canceled -> ContextState.CANCELED; old?.consumed==true || desired.consumed -> ContextState.COMMITTED; unavailable || outputUnavailable -> ContextState.UNAVAILABLE; else -> ContextState.ARMING }
        val cursor = ContextCursor(0,emptySet(),now(),elapsed(),generation,bootId(),state,
            if(unavailable) { if(!outputGate.allows(plan))"context_output_disabled" else "place_calibration_required" } else if(outputUnavailable)"output_unavailable" else null,old?.consumed==true || desired.consumed)
        val applied = store.apply(plan,desired.definitionJson,desired.mode,cursor,observedAt(),desired.consumed)
        if (applied && (old == null || old.revision != plan.desiredRevision)) {
            ContextDiagnostics.clearObservation(context,plan.id)
            if (old != null && plan.stages.getOrNull(old.cursor.stageOrdinal)?.condition?.kind?.crossingDestination != null)
                traceState(plan.id, old.cursor.state, state)
            wakeReceipts(force = plan.dailyCycle == null || plan.canceled)
        }
        if (applied && old != null && old.consumed && plan.canceled) cancelActivation(plan.id)
        applied
    }

    fun accept(planId: String, evidence: ContextEvidence) = acceptBatch(planId,listOf(evidence))

    /** Admit the entire callback under one plan lock before reducing its evidence once. */
    fun acceptBatch(planId: String, evidence: List<ContextEvidence>) {
        if(evidence.isEmpty())return
        locked(planId) {
            val stored = store.get(planId)
            val plan = stored?.let(::parsePlan)
            val current = if (stored != null && plan != null) preparePlacePolicy(plan, stored) else stored
            val wall=now();val uptime=elapsed()
            val cursor=current?.cursor
            val stage=cursor?.stageOrdinal?.let { plan?.stages?.getOrNull(it) }
            val condition = stage?.condition
            val destination = condition?.kind?.crossingDestination
            var newestDestination: Long? = null
            var placeAdmitted = false
            val occurrence=cursor?.let { activeCursor ->
                plan?.timezone?.let { timezone -> stage?.windows?.occurrences(ZoneId.of(timezone),wall) }?.firstOrNull {
                    !it.skipped && it.id !in activeCursor.closedOccurrenceIds &&
                        wall >= maxOf(it.startsAtMs,activeCursor.activationEpochMs) && wall < it.endsAtMs
                }
            }
            val seen=store.evidence(planId).groupBy { WalkingEpisode.bucket(it) }.mapValues { it.value.toMutableList() }.toMutableMap()
            fun meaning(sample:ContextEvidence)=listOf(sample.activity,sample.confidence,sample.placeSide,
                sample.placeRevision,sample.accuracyMeters,sample.distanceBeyondOuterMeters,
                sample.displacementFromInsideMeters,sample.latitude,sample.longitude,sample.detail)
            evidence.forEachIndexed { index, sample ->
                val reason=when {
                    index>=256 -> "invalid_sample"
                    current==null || plan==null -> "invalid_sample"
                    current.consumed || current.canceled || current.cursor.state in setOf(ContextState.EXHAUSTED,ContextState.CANCELED,ContextState.UNAVAILABLE) -> "inactive"
                    current.mode=="live" && (!outputGate.allows(plan)||!placeReady(plan)) -> "inactive"
                    sample.definitionHash!=current.hash -> "wrong_generation"
                    sample.bootId!=current.cursor.bootId -> "wrong_boot"
                    sample.generation!=current.cursor.generation -> "wrong_generation"
                    sample.stageId!=stage?.id -> "wrong_stage"
                    sample.elapsedMs<current.cursor.activationElapsedMs || sample.atEpochMs<current.cursor.activationEpochMs -> "before_activation"
                    sample.elapsedMs>uptime || sample.receivedElapsedMs>uptime || sample.atEpochMs>wall -> "future"
                    sample.receivedElapsedMs<sample.elapsedMs ||
                        sample.receivedElapsedMs-sample.elapsedMs>WalkingEpisode.MAX_DELIVERY_AGE_MS ||
                        uptime-sample.elapsedMs>WalkingEpisode.MAX_DELIVERY_AGE_MS ||
                        wall-sample.atEpochMs>WalkingEpisode.MAX_DELIVERY_AGE_MS -> "stale"
                    occurrence==null || sample.atEpochMs<occurrence.startsAtMs || sample.atEpochMs>=occurrence.endsAtMs -> "outside_window"
                    else -> null
                }
                var admitted = false
                var rejection = reason
                if(reason!=null) ContextDiagnostics.evidence(context,planId,false,reason)
                else {
                    val bucket=WalkingEpisode.bucket(sample)
                    val conflict=seen[bucket]?.any { meaning(it)!=meaning(sample) }==true
                    val inserted=store.addEvidence(planId,sample)
                    if(inserted)seen.getOrPut(bucket){mutableListOf()}.add(sample)
                    admitted = inserted && !conflict
                    rejection = if (conflict) "conflict" else if (inserted) null else "duplicate"
                    ContextDiagnostics.evidence(context,planId,admitted,rejection)
                }
                if (destination != null && sample.kind == EvidenceKind.PLACE) {
                    val fields = JSONObject().put("reason", rejection).put("side", sample.placeSide?.name)
                        .put("fix_at",sample.atEpochMs).put("delay_ms",maxOf(0L,uptime-sample.elapsedMs))
                    sample.accuracyMeters?.takeIf { it.isFinite() && it > 0 }?.let { fields.put("accuracy_m", it.toDouble()) }
                    trace(planId, if (admitted) "location_admitted" else "location_rejected", fields)
                    if (admitted && sample.placeId == condition.placeId && sample.placeRevision == condition.placeRevision) {
                        placeAdmitted = true
                        if (sample.placeSide == destination && uptime - sample.elapsedMs <= 20_000L)
                            newestDestination = maxOf(newestDestination ?: Long.MIN_VALUE, sample.elapsedMs)
                    }
                }
            }
            if(current!=null && plan!=null && occurrence!=null && !current.consumed && !current.canceled &&
                current.cursor.state!=ContextState.UNAVAILABLE && (current.mode!="live" || outputGate.allows(plan))) {
                evaluateLocked(plan, current, newestDestination, placeAdmitted)
            }
        }
    }

    private fun parsePlan(current:SqliteConditionalStore.StoredPlan):ContextPlan?=runCatching {
        ConditionalProtocol.desired(JSONObject().put("version","1")
            .put("plans",org.json.JSONArray().put(JSONObject().put("plan_id",current.planId)
                .put("desired_revision",current.revision).put("definition_hash",current.hash)
                .put("grant_id",current.grantId).put("device_id",current.deviceId)
                .put("definition_json",current.definitionJson)))
            .put("places",org.json.JSONArray()).toString()).plans.single().plan
    }.getOrNull()

    fun tick() {
        store.all().forEach { stored -> locked(stored.planId) {
            val current=store.get(stored.planId)?:return@locked
            if(current.consumed||current.canceled)return@locked
            // The local test owns its frozen stage and diagnostic progress until it ends.
            if(com.openai.alarmcompanion.platform.context.ContextConditionTest.isWaiting(context,current.planId))return@locked
            val mode=current.mode
            val plan=parsePlan(current)?:return@locked
            if (completeDaily(plan)) return@locked
            if(mode=="live"&&!outputGate.allows(plan))return@locked
            plan.dailyCycle?.let { alarmSink.recoverDailyArrival(it,now()) }
            evaluateLocked(plan, preparePlacePolicy(plan,current))
        } }
        drainDispatch()
    }

    /** Called only after releasing the native alarm lock. Boot and ordinary ticks can recover it. */
    fun dailyAlarmFired(alarmId: String) {
        for (candidate in store.all()) locked(candidate.planId) {
            val row = store.get(candidate.planId) ?: return@locked
            if (row.consumed || row.canceled) return@locked
            val plan = parsePlan(row) ?: return@locked
            if (plan.dailyCycle?.alarmId == alarmId) completeDaily(plan)
        }
    }

    private fun completeDaily(plan: ContextPlan): Boolean {
        val native = plan.dailyCycle?.let(alarmSink::dailyAlarm) ?: return false
        val completed = store.completeDaily(plan,native,
            Instant.ofEpochMilli(maxOf(now(),native.firstFiredAtEpochMs ?: return false)).toString())
        if (completed) wakeReceipts()
        return completed
    }

    /** An in-place upgrade must not finish an arrival using a previous policy's retained fixes. */
    private fun preparePlacePolicy(plan: ContextPlan, stored: SqliteConditionalStore.StoredPlan): SqliteConditionalStore.StoredPlan {
        val cursor = stored.cursor
        if (stored.consumed || stored.canceled ||
            cursor.state == ContextState.EXHAUSTED || plan.stages.getOrNull(cursor.stageOrdinal)?.condition?.kind?.crossingDestination == null) return stored
        val boot = bootId()
        if (cursor.placePolicyVersion == PLACE_OBSERVATION_POLICY_VERSION && cursor.bootId == boot) return stored
        val reset = cursor.copy(generation = cursor.generation + 1, bootId = boot, activationEpochMs = now(),
            activationElapsedMs = elapsed(), state = if (cursor.state == ContextState.UNAVAILABLE) cursor.state else ContextState.ARMING,
            activeOccurrenceId = null, activeOccurrenceEndsAtMs = null, placeOrigin = null,
            placePolicyVersion = PLACE_OBSERVATION_POLICY_VERSION)
        if (!store.saveCursor(plan.id, stored.revision, reset, "gap",
                JSONObject().put("reason", "recovery_observation_gap"), observedAt())) return stored
        store.clearEvidence(plan.id)
        ContextDiagnostics.clearObservation(context, plan.id)
        trace(plan.id, "policy_reset", JSONObject().put("reason",
            if (cursor.bootId == boot) "observation_policy_changed" else "recovery_observation_gap"))
        traceState(plan.id, cursor.state, reset.state)
        wakeReceipts()
        return stored.copy(cursor = reset)
    }

    private fun evaluateLocked(plan:ContextPlan,stored:SqliteConditionalStore.StoredPlan,newestDestination:Long?=null,placeAdmitted:Boolean=false) {
        val n=now();val e=elapsed()
        val wasUnavailable=stored.cursor.state==ContextState.UNAVAILABLE
        val result=reducer.reduce(plan,stored.cursor,if(wasUnavailable)emptyList() else store.evidence(plan.id),n,e)
        val nextCursor=if(wasUnavailable && result.cursor.state!=ContextState.EXHAUSTED)result.cursor.copy(
            state=ContextState.UNAVAILABLE,gapReason=stored.cursor.gapReason,activeOccurrenceId=null,
            activeOccurrenceEndsAtMs=null,placeOrigin=null
        ) else result.cursor
        val crossing = plan.stages.getOrNull(stored.cursor.stageOrdinal)?.condition?.kind?.crossingDestination != null
        val canCommit = !crossing || (newestDestination != null && newestDestination == result.place?.lastElapsedMs)
        if (crossing) {
            ContextDiagnostics.placeProgress(context, plan.id, result.place)
            if (nextCursor.placeOrigin != null && (!stored.cursor.hasFreshPlaceOrigin(e) ||
                    nextCursor.activeOccurrenceId != stored.cursor.activeOccurrenceId))
                trace(plan.id, "origin_confirmed")
            if (stored.cursor.placeOrigin != null && nextCursor.placeOrigin == null)
                trace(plan.id, "policy_reset", JSONObject().put("reason", "origin_invalidated"))
            result.place?.takeIf { placeAdmitted }?.let {
                trace(plan.id, "arrival_progress", JSONObject().put("progress_s", it.seconds).put("reason", it.reason))
            }
        } else {
            val walking = plan.stages.getOrNull(stored.cursor.stageOrdinal)?.condition?.kind in
                setOf(ContextKind.WALKING_START, ContextKind.SUSTAINED_ACTIVITY, ContextKind.PLACE_AND_WALKING)
            ContextDiagnostics.progress(context, plan.id, result.walking.takeIf { walking })
        }
        if(result.qualification!=null && canCommit){
            if (crossing) trace(plan.id, "activation_attempt")
            if(stored.mode=="live"&&(!outputGate.allows(plan) || !placeReady(plan) || (plan.delivery!="calendar_only" && !alarmSink.exactReady()))) {
                if (crossing) trace(plan.id, "activation_result", JSONObject().put("result", "output_unavailable"))
                if(store.saveCursor(plan.id,stored.revision,stored.cursor.copy(state=ContextState.UNAVAILABLE,
                        gapReason="output_unavailable",activeOccurrenceId=null,activeOccurrenceEndsAtMs=null,placeOrigin=null),
                        "gap",JSONObject().put("reason","output_unavailable"),observedAt())){
                    if (crossing) traceState(plan.id, stored.cursor.state, ContextState.UNAVAILABLE)
                    wakeReceipts()
                }
            } else if (plan.dailyCycle != null) {
                val queued = alarmSink.queueDailyArrival(plan.dailyCycle,n)
                trace(plan.id,"activation_result",JSONObject().put("result",if (queued) "scheduled" else "rejected"))
            } else if(store.commit(plan,result.qualification,stored.mode,n,observedAt())) {
                if (crossing) {
                    trace(plan.id, "activation_result", JSONObject().put("result", "committed"))
                    traceState(plan.id, stored.cursor.state, ContextState.COMMITTED)
                }
                wakeReceipts()
                if(stored.mode=="live" && plan.delivery!="calendar_only") {
                    com.openai.alarmcompanion.platform.context.ContextControlWake.schedule(context,n+10_000L)
                    drainOneLocked(plan.id)
                }
            } else if (crossing) trace(plan.id, "activation_result", JSONObject().put("result", "rejected"))
        } else if(nextCursor != stored.cursor){
            val changedStage=nextCursor.stageOrdinal!=stored.cursor.stageOrdinal || nextCursor.state!=stored.cursor.state
            val payload=JSONObject().put("stage_ordinal",nextCursor.stageOrdinal).put("state",nextCursor.state.name.lowercase()).put("reason",nextCursor.gapReason)
            if(store.saveCursor(plan.id,stored.revision,nextCursor,if(changedStage)"stage" else null,payload,observedAt()) && changedStage) {
                if (crossing) traceState(plan.id, stored.cursor.state, nextCursor.state)
                wakeReceipts(force = plan.dailyCycle == null)
            }
        }
        result.nextWakeEpochMs?.let { com.openai.alarmcompanion.platform.context.ContextControlWake.schedule(context,it) }
    }

    fun sensingReadiness(planId:String,reason:String?,expectedRevision:Long?=null)=locked(planId) {
        val current=store.get(planId)?:return@locked
        if(expectedRevision!=null && current.revision!=expectedRevision)return@locked
        if(current.consumed||current.canceled||(current.mode=="live"&&parsePlan(current)?.let(outputGate::allows)!=true))return@locked
        val effectiveReason = reason ?: if(current.mode=="live" && parsePlan(current)?.delivery!="calendar_only" && !alarmSink.exactReady()) "output_unavailable" else null
        if(effectiveReason!=null && (current.cursor.state!=ContextState.UNAVAILABLE||current.cursor.gapReason!=effectiveReason)){
            if(store.saveCursor(planId,current.revision,current.cursor.copy(generation=current.cursor.generation+1,activationEpochMs=now(),activationElapsedMs=elapsed(),state=ContextState.UNAVAILABLE,gapReason=effectiveReason,activeOccurrenceId=null,activeOccurrenceEndsAtMs=null,placeOrigin=null),"gap",JSONObject().put("reason",effectiveReason),observedAt())){
                if (parsePlan(current)?.stages?.getOrNull(current.cursor.stageOrdinal)?.condition?.kind?.crossingDestination != null) {
                    trace(planId, "policy_reset", JSONObject().put("reason", effectiveReason))
                    traceState(planId, current.cursor.state, ContextState.UNAVAILABLE)
                }
                store.clearEvidence(planId);ContextDiagnostics.clearObservation(context,planId);wakeReceipts()
            }
        } else if(effectiveReason==null && current.cursor.state==ContextState.UNAVAILABLE){
            val resumed=current.cursor.copy(generation=current.cursor.generation+1,activationEpochMs=now(),activationElapsedMs=elapsed(),bootId=bootId(),state=ContextState.ARMING,gapReason=null,activeOccurrenceId=null,activeOccurrenceEndsAtMs=null,placeOrigin=null)
            if(store.saveCursor(planId,current.revision,resumed,"gap",JSONObject().put("reason","sensing_restored_rebaseline"),observedAt())){
                store.clearEvidence(planId);ContextDiagnostics.clearObservation(context,planId);wakeReceipts()
            }
        }
    }

    fun recoverGeneration() {
        com.openai.alarmcompanion.platform.context.ContextControlWake.clear(context)
        for (stored in store.all()) locked(stored.planId) {
            val current=store.get(stored.planId)?:return@locked
            if(current.consumed||current.canceled)return@locked
            val crossing = parsePlan(current)?.stages?.getOrNull(current.cursor.stageOrdinal)?.condition?.kind?.crossingDestination != null
            val newCursor=current.cursor.copy(generation=current.cursor.generation+1,bootId=bootId(),activationEpochMs=now(),activationElapsedMs=elapsed(),state=ContextState.ARMING,gapReason="recovery_observation_gap",activeOccurrenceId=null,activeOccurrenceEndsAtMs=null,placeOrigin=null,
                placePolicyVersion=if(crossing) PLACE_OBSERVATION_POLICY_VERSION else current.cursor.placePolicyVersion)
            if(store.saveCursor(current.planId,current.revision,newCursor,"gap",JSONObject().put("reason","recovery_observation_gap"),observedAt())){
                if (crossing) {
                    trace(current.planId, "policy_reset", JSONObject().put("reason", "recovery_observation_gap"))
                    traceState(current.planId, current.cursor.state, newCursor.state)
                }
                store.clearEvidence(current.planId);ContextDiagnostics.clearObservation(context,current.planId);wakeReceipts()
            }
        }
        tick()
    }

    fun drainDispatch() {
        for (dispatch in store.pendingDispatch()) locked(dispatch.planId) { drainOneLocked(dispatch.planId) }
    }

    /** Caller holds only this plan lock; no cross-plan lock acquisition. */
    private fun drainOneLocked(planId:String) {
        val dispatch=store.dispatch(planId)?:return
        val stored=store.get(planId)?:return
        // Cancellation is durable even if the process died before the alarm cancellation call.
        if(stored.canceled){cancelActivation(planId);return}
        if(dispatch.status!="PENDING"||!outputGate.enabled())return
        if(dispatch.mode!="live") { store.markDispatch(planId,"SKIPPED");return }
        val plan = parsePlan(stored) ?: return
        if (!outputGate.allows(plan)||!placeReady(plan)) return
        val crossing = plan.stages.getOrNull(stored.cursor.stageOrdinal)?.condition?.kind?.crossingDestination != null
        val n=now()
        val record=alarmSink.current(dispatch.activationId)
        if(record?.state in setOf(AlarmState.ARMED,AlarmState.FIRED,AlarmState.OUTPUT_STARTED,AlarmState.DISMISSED)){store.markDispatch(planId,"ARMED");return}
        val windowEnd=plan.stages.getOrNull(stored.cursor.stageOrdinal)?.windows
            ?.occurrences(ZoneId.of(plan.timezone),dispatch.qualifiedAt)
            ?.firstOrNull { dispatch.qualifiedAt>=it.startsAtMs && dispatch.qualifiedAt<it.endsAtMs }?.endsAtMs
            ?: dispatch.qualifiedAt
        val deadline=minOf(dispatch.qualifiedAt+120_000L,windowEnd)
        if(n>=deadline){store.markDispatch(planId,"MISSED","dispatch_deadline_elapsed")
            if(crossing)trace(planId,"alarm_scheduled",JSONObject().put("result","missed").put("reason","dispatch_deadline_elapsed"));return}
        var attempt=dispatch
        if(attempt.fireAt<=n){
            if(!store.retryDispatch(planId,attempt.alarmRevision,n+5_000L,observedAt()))return
            attempt=store.dispatch(planId)?:return
        }
        if(attempt.fireAt>=deadline){store.markDispatch(planId,"MISSED","window_elapsed_before_output")
            if(crossing)trace(planId,"alarm_scheduled",JSONObject().put("result","missed").put("reason","window_elapsed_before_output"));return}
        val mode=when(attempt.delivery){"high"->AlarmMode.URGENT;"low"->AlarmMode.GENTLE;"calendar_only"->AlarmMode.NONE;else->AlarmMode.VIBRATE}
        if(mode==AlarmMode.NONE){store.markDispatch(planId,"SKIPPED");return}
        // Persist another bounded recovery wake before attempting platform arming.
        // Android may delay it in idle mode; the deadline still prevents a late alarm.
        com.openai.alarmcompanion.platform.context.ContextControlWake.schedule(context,minOf(n+10_000L,deadline))
        val result=runCatching { alarmSink.schedule(ScheduleAlarmCommand(attempt.activationId,attempt.alarmRevision,attempt.fireAt,attempt.timezone,attempt.label,mode,null,notes=attempt.notes,noteTitle=attempt.noteTitle,notesPreview=attempt.notesPreview)) }
            .getOrElse { store.markDispatch(planId,"PENDING","arming_failed")
                if(crossing)trace(planId,"alarm_scheduled",JSONObject().put("result","failed").put("reason","arming_failed"));return }
        if(result.status in setOf(DeviceMutationStatus.ARMED,DeviceMutationStatus.ALREADY_ARMED)){
            store.markDispatch(planId,"ARMED")
            if (crossing) trace(planId, "alarm_scheduled", JSONObject().put("result", "scheduled"))
        }
        else if(result.status==DeviceMutationStatus.TERMINAL_DUPLICATE && record?.state==AlarmState.FIRED)store.markDispatch(planId,"ARMED")
        else if(crossing)trace(planId,"alarm_scheduled",JSONObject().put("result","failed").put("reason","arming_failed"))
    }

    private fun cancelActivation(planId:String) {
        val dispatch=store.dispatch(planId)?:return
        if(dispatch.status=="CANCELED")return
        val record=alarmSink.current(dispatch.activationId)
        if(record==null){store.markDispatch(planId,"CANCELED");return}
        // A crash after native cancellation persistence must retry that same revision.
        val revision=if(record.state==AlarmState.CANCELED)record.revision else record.revision+1
        val result=runCatching { alarmSink.cancel(CancelAlarmCommand(dispatch.activationId,revision,null)) }.getOrNull()
        val suppressed=alarmSink.current(dispatch.activationId)?.state==AlarmState.CANCELED
        if(result?.status in setOf(DeviceMutationStatus.CANCELED,DeviceMutationStatus.ALREADY_CANCELED)||suppressed)
            store.markDispatch(planId,"CANCELED")
        else if(now()<dispatch.qualifiedAt+120_000L)
            com.openai.alarmcompanion.platform.context.ContextControlWake.schedule(context,minOf(now()+10_000L,dispatch.qualifiedAt+120_000L))
    }
}
