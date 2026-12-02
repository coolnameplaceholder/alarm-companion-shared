package com.openai.alarmcompanion.core.context

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.openai.alarmcompanion.ServiceLocator
import com.openai.alarmcompanion.core.*
import com.openai.alarmcompanion.data.SqliteConditionalStore
import com.openai.alarmcompanion.platform.context.ContextDiagnostics
import com.openai.alarmcompanion.platform.context.ContextReceiptWake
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
}

class AndroidContextAlarmSink(private val context:Context):ContextAlarmSink {
    override fun current(alarmId:String)=ServiceLocator.store(context).getAlarm(alarmId)
    override fun schedule(command:ScheduleAlarmCommand)=ServiceLocator.coordinator(context).schedule(command)
    override fun cancel(command:CancelAlarmCommand)=ServiceLocator.coordinator(context).cancel(command)
    override fun exactReady()=ServiceLocator.readiness(context).snapshot().exactAlarmCapable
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
    private fun wakeReceipts() { runCatching { ContextReceiptWake.enqueue(context) } }
    private fun placeReady(plan:ContextPlan)=plan.stages.all { stage ->
        stage.condition.kind !in setOf(ContextKind.PLACE_ENTER,ContextKind.PLACE_EXIT) ||
            store.place(stage.condition.placeId ?: "",stage.condition.placeRevision ?: 0)?.optString("calibration_status")=="calibrated"
    }

    fun apply(desired: ConditionalProtocol.Desired): Boolean = locked(desired.plan.id) {
        val plan = desired.plan
        val old = store.get(plan.id)
        val generation = (old?.cursor?.generation ?: 0L) + 1L
        val unavailable = desired.mode == "live" && (!outputGate.allows(plan)||!placeReady(plan))
        val outputUnavailable = desired.mode == "live" && plan.delivery != "calendar_only" && !alarmSink.exactReady()
        val state = when { plan.canceled -> ContextState.CANCELED; old?.consumed==true || desired.consumed -> ContextState.COMMITTED; unavailable || outputUnavailable -> ContextState.UNAVAILABLE; else -> ContextState.ARMING }
        val cursor = ContextCursor(0,emptySet(),now(),elapsed(),generation,bootId(),state,
            if(unavailable) { if(!outputGate.allows(plan))"context_output_disabled" else "place_calibration_required" } else if(outputUnavailable)"output_unavailable" else null,old?.consumed==true || desired.consumed)
        val applied = store.apply(plan,desired.definitionJson,desired.mode,cursor,observedAt(),desired.consumed)
        if (applied && (old == null || old.revision != plan.desiredRevision)) {
            ContextDiagnostics.clearObservation(context,plan.id)
            wakeReceipts()
        }
        if (applied && old != null && old.consumed && plan.canceled) cancelActivation(plan.id)
        applied
    }

    fun accept(planId: String, evidence: ContextEvidence) = acceptBatch(planId,listOf(evidence))

