package com.openai.alarmcompanion.core.context

import com.openai.alarmcompanion.data.SqliteConditionalStore
import android.database.sqlite.SQLiteDatabase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.json.JSONObject
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class SqliteConditionalStoreTest {
    private val placeHash = "a".repeat(64)
    private val placePlan = ContextPlan("78215d12-a339-4d22-add4-2b049c2fc99f", 1, placeHash, "grant", "device",
        "Fixture", null, "UTC", "calendar_only", listOf(ContextStage("arrival", 0, ContextWindows.Always(),
            ContextCondition(ContextKind.PLACE_ENTER, "fixture", 1))))
    private val placeDefinition = """{"schema":"conditional_plan.v1","label":"Fixture","timezone":"UTC","mode":"dry_run","delivery":{"calendar_only":true},"stages":[{"stage_id":"arrival","windows":{"kind":"always"},"condition":{"kind":"place_enter","place":"fixture","place_revision":1}}]}"""

    private fun placeFix(cursor: ContextCursor, t: Long, epoch: Long, side: PlaceSide) =
        ContextEvidence(EvidenceKind.PLACE,"fused",cursor.generation,cursor.bootId,t,t,epoch,placeHash,
            "arrival","fixture",1,side,accuracyMeters=5f)

    @Test fun originPersistsAfterMixedJournalEvictionAcrossDatabaseReopen() {
        val context = RuntimeEnvironment.getApplication()
        val name = "conditional_place_origin.db"
        context.deleteDatabase(name)
        val start = System.currentTimeMillis()
        var offset = 0L
        var store = SqliteConditionalStore(context, name)
        fun coordinator() = ConditionalCoordinator(context, store, now = { start + offset }, elapsed = { offset })
        try {
            val original = coordinator()
            assertTrue(original.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(placePlan, placeDefinition, "dry_run")))
            val cursor = store.get(placePlan.id)!!.cursor
            original.accept(placePlan.id, placeFix(cursor, offset, start + offset, PlaceSide.OUTSIDE))
            offset = 30_000L
            original.accept(placePlan.id, placeFix(cursor, offset, start + offset, PlaceSide.OUTSIDE))
            val origin = store.get(placePlan.id)!!.cursor.placeOrigin
            assertNotNull(origin)
            for (i in 1..256) {
                val t = offset + i
                store.addEvidence(placePlan.id, ContextEvidence(EvidenceKind.ACTIVITY, "raw", cursor.generation,
                    cursor.bootId,t,t,start+t,placeHash,"arrival",activity=ContextActivity.STILL,confidence=100))
            }
            assertEquals(256, store.evidence(placePlan.id).size)
            assertTrue(store.evidence(placePlan.id).none { it.kind == EvidenceKind.PLACE })
            store.close()
            store = SqliteConditionalStore(context, name)
            assertEquals(origin, store.get(placePlan.id)!!.cursor.placeOrigin)
            val reopened = coordinator()
            for (t in listOf(60_000L,65_000L,75_000L)) {
                offset = t
                store.addEvidence(placePlan.id,placeFix(cursor,t,start+t,PlaceSide.INSIDE))
            }
            reopened.tick()
            assertFalse(store.get(placePlan.id)!!.consumed)
            reopened.accept(placePlan.id, placeFix(cursor,offset,start+offset,PlaceSide.INSIDE))
            assertFalse(store.get(placePlan.id)!!.consumed)
            offset += 5_000L
            reopened.accept(placePlan.id, placeFix(cursor,offset,start+offset,PlaceSide.INSIDE))
            assertTrue(store.get(placePlan.id)!!.consumed)
            reopened.recoverGeneration()
            assertEquals(1,store.pendingReports().count { it.kind == "trigger" })
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun upgradeRebaselineKeepsRetainedInsideFixesFromReplaying() {
        val context = RuntimeEnvironment.getApplication()
        val name = "conditional_place_upgrade.db"
        context.deleteDatabase(name)
        val store = SqliteConditionalStore(context, name)
        try {
            val start = System.currentTimeMillis()
            var offset = 75_000L
            val coordinator = ConditionalCoordinator(context, store, now = { start+offset }, elapsed = { offset })
            val boot = android.provider.Settings.Global.getInt(context.contentResolver,android.provider.Settings.Global.BOOT_COUNT,0)
            val legacy = ContextCursor(activationEpochMs = start,activationElapsedMs = 0,generation = 1,bootId = boot.toString(),
                state = ContextState.ELIGIBLE,placePolicyVersion = 0)
            store.apply(placePlan,placeDefinition,"dry_run",legacy,Instant.ofEpochMilli(start).toString())
            val inside = listOf(60_000L,65_000L,75_000L)
            for (t in listOf(0L,30_000L)+inside) {
                store.addEvidence(placePlan.id,placeFix(legacy,t,start+t,if(t<60_000L) PlaceSide.OUTSIDE else PlaceSide.INSIDE))
            }
            coordinator.tick()
            assertTrue(store.evidence(placePlan.id).isEmpty())
            val current = store.get(placePlan.id)!!.cursor
            assertEquals(PLACE_OBSERVATION_POLICY_VERSION,current.placePolicyVersion)
            assertTrue(current.generation > legacy.generation)
            for (t in listOf(80_000L,85_000L,95_000L)) {
                offset = t
                coordinator.accept(placePlan.id,placeFix(current,t,start+t,PlaceSide.INSIDE))
            }
            assertFalse(store.get(placePlan.id)!!.consumed)
            assertNull(store.dispatch(placePlan.id))
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun diagnosticSnapshotIsSequencedOnceAndAcknowledgedHistoryIsBounded() {
        val context = RuntimeEnvironment.getApplication()
        val name = "conditional_diagnostic_test.db"
        context.deleteDatabase(name)
        val store = SqliteConditionalStore(context, name)
        try {
            val timestamp = "2026-11-29T00:00:00Z"
            val cursor = ContextCursor(activationEpochMs=1,activationElapsedMs=1,generation=1,bootId="boot")
            assertTrue(store.apply(placePlan,placeDefinition,"dry_run",cursor,timestamp))
            fun payload(n: Int) = JSONObject().put("revision",1).put("sample",n)
            assertTrue(store.enqueueDiagnostic(placePlan.id,payload(1),timestamp))
            assertFalse(store.enqueueDiagnostic(placePlan.id,payload(2),timestamp))
            assertFalse(store.enqueueDiagnostic(placePlan.id,payload(3).put("revision",2),timestamp))
            assertEquals(1, store.pendingReports().last().payload.getInt("sample"))
            store.acknowledge(placePlan.id,2)
            assertTrue(store.enqueueDiagnostic(placePlan.id,payload(2),timestamp))
            assertEquals(3L,store.pendingReports().single().sequence)
            store.acknowledge(placePlan.id,3)
            val retained = store.readableDatabase.rawQuery("SELECT device_sequence FROM report WHERE plan_id=? AND kind='diagnostic'",
                arrayOf(placePlan.id)).use { rows ->
                buildList { while(rows.moveToNext()) add(rows.getLong(0)) }
            }
            assertEquals(listOf(3L),retained)
        } finally { store.close(); context.deleteDatabase(name) }
    }

    @Test fun v1AndV2UpgradeKeepPlansReceiptsReportsAndEvidence(){
        val context=RuntimeEnvironment.getApplication()
        for(version in 1..2){
            val name="conditional_upgrade_v${version}.db"
            context.deleteDatabase(name)
            val id="migration-plan-$version"
            val db=SQLiteDatabase.openOrCreateDatabase(context.getDatabasePath(name),null)
            try{
                db.execSQL("CREATE TABLE plan (plan_id TEXT PRIMARY KEY, desired_revision INTEGER NOT NULL, definition_hash TEXT NOT NULL, grant_id TEXT NOT NULL, device_id TEXT NOT NULL, definition_json TEXT NOT NULL, cursor_json TEXT NOT NULL, mode TEXT NOT NULL, canceled INTEGER NOT NULL DEFAULT 0, consumed INTEGER NOT NULL DEFAULT 0, sequence INTEGER NOT NULL DEFAULT 0)")
                db.execSQL("CREATE TABLE evidence (id INTEGER PRIMARY KEY AUTOINCREMENT, plan_id TEXT NOT NULL, at_ms INTEGER NOT NULL, json TEXT NOT NULL)")
                db.execSQL("CREATE TABLE receipt (plan_id TEXT PRIMARY KEY, activation_id TEXT NOT NULL UNIQUE, grant_id TEXT NOT NULL, revision INTEGER NOT NULL, definition_hash TEXT NOT NULL, stage_id TEXT NOT NULL, occurrence_id TEXT NOT NULL, qualified_at INTEGER NOT NULL, fire_at INTEGER NOT NULL, mode TEXT NOT NULL, delivery TEXT NOT NULL, label TEXT NOT NULL, notes TEXT, timezone TEXT NOT NULL${if(version==2)", note_title TEXT, notes_preview TEXT NOT NULL DEFAULT 'body'" else ""})")
                db.execSQL("CREATE TABLE dispatch (plan_id TEXT PRIMARY KEY, alarm_revision INTEGER NOT NULL, fire_at INTEGER NOT NULL, status TEXT NOT NULL, last_error TEXT)")
                db.execSQL("CREATE TABLE report (plan_id TEXT NOT NULL, device_sequence INTEGER NOT NULL, grant_id TEXT NOT NULL, kind TEXT NOT NULL, revision INTEGER NOT NULL, definition_hash TEXT NOT NULL, payload_json TEXT NOT NULL, observed_at TEXT NOT NULL, acknowledged INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(plan_id,device_sequence))")
                if(version==2)db.execSQL("CREATE TABLE sync_state (key TEXT PRIMARY KEY, value TEXT)")
                val cursor="""{"stage":0,"closed":[],"activated_at":1000,"activated_elapsed":1000,"generation":4,"boot_id":"boot","state":"COMMITTED","gap":null,"consumed":true}"""
                db.execSQL("INSERT INTO plan(plan_id,desired_revision,definition_hash,grant_id,device_id,definition_json,cursor_json,mode,consumed,sequence) VALUES(?,2,?,'grant','device','{}',?,'dry_run',1,1)",arrayOf(id,"a".repeat(64),cursor))
                db.execSQL("INSERT INTO evidence(plan_id,at_ms,json) VALUES(?,?,?)",arrayOf(id,System.currentTimeMillis(),"{}"))
                db.execSQL("INSERT INTO receipt(plan_id,activation_id,grant_id,revision,definition_hash,stage_id,occurrence_id,qualified_at,fire_at,mode,delivery,label,notes,timezone) VALUES(?,?,'grant',2,?,'walk','always',1000,6000,'dry_run','no_urgency','Walk',NULL,'UTC')",arrayOf(id,"activation-$version","a".repeat(64)))
                db.execSQL("INSERT INTO dispatch VALUES(?,1,6000,'SKIPPED',NULL)",arrayOf(id))
                db.execSQL("INSERT INTO report(plan_id,device_sequence,grant_id,kind,revision,definition_hash,payload_json,observed_at) VALUES(?,1,'grant','trigger',2,?,'{}','2026-10-09T00:00:00Z')",arrayOf(id,"a".repeat(64)))
                db.version=version
            }finally{db.close()}
            val upgraded=SqliteConditionalStore(context,name)
            try{
                assertEquals(3,upgraded.readableDatabase.version)
                assertEquals(4L,upgraded.get(id)!!.cursor.generation)
                assertTrue(upgraded.get(id)!!.consumed)
                assertEquals("activation-$version",upgraded.dispatch(id)!!.activationId)
                assertEquals("body",upgraded.dispatch(id)!!.notesPreview)
                assertEquals(1L,upgraded.pendingReports().single().sequence)
                assertEquals(1,upgraded.readableDatabase.rawQuery("SELECT COUNT(*) FROM evidence WHERE plan_id=?",arrayOf(id)).use{it.moveToFirst();it.getInt(0)})
                assertNotNull(upgraded.readableDatabase.rawQuery("PRAGMA table_info(evidence)",null).use{ c ->
                    var found:String?=null;while(c.moveToNext())if(c.getString(1)=="evidence_key")found=c.getString(1);found
                })
            }finally{upgraded.close();context.deleteDatabase(name)}
        }
    }
    @Test fun callbackBatchAdmitsBeforeOneReductionAndReportsEligibility(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_batch_test.db")
        context.getSharedPreferences("context_diagnostics_v1",0).edit().remove("fb8badfe-b273-48fc-9fa0-3d342c6b7dbc").commit()
        val store=SqliteConditionalStore(context,"conditional_batch_test.db")
        try {
            val hash="9".repeat(64)
            val plan=ContextPlan("fb8badfe-b273-48fc-9fa0-3d342c6b7dbc",1,hash,"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            val raw="""{"schema":"conditional_plan.v1","label":"Walk","timezone":"UTC","mode":"dry_run","delivery":{"urgency":"no_urgency"},"stages":[{"stage_id":"walk","windows":{"kind":"always"},"condition":{"kind":"sustained_activity","activity":"WALKING"}}]}"""
            val start=System.currentTimeMillis();var wall=start;var uptime=100_000L
            val coordinator=ConditionalCoordinator(context,store,now={wall},elapsed={uptime})
            assertTrue(coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan,raw,"dry_run")))
            val cursor=store.get(plan.id)!!.cursor
            fun sample(offset:Long)=ContextEvidence(EvidenceKind.ACTIVITY,"raw",cursor.generation,cursor.bootId,100_000+offset,100_000+offset,start+offset,hash,"walk",activity=ContextActivity.WALKING,confidence=90)
            wall+=60_000;uptime+=60_000
            val first=sample(0)
            coordinator.acceptBatch(plan.id,listOf(first,first.copy(generation=cursor.generation-1),first.copy(bootId="old"),
                first.copy(definitionHash="old"),first.copy(stageId="old"),first.copy(elapsedMs=99_999),
                first.copy(atEpochMs=wall+1)))
            assertEquals(ContextState.ELIGIBLE,store.get(plan.id)!!.cursor.state)
            assertEquals(1,store.evidence(plan.id).size)
            assertEquals(listOf("applied","stage"),store.pendingReports().map{it.kind})
            assertEquals("eligible",store.pendingReports().last().payload.getString("state"))
            coordinator.acceptBatch(plan.id,listOf(first,sample(60_000),sample(30_000),sample(30_000).copy(activity=ContextActivity.STILL)))
            assertFalse(store.get(plan.id)!!.consumed)
            assertEquals(4,store.evidence(plan.id).size)
            wall+=60_000;uptime+=60_000
            coordinator.acceptBatch(plan.id,listOf(sample(120_000),sample(90_000)))
            assertTrue(store.get(plan.id)!!.consumed)
            assertEquals(listOf("applied","stage","trigger"),store.pendingReports().map{it.kind})
            assertEquals("SKIPPED",store.dispatch(plan.id)!!.status)
            val diagnostics=JSONObject(context.getSharedPreferences("context_diagnostics_v1",0).getString(plan.id,"{}")!!)
            assertEquals(5L,diagnostics.getLong("evidence_admitted"))
            assertEquals(8L,diagnostics.getLong("evidence_rejected"))
            assertEquals("conflict",diagnostics.getString("last_rejection"))
        } finally {store.close();context.deleteDatabase("conditional_batch_test.db")}
    }

    @Test fun closedWindowRejectsEvidenceBeforeReducerCanConsume(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_window_test.db")
        val store=SqliteConditionalStore(context,"conditional_window_test.db")
        try {
            val start=System.currentTimeMillis();var wall=start;var uptime=100_000L
            val expires=java.time.Instant.ofEpochMilli(start+50_000).toString()
            val raw="""{"schema":"conditional_plan.v1","label":"Walk","timezone":"UTC","mode":"dry_run","delivery":{"urgency":"no_urgency"},"stages":[{"stage_id":"walk","expires_at":"$expires","windows":{"kind":"always"},"condition":{"kind":"sustained_activity","activity":"WALKING"}}]}"""
            val plan=ContextPlan("a9591747-5642-4e2e-9dca-f2dd313bcb5c",1,"8".repeat(64),"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(start+50_000),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            val coordinator=ConditionalCoordinator(context,store,now={wall},elapsed={uptime})
            coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan,raw,"dry_run"))
            val cursor=store.get(plan.id)!!.cursor
            wall+=60_000;uptime+=60_000
            val samples=listOf(0L,20_000L,40_000L).map{ offset -> ContextEvidence(EvidenceKind.ACTIVITY,"raw",cursor.generation,cursor.bootId,100_000+offset,100_000+offset,start+offset,plan.definitionHash,"walk",activity=ContextActivity.WALKING,confidence=90) }
            coordinator.acceptBatch(plan.id,samples)
            assertTrue(store.evidence(plan.id).isEmpty())
            assertFalse(store.get(plan.id)!!.consumed)
            val diagnostics=JSONObject(context.getSharedPreferences("context_diagnostics_v1",0).getString(plan.id,"{}")!!)
            assertEquals("outside_window",diagnostics.getString("last_rejection"))
        } finally {store.close();context.deleteDatabase("conditional_window_test.db")}
    }

    @Test fun staleAndFutureEvidenceAreRejectedWithoutPoisoningFreshBatch(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_age_test.db")
        val store=SqliteConditionalStore(context,"conditional_age_test.db")
        try {
            val hash="7".repeat(64)
            val plan=ContextPlan("363601c2-c7bb-461b-b374-40090bf593ad",1,hash,"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            val raw="""{"schema":"conditional_plan.v1","label":"Walk","timezone":"UTC","mode":"dry_run","delivery":{"urgency":"no_urgency"},"stages":[{"stage_id":"walk","windows":{"kind":"always"},"condition":{"kind":"sustained_activity","activity":"WALKING"}}]}"""
            val start=System.currentTimeMillis();var wall=start;var uptime=100_000L
            val coordinator=ConditionalCoordinator(context,store,now={wall},elapsed={uptime})
            coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan,raw,"dry_run"))
            val cursor=store.get(plan.id)!!.cursor
            fun sample(offset:Long)=ContextEvidence(EvidenceKind.ACTIVITY,"raw",cursor.generation,cursor.bootId,100_000+offset,100_000+offset,start+offset,hash,"walk",activity=ContextActivity.WALKING,confidence=90)
            wall+=200_000;uptime+=200_000
            coordinator.acceptBatch(plan.id,listOf(sample(0),sample(200_001)))
            assertTrue(store.evidence(plan.id).isEmpty())
            var diagnostics=JSONObject(context.getSharedPreferences("context_diagnostics_v1",0).getString(plan.id,"{}")!!)
            assertEquals(2L,diagnostics.getLong("evidence_rejected"))
            assertEquals("future",diagnostics.getString("last_rejection"))
            coordinator.acceptBatch(plan.id,listOf(sample(140_000),sample(170_000),sample(200_000)))
            assertTrue(store.get(plan.id)!!.consumed)
            diagnostics=JSONObject(context.getSharedPreferences("context_diagnostics_v1",0).getString(plan.id,"{}")!!)
            assertEquals(3L,diagnostics.getLong("evidence_admitted"))
        } finally {store.close();context.deleteDatabase("conditional_age_test.db")}
    }
    @Test fun dryRunConsumesOnceWithDurableReportAndNoDispatch(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_test.db")
        val store=SqliteConditionalStore(context,"conditional_test.db")
        try {
            val plan=ContextPlan("d889e44f-01ce-4a04-b4c6-4ac459929775",1,"a".repeat(64),"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            val cursor=ContextCursor(activationEpochMs=1_000,activationElapsedMs=1_000,generation=1,bootId="boot")
            assertTrue(store.apply(plan,"{}","dry_run",cursor,"2026-10-07T00:00:00Z"))
            val qualification=ContextQualification(plan.id,"walk","always",2_000,"walking")
            assertTrue(store.commit(plan,qualification,"dry_run",2_000,"2026-10-07T00:00:02Z"))
            assertFalse(store.commit(plan,qualification,"dry_run",2_000,"2026-10-07T00:00:02Z"))
            assertTrue(store.get(plan.id)!!.consumed)
            assertEquals("SKIPPED",store.dispatch(plan.id)!!.status)
            assertTrue(store.pendingDispatch().isEmpty())
            assertEquals(listOf("applied","trigger"),store.pendingReports().map{it.kind})
            assertEquals(listOf(1L,2L),store.pendingReports().map{it.sequence})
            assertTrue(store.lifecycleReady("ordinary-id"))
            assertFalse(store.lifecycleReady(ContextIdentity.activationId(plan.id)))
            store.acknowledge(plan.id,2)
            assertTrue(store.lifecycleReady(ContextIdentity.activationId(plan.id)))
        } finally {store.close();context.deleteDatabase("conditional_test.db")}
    }
    @Test fun disabledLiveGateNeverConsumesOrSchedules(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_test.db")
        val store=SqliteConditionalStore(context,"conditional_test.db")
        try {
            val raw="""{"schema":"conditional_plan.v1","label":"Walk","timezone":"UTC","mode":"live","delivery":{"urgency":"no_urgency"},"stages":[{"stage_id":"walk","windows":{"kind":"always"},"condition":{"kind":"sustained_activity","activity":"WALKING"}}]}"""
            val plan=ContextPlan("c17f0ad0-4590-4c7f-b574-8e241f979e00",1,"b".repeat(64),"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            val coordinator=ConditionalCoordinator(context,store,outputGate=DisabledContextOutputGate,now={100_000L},elapsed={100_000L})
            assertTrue(coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan,raw,"live")))
            assertEquals(ContextState.UNAVAILABLE,store.get(plan.id)!!.cursor.state)
            coordinator.tick()
            assertFalse(store.get(plan.id)!!.consumed)
            assertNull(store.dispatch(plan.id))
        } finally {store.close();context.deleteDatabase("conditional_test.db")}
    }
    @Test fun enabledFakeSinkSchedulesPromptlyAndReceiptRecoveryIsIdempotent(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_test.db")
        val store=SqliteConditionalStore(context,"conditional_test.db")
        try {
            val hash="c".repeat(64)
            val plan=ContextPlan("198d0be9-092b-48ba-9d7b-96ba5c5d9861",1,hash,"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            val raw="""{"schema":"conditional_plan.v1","label":"Walk","timezone":"UTC","mode":"live","delivery":{"urgency":"no_urgency"},"stages":[{"stage_id":"walk","windows":{"kind":"always"},"condition":{"kind":"sustained_activity","activity":"WALKING"}}]}"""
            var wall=System.currentTimeMillis()
            var elapsed=100_000L
            val scheduled=mutableListOf<com.openai.alarmcompanion.core.ScheduleAlarmCommand>()
            val sink=object:ContextAlarmSink{
                override fun current(alarmId:String):com.openai.alarmcompanion.core.AlarmRecord?=null
                override fun schedule(command:com.openai.alarmcompanion.core.ScheduleAlarmCommand):com.openai.alarmcompanion.core.DeviceMutationResult{scheduled+=command;return com.openai.alarmcompanion.core.DeviceMutationResult(com.openai.alarmcompanion.core.DeviceMutationStatus.ARMED,command.alarmId,command.revision)}
                override fun cancel(command:com.openai.alarmcompanion.core.CancelAlarmCommand)=com.openai.alarmcompanion.core.DeviceMutationResult(com.openai.alarmcompanion.core.DeviceMutationStatus.CANCELED,command.alarmId,command.revision)
                override fun exactReady()=true
            }
            val coordinator=ConditionalCoordinator(context,store,outputGate=object:ContextOutputGate{override fun enabled()=true},now={wall},elapsed={elapsed},alarmSink=sink)
            assertTrue(coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan,raw,"live")))
            val cursor=store.get(plan.id)!!.cursor
            for(t in listOf(0L,30_000L,60_000L)){
                wall+=if(t==0L)0L else 30_000L;elapsed=100_000L+t
                coordinator.accept(plan.id,ContextEvidence(EvidenceKind.ACTIVITY,"ar",cursor.generation,cursor.bootId,elapsed,elapsed,wall,hash,"walk",activity=ContextActivity.WALKING,confidence=90))
            }
            assertTrue(store.get(plan.id)!!.consumed)
            assertEquals(1,scheduled.size)
            assertTrue(scheduled.single().fireAtEpochMs>wall)
            coordinator.drainDispatch()
            assertEquals(1,scheduled.size)
            assertEquals(ContextIdentity.activationId(plan.id),scheduled.single().alarmId)
        } finally {store.close();context.deleteDatabase("conditional_test.db")}
    }
    @Test fun permissionLossInvalidatesGenerationAndQueuedCallbacks(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_test.db")
        val store=SqliteConditionalStore(context,"conditional_test.db")
        try{
            val hash="d".repeat(64)
            val plan=ContextPlan("5269bced-5cd2-4c7d-942f-ef423ec48db5",1,hash,"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            val raw="""{"schema":"conditional_plan.v1","label":"Walk","timezone":"UTC","mode":"dry_run","delivery":{"urgency":"no_urgency"},"stages":[{"stage_id":"walk","windows":{"kind":"always"},"condition":{"kind":"sustained_activity","activity":"WALKING"}}]}"""
            var wall=System.currentTimeMillis();var elapsed=100_000L
            val coordinator=ConditionalCoordinator(context,store,now={wall},elapsed={elapsed})
            coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan,raw,"dry_run"))
            val old=store.get(plan.id)!!.cursor
            coordinator.accept(plan.id,ContextEvidence(EvidenceKind.ACTIVITY,"ar",old.generation,old.bootId,elapsed,elapsed,wall,hash,"walk",activity=ContextActivity.WALKING,confidence=90))
            assertEquals(1,store.evidence(plan.id).size)
            coordinator.sensingReadiness(plan.id,"activity_permission_missing")
            assertEquals(ContextState.UNAVAILABLE,store.get(plan.id)!!.cursor.state)
            assertTrue(store.get(plan.id)!!.cursor.generation>old.generation)
            assertTrue(store.evidence(plan.id).isEmpty())
            for(t in listOf(0L,30_000L,60_000L)){
                wall+=if(t==0L)0L else 30_000L;elapsed=100_000L+t
                coordinator.accept(plan.id,ContextEvidence(EvidenceKind.ACTIVITY,"ar",old.generation,old.bootId,elapsed,elapsed,wall,hash,"walk",activity=ContextActivity.WALKING,confidence=90))
            }
            coordinator.tick()
            assertFalse(store.get(plan.id)!!.consumed)
            assertEquals(ContextState.UNAVAILABLE,store.get(plan.id)!!.cursor.state)
            coordinator.sensingReadiness(plan.id,null)
            assertEquals(ContextState.ARMING,store.get(plan.id)!!.cursor.state)
        }finally{store.close();context.deleteDatabase("conditional_test.db")}
    }
    @Test fun serverConsumedOnFreshDatabaseNeverRearmsAndSurvivesNewRevision(){
        val context=RuntimeEnvironment.getApplication()
        context.deleteDatabase("conditional_test.db")
        val store=SqliteConditionalStore(context,"conditional_test.db")
        try{
            val raw="""{"schema":"conditional_plan.v1","label":"Walk","timezone":"UTC","mode":"dry_run","delivery":{"urgency":"no_urgency"},"stages":[{"stage_id":"walk","windows":{"kind":"always"},"condition":{"kind":"sustained_activity","activity":"WALKING"}}]}"""
            val plan=ContextPlan("a84d97c0-2bcc-45bb-a3e9-67f32345866c",1,"e".repeat(64),"grant","device","Walk",null,"UTC","no_urgency",listOf(ContextStage("walk",0,ContextWindows.Always(),ContextCondition(ContextKind.SUSTAINED_ACTIVITY))))
            var wall=System.currentTimeMillis();var elapsed=100_000L
            val coordinator=ConditionalCoordinator(context,store,now={wall},elapsed={elapsed})
            assertTrue(coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan,raw,"dry_run",consumed=true)))
            assertTrue(store.get(plan.id)!!.consumed)
            assertNull(store.dispatch(plan.id))
            val cursor=store.get(plan.id)!!.cursor
            for(t in listOf(0L,30_000L,60_000L)){
                wall+=if(t==0L)0L else 30_000L;elapsed=100_000L+t
                coordinator.accept(plan.id,ContextEvidence(EvidenceKind.ACTIVITY,"ar",cursor.generation,cursor.bootId,elapsed,elapsed,wall,plan.definitionHash,"walk",activity=ContextActivity.WALKING,confidence=90))
            }
            assertNull(store.dispatch(plan.id))
            assertTrue(coordinator.apply(com.openai.alarmcompanion.reconcile.ConditionalProtocol.Desired(plan.copy(desiredRevision=2,definitionHash="f".repeat(64)),raw,"dry_run",consumed=false)))
            assertTrue(store.get(plan.id)!!.consumed)
            assertNull(store.dispatch(plan.id))
        }finally{store.close();context.deleteDatabase("conditional_test.db")}
    }
}