    /** Admit the entire callback under one plan lock before reducing its evidence once. */
    fun acceptBatch(planId: String, evidence: List<ContextEvidence>) {
        if(evidence.isEmpty())return
        locked(planId) {
            val current=store.get(planId)
            val plan=current?.let(::parsePlan)
            val wall=now();val uptime=elapsed()
            val cursor=current?.cursor
            val stage=cursor?.stageOrdinal?.let { plan?.stages?.getOrNull(it) }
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
                if(reason!=null) ContextDiagnostics.evidence(context,planId,false,reason)
                else {
                    val bucket=WalkingEpisode.bucket(sample)
                    val conflict=seen[bucket]?.any { meaning(it)!=meaning(sample) }==true
                    val inserted=store.addEvidence(planId,sample)
                    if(inserted)seen.getOrPut(bucket){mutableListOf()}.add(sample)
                    ContextDiagnostics.evidence(context,planId,inserted&&!conflict,
                        if(conflict)"conflict" else if(inserted)null else "duplicate")
                }
            }
            if(current!=null && plan!=null && occurrence!=null && !current.consumed && !current.canceled &&
                current.cursor.state!=ContextState.UNAVAILABLE && (current.mode!="live" || outputGate.allows(plan))) {
                ContextDiagnostics.progress(context,planId,evaluateLocked(plan,current))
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
            if(mode=="live"&&!outputGate.allows(plan))return@locked
            ContextDiagnostics.progress(context,current.planId,evaluateLocked(plan,current))
        } }
        drainDispatch()
    }

    private fun evaluateLocked(plan:ContextPlan,stored:SqliteConditionalStore.StoredPlan):WalkingProgress? {
        val n=now();val e=elapsed()
        val wasUnavailable=stored.cursor.state==ContextState.UNAVAILABLE
        val result=reducer.reduce(plan,stored.cursor,if(wasUnavailable)emptyList() else store.evidence(plan.id),n,e)
        val nextCursor=if(wasUnavailable && result.cursor.state!=ContextState.EXHAUSTED)result.cursor.copy(state=ContextState.UNAVAILABLE,gapReason=stored.cursor.gapReason) else result.cursor
        if(result.qualification!=null){
            if(stored.mode=="live"&&(!outputGate.allows(plan) || !placeReady(plan) || (plan.delivery!="calendar_only" && !alarmSink.exactReady()))) {
                if(store.saveCursor(plan.id,stored.revision,stored.cursor.copy(state=ContextState.UNAVAILABLE,gapReason="output_unavailable"),"gap",JSONObject().put("reason","output_unavailable"),observedAt()))wakeReceipts()
            } else if(store.commit(plan,result.qualification,stored.mode,n,observedAt())) {
                wakeReceipts()
                if(stored.mode=="live" && plan.delivery!="calendar_only") {
                    com.openai.alarmcompanion.platform.context.ContextControlWake.schedule(context,n+10_000L)
                    drainOneLocked(plan.id)
                }
            }
        } else if(nextCursor != stored.cursor){
            val changedStage=nextCursor.stageOrdinal!=stored.cursor.stageOrdinal || nextCursor.state!=stored.cursor.state
            val payload=JSONObject().put("stage_ordinal",nextCursor.stageOrdinal).put("state",nextCursor.state.name.lowercase()).put("reason",nextCursor.gapReason)
            if(store.saveCursor(plan.id,stored.revision,nextCursor,if(changedStage)"stage" else null,payload,observedAt()) && changedStage)wakeReceipts()
        }
        result.nextWakeEpochMs?.let { com.openai.alarmcompanion.platform.context.ContextControlWake.schedule(context,it) }
        return if(plan.stages.getOrNull(stored.cursor.stageOrdinal)?.condition?.kind in setOf(ContextKind.WALKING_START,ContextKind.SUSTAINED_ACTIVITY,ContextKind.PLACE_AND_WALKING))result.walking else null
    }

    fun sensingReadiness(planId:String,reason:String?,expectedRevision:Long?=null)=locked(planId) {
        val current=store.get(planId)?:return@locked
        if(expectedRevision!=null && current.revision!=expectedRevision)return@locked
        if(current.consumed||current.canceled||(current.mode=="live"&&parsePlan(current)?.let(outputGate::allows)!=true))return@locked
        val effectiveReason = reason ?: if(current.mode=="live" && parsePlan(current)?.delivery!="calendar_only" && !alarmSink.exactReady()) "output_unavailable" else null
        if(effectiveReason!=null && (current.cursor.state!=ContextState.UNAVAILABLE||current.cursor.gapReason!=effectiveReason)){
            if(store.saveCursor(planId,current.revision,current.cursor.copy(generation=current.cursor.generation+1,activationEpochMs=now(),activationElapsedMs=elapsed(),state=ContextState.UNAVAILABLE,gapReason=effectiveReason),"gap",JSONObject().put("reason",effectiveReason),observedAt())){
                store.clearEvidence(planId);ContextDiagnostics.clearObservation(context,planId);wakeReceipts()
            }
        } else if(effectiveReason==null && current.cursor.state==ContextState.UNAVAILABLE){
            val resumed=current.cursor.copy(generation=current.cursor.generation+1,activationEpochMs=now(),activationElapsedMs=elapsed(),bootId=bootId(),state=ContextState.ARMING,gapReason=null)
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
            val newCursor=current.cursor.copy(generation=current.cursor.generation+1,bootId=bootId(),activationEpochMs=now(),activationElapsedMs=elapsed(),state=ContextState.ARMING,gapReason="recovery_observation_gap")
            if(store.saveCursor(current.planId,current.revision,newCursor,"gap",JSONObject().put("reason","recovery_observation_gap"),observedAt())){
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
        val n=now()
        val record=alarmSink.current(dispatch.activationId)
        if(record?.state in setOf(AlarmState.ARMED,AlarmState.FIRED,AlarmState.OUTPUT_STARTED,AlarmState.DISMISSED)){store.markDispatch(planId,"ARMED");return}
        val deadline=dispatch.qualifiedAt+120_000L
        if(n>=deadline){store.markDispatch(planId,"MISSED","dispatch_deadline_elapsed");return}
        var attempt=dispatch
        if(attempt.fireAt<=n){
            if(!store.retryDispatch(planId,attempt.alarmRevision,n+5_000L,observedAt()))return
            attempt=store.dispatch(planId)?:return
        }
        val mode=when(attempt.delivery){"high"->AlarmMode.URGENT;"low"->AlarmMode.GENTLE;"calendar_only"->AlarmMode.NONE;else->AlarmMode.VIBRATE}
        if(mode==AlarmMode.NONE){store.markDispatch(planId,"SKIPPED");return}
        // Persist another bounded recovery wake before attempting platform arming.
        // Android may delay it in idle mode; the deadline still prevents a late alarm.
        com.openai.alarmcompanion.platform.context.ContextControlWake.schedule(context,minOf(n+10_000L,deadline))
        val result=runCatching { alarmSink.schedule(ScheduleAlarmCommand(attempt.activationId,attempt.alarmRevision,attempt.fireAt,attempt.timezone,attempt.label,mode,null,notes=attempt.notes,noteTitle=attempt.noteTitle,notesPreview=attempt.notesPreview)) }
            .getOrElse { store.markDispatch(planId,"PENDING","arming_failed");return }
        if(result.status in setOf(DeviceMutationStatus.ARMED,DeviceMutationStatus.ALREADY_ARMED))store.markDispatch(planId,"ARMED")
        else if(result.status==DeviceMutationStatus.TERMINAL_DUPLICATE && record?.state==AlarmState.FIRED)store.markDispatch(planId,"ARMED")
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
