package com.openai.alarmcompanion.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.openai.alarmcompanion.core.DailyAlarmCheckpoint
import com.openai.alarmcompanion.core.context.*
import org.json.JSONArray
import org.json.JSONObject

/** Isolated credential-protected journal. No call to AlarmDatabase occurs inside these transactions. */
class SqliteConditionalStore(context: Context, databaseName:String="conditional_v1.db") : SQLiteOpenHelper(
    context.applicationContext, databaseName, null, 3
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE plan (plan_id TEXT PRIMARY KEY, desired_revision INTEGER NOT NULL, definition_hash TEXT NOT NULL, grant_id TEXT NOT NULL, device_id TEXT NOT NULL, definition_json TEXT NOT NULL, cursor_json TEXT NOT NULL, mode TEXT NOT NULL, canceled INTEGER NOT NULL DEFAULT 0, consumed INTEGER NOT NULL DEFAULT 0, sequence INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("CREATE TABLE place (place_id TEXT NOT NULL, revision INTEGER NOT NULL, json TEXT NOT NULL, PRIMARY KEY(place_id,revision))")
        db.execSQL("CREATE TABLE evidence (id INTEGER PRIMARY KEY AUTOINCREMENT, plan_id TEXT NOT NULL, at_ms INTEGER NOT NULL, json TEXT NOT NULL, evidence_key TEXT)")
        db.execSQL("CREATE INDEX evidence_plan_time ON evidence(plan_id,at_ms)")
        db.execSQL("CREATE UNIQUE INDEX evidence_identity ON evidence(plan_id,evidence_key)")
        db.execSQL("CREATE TABLE condition_test (plan_id TEXT PRIMARY KEY, session_json TEXT NOT NULL)")
        db.execSQL("CREATE TABLE receipt (plan_id TEXT PRIMARY KEY, activation_id TEXT NOT NULL UNIQUE, grant_id TEXT NOT NULL, revision INTEGER NOT NULL, definition_hash TEXT NOT NULL, stage_id TEXT NOT NULL, occurrence_id TEXT NOT NULL, qualified_at INTEGER NOT NULL, fire_at INTEGER NOT NULL, mode TEXT NOT NULL, delivery TEXT NOT NULL, label TEXT NOT NULL, notes TEXT, timezone TEXT NOT NULL, note_title TEXT, notes_preview TEXT NOT NULL DEFAULT 'body')")
        db.execSQL("CREATE TABLE dispatch (plan_id TEXT PRIMARY KEY, alarm_revision INTEGER NOT NULL, fire_at INTEGER NOT NULL, status TEXT NOT NULL, last_error TEXT, FOREIGN KEY(plan_id) REFERENCES receipt(plan_id))")
        db.execSQL("CREATE TABLE sync_state (key TEXT PRIMARY KEY, value TEXT)")
        db.execSQL("CREATE TABLE report (plan_id TEXT NOT NULL, device_sequence INTEGER NOT NULL, grant_id TEXT NOT NULL, kind TEXT NOT NULL, revision INTEGER NOT NULL, definition_hash TEXT NOT NULL, payload_json TEXT NOT NULL, observed_at TEXT NOT NULL, acknowledged INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(plan_id,device_sequence))")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion in 1..2 && newVersion == 3)
        if(oldVersion < 2){db.execSQL("ALTER TABLE receipt ADD COLUMN note_title TEXT");db.execSQL("ALTER TABLE receipt ADD COLUMN notes_preview TEXT NOT NULL DEFAULT 'body'");db.execSQL("CREATE TABLE sync_state (key TEXT PRIMARY KEY, value TEXT)")}
        db.execSQL("ALTER TABLE evidence ADD COLUMN evidence_key TEXT")
        db.execSQL("CREATE UNIQUE INDEX evidence_identity ON evidence(plan_id,evidence_key)")
        db.execSQL("CREATE TABLE condition_test (plan_id TEXT PRIMARY KEY, session_json TEXT NOT NULL)")
    }

    data class StoredPlan(val planId: String, val revision: Long, val hash: String, val grantId: String, val deviceId: String, val definitionJson: String, val cursor: ContextCursor, val mode: String, val canceled: Boolean, val consumed: Boolean)
    data class Dispatch(val planId: String, val activationId: String, val alarmRevision: Long, val fireAt: Long, val qualifiedAt: Long, val mode: String, val delivery: String, val label: String, val notes: String?, val timezone: String, val status: String, val noteTitle:String?, val notesPreview:String)

    fun get(planId: String): StoredPlan? = readableDatabase.rawQuery("SELECT desired_revision,definition_hash,grant_id,device_id,definition_json,cursor_json,mode,canceled,consumed FROM plan WHERE plan_id=?", arrayOf(planId)).use { c ->
        if (!c.moveToFirst()) null else StoredPlan(planId,c.getLong(0),c.getString(1),c.getString(2),c.getString(3),c.getString(4),cursorFromJson(JSONObject(c.getString(5))),c.getString(6),c.getInt(7)!=0,c.getInt(8)!=0)
    }

    fun all(): List<StoredPlan> { pruneEvidence(); return readableDatabase.rawQuery("SELECT plan_id FROM plan", null).use { c -> buildList { while(c.moveToNext()) get(c.getString(0))?.let(::add) } } }

    /** A newer definition creates a fresh generation; consumption and receipt are never cleared. */
    fun apply(plan: ContextPlan, definitionJson: String, mode: String, cursor: ContextCursor, observedAt: String, serverConsumed:Boolean=false): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val old = db.rawQuery("SELECT desired_revision,definition_hash,consumed FROM plan WHERE plan_id=?",arrayOf(plan.id)).use { c -> if(c.moveToFirst()) Triple(c.getLong(0),c.getString(1),c.getInt(2)!=0) else null }
            if (old != null && (old.first > plan.desiredRevision || (old.first == plan.desiredRevision && old.second != plan.definitionHash))) return false
            if (old != null && old.first == plan.desiredRevision) {
                if(serverConsumed && !old.third){
                    db.execSQL("UPDATE plan SET consumed=1,cursor_json=? WHERE plan_id=? AND consumed=0",arrayOf(cursorJson(cursor.copy(consumed=true,state=if(plan.canceled)ContextState.CANCELED else ContextState.COMMITTED)).toString(),plan.id))
                    db.execSQL("DELETE FROM evidence WHERE plan_id=?",arrayOf(plan.id))
                }
                db.setTransactionSuccessful(); return true
            }
            db.execSQL("INSERT INTO plan(plan_id,desired_revision,definition_hash,grant_id,device_id,definition_json,cursor_json,mode,canceled,consumed) VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(plan_id) DO UPDATE SET desired_revision=excluded.desired_revision,definition_hash=excluded.definition_hash,grant_id=excluded.grant_id,device_id=excluded.device_id,definition_json=excluded.definition_json,cursor_json=excluded.cursor_json,mode=excluded.mode,canceled=excluded.canceled,consumed=CASE WHEN plan.consumed=1 OR excluded.consumed=1 THEN 1 ELSE 0 END", arrayOf(plan.id,plan.desiredRevision,plan.definitionHash,plan.grantId,plan.deviceId,definitionJson,cursorJson(cursor).toString(),mode,if(plan.canceled)1 else 0,if(serverConsumed)1 else 0))
            db.execSQL("DELETE FROM evidence WHERE plan_id=?",arrayOf(plan.id))
            appendReport(db,plan.id,plan.grantId,"applied",plan.desiredRevision,plan.definitionHash,JSONObject().put("canceled",plan.canceled).put("mode",mode),observedAt)
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun putPlaces(places: List<JSONObject>) {
        val db = writableDatabase; db.beginTransaction()
        try {
            for (place in places) db.execSQL("INSERT OR REPLACE INTO place(place_id,revision,json) VALUES(?,?,?)", arrayOf(place.getString("place_id"),place.getLong("revision"),place.toString()))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun desiredCursor():String? = readableDatabase.rawQuery("SELECT value FROM sync_state WHERE key='desired_cursor'",null).use{c->if(c.moveToFirst())c.getString(0) else null}
    fun setDesiredCursor(cursor:String?){if(cursor==null)writableDatabase.execSQL("DELETE FROM sync_state WHERE key='desired_cursor'")else writableDatabase.execSQL("INSERT OR REPLACE INTO sync_state VALUES('desired_cursor',?)",arrayOf(cursor))}
    fun places():List<JSONObject> = readableDatabase.rawQuery("SELECT json FROM place ORDER BY place_id,revision DESC",null).use { c -> buildList { while(c.moveToNext())add(JSONObject(c.getString(0))) } }
    fun place(id:String, revision:Long): JSONObject? = readableDatabase.rawQuery("SELECT json FROM place WHERE place_id=? AND revision=?",arrayOf(id,revision.toString())).use { c -> if(c.moveToFirst()) JSONObject(c.getString(0)) else null }

    fun addEvidence(planId: String, evidence: ContextEvidence):Boolean {
        val db=writableDatabase; db.beginTransaction()
        try {
            val row = JSONObject().put("kind",evidence.kind.name).put("source",evidence.source).put("generation",evidence.generation).put("boot_id",evidence.bootId).put("elapsed",evidence.elapsedMs).put("received_elapsed",evidence.receivedElapsedMs).put("at",evidence.atEpochMs).put("hash",evidence.definitionHash).put("stage",evidence.stageId).put("place",evidence.placeId).put("place_revision",evidence.placeRevision).put("side",evidence.placeSide?.name).put("activity",evidence.activity?.name).put("confidence",evidence.confidence).put("accuracy",evidence.accuracyMeters).put("beyond",evidence.distanceBeyondOuterMeters).put("displacement",evidence.displacementFromInsideMeters).put("latitude",evidence.latitude).put("longitude",evidence.longitude).put("detail",evidence.detail)
            val semantic="${evidence.key}|${evidence.activity}|${evidence.confidence}|${evidence.placeSide}|${evidence.placeRevision}|${evidence.accuracyMeters}|${evidence.distanceBeyondOuterMeters}|${evidence.displacementFromInsideMeters}|${evidence.latitude}|${evidence.longitude}|${evidence.detail}"
            val identity=java.security.MessageDigest.getInstance("SHA-256").digest(semantic.toByteArray()).joinToString(""){"%02x".format(it)}
            db.execSQL("INSERT OR IGNORE INTO evidence(plan_id,at_ms,json,evidence_key) VALUES(?,?,?,?)",arrayOf(planId,evidence.atEpochMs,row.toString(),identity))
            val inserted=db.rawQuery("SELECT changes()",null).use{it.moveToFirst();it.getInt(0)>0}
            db.execSQL("DELETE FROM evidence WHERE plan_id=? AND id NOT IN (SELECT id FROM evidence WHERE plan_id=? ORDER BY id DESC LIMIT 256)",arrayOf(planId,planId))
            db.execSQL("DELETE FROM evidence WHERE at_ms<?",arrayOf(System.currentTimeMillis()-86_400_000L))
            db.setTransactionSuccessful();return inserted
        } finally { db.endTransaction() }
    }

    fun evidence(planId:String):List<ContextEvidence> { pruneEvidence(); return readableDatabase.rawQuery("SELECT json FROM evidence WHERE plan_id=? ORDER BY at_ms,id",arrayOf(planId)).use { c -> buildList { while(c.moveToNext()) { val o=JSONObject(c.getString(0)); add(ContextEvidence(EvidenceKind.valueOf(o.getString("kind")),o.getString("source"),o.getLong("generation"),o.getString("boot_id"),o.getLong("elapsed"),o.getLong("received_elapsed"),o.getLong("at"),o.getString("hash"),o.getString("stage"),o.optString("place").takeUnless{it=="null"||it.isEmpty()},o.optLong("place_revision").takeIf{it>0},o.optString("side").takeUnless{it=="null"||it.isEmpty()}?.let(PlaceSide::valueOf),o.optString("activity").takeUnless{it=="null"||it.isEmpty()}?.let(ContextActivity::valueOf),o.optInt("confidence"),o.optDouble("accuracy").takeUnless{it.isNaN()}?.toFloat(),o.optDouble("beyond").takeUnless{it.isNaN()}?.toFloat(),o.optDouble("displacement").takeUnless{it.isNaN()}?.toFloat(),o.optString("detail").takeUnless{it.isEmpty()||it=="null"},o.optDouble("latitude").takeUnless{it.isNaN()},o.optDouble("longitude").takeUnless{it.isNaN()})) } } } }

    fun pruneEvidence(){writableDatabase.execSQL("DELETE FROM evidence WHERE at_ms<?",arrayOf(System.currentTimeMillis()-86_400_000L))}


    fun clearEvidence(planId:String){writableDatabase.execSQL("DELETE FROM evidence WHERE plan_id=?",arrayOf(planId))}
    fun test(planId:String):JSONObject?=readableDatabase.rawQuery("SELECT session_json FROM condition_test WHERE plan_id=?",arrayOf(planId)).use{if(it.moveToFirst())JSONObject(it.getString(0))else null}
    fun tests():List<Pair<String,JSONObject>> = readableDatabase.rawQuery("SELECT plan_id,session_json FROM condition_test LIMIT 20",null).use{c->buildList{while(c.moveToNext())add(c.getString(0) to JSONObject(c.getString(1)))}}
    fun putTest(planId:String,value:JSONObject){
        writableDatabase.execSQL("INSERT INTO condition_test VALUES(?,?) ON CONFLICT(plan_id) DO UPDATE SET session_json=excluded.session_json",arrayOf(planId,value.toString()))
        writableDatabase.execSQL("DELETE FROM condition_test WHERE plan_id NOT IN (SELECT plan_id FROM condition_test ORDER BY rowid DESC LIMIT 20)")
    }
    @Synchronized fun claimTest(planId:String,sessionId:String,observedAt:String):Boolean {
        val db=writableDatabase;db.beginTransaction()
        try{val session=test(planId)?:return false
            if(session.optString("session_id")!=sessionId||session.optString("state")!="waiting")return false
            val plan=get(planId)?:return false
            if(plan.canceled||plan.consumed||plan.revision!=session.optLong("revision")||plan.hash!=session.optString("hash"))return false
            session.put("state","succeeded").put("detected_at",observedAt)
            putTest(planId,session);db.setTransactionSuccessful();return true
        }finally{db.endTransaction()}
    }

    fun saveCursor(planId:String, expectedRevision:Long, cursor:ContextCursor, kind:String?, payload:JSONObject?, observedAt:String):Boolean {
        val db=writableDatabase; db.beginTransaction()
        try {
            val row=get(planId) ?: return false
            if(row.revision!=expectedRevision||row.consumed||row.canceled)return false
            db.execSQL("UPDATE plan SET cursor_json=? WHERE plan_id=?",arrayOf(cursorJson(cursor).toString(),planId))
            if(cursor.state==ContextState.UNAVAILABLE)db.execSQL("DELETE FROM evidence WHERE plan_id=?",arrayOf(planId))
            if(kind!=null)appendReport(db,planId,row.grantId,kind,row.revision,row.hash,payload?:JSONObject(),observedAt)
            db.setTransactionSuccessful();return true
        } finally {db.endTransaction()}
    }

    /** Atomic lifetime consume, receipt, dispatch and causal trigger report. */
    fun commit(plan:ContextPlan, qualification:ContextQualification, mode:String, nowMs:Long, observedAt:String):Boolean {
        val db=writableDatabase;db.beginTransaction()
        try {
            val stored=get(plan.id)?:return false
            if(stored.consumed||stored.canceled||stored.revision!=plan.desiredRevision||stored.hash!=plan.definitionHash||stored.grantId!=plan.grantId)return false
            if(stored.cursor.stageOrdinal>=plan.stages.size||plan.stages[stored.cursor.stageOrdinal].id!=qualification.stageId)return false
            val activationId=ContextIdentity.activationId(plan.id)
            val fireAt=nowMs+5_000L
            db.execSQL("UPDATE plan SET consumed=1,cursor_json=? WHERE plan_id=? AND consumed=0",arrayOf(cursorJson(stored.cursor.copy(consumed=true,state=if(plan.canceled)ContextState.CANCELED else ContextState.COMMITTED,placeOrigin=null)).toString(),plan.id))
            db.execSQL("INSERT INTO receipt VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",arrayOf(plan.id,activationId,plan.grantId,plan.desiredRevision,plan.definitionHash,qualification.stageId,qualification.occurrenceId,qualification.qualifiedAtEpochMs,fireAt,mode,plan.delivery,plan.label,plan.notes,plan.timezone,plan.noteTitle,plan.notesPreview))
            db.execSQL("INSERT INTO dispatch VALUES(?,?,?,?,NULL)",arrayOf(plan.id,1,fireAt,if(mode=="live"&&plan.delivery!="calendar_only")"PENDING" else "SKIPPED"))
            val payload=JSONObject().put("activation_id",activationId).put("stage_id",qualification.stageId).put("occurrence_id",qualification.occurrenceId).put("qualified_at",observedAt).put("fire_at",java.time.Instant.ofEpochMilli(fireAt).toString()).put("alarm_revision",1).put("mode",mode)
            appendReport(db,plan.id,plan.grantId,"trigger",plan.desiredRevision,plan.definitionHash,payload,observedAt)
            db.execSQL("DELETE FROM evidence WHERE plan_id=?",arrayOf(plan.id))
            db.setTransactionSuccessful();return true
        } finally {db.endTransaction()}
    }

    /** The native device-protected fire transaction is the winner. No second alarm is dispatched here. */
    fun completeDaily(plan: ContextPlan, native: DailyAlarmCheckpoint, observedAt: String): Boolean {
        val cycle = plan.dailyCycle ?: return false
        val fired = native.firstFiredAtEpochMs ?: return false
        if (native.alarmId != cycle.alarmId || native.revision != cycle.alarmRevision || native.cycle != cycle.alarm) return false
        val arrival = fired < cycle.alarm.cutoffAtEpochMs
        val qualified = native.qualifiedAtEpochMs
        if (arrival && (qualified == null || qualified !in cycle.windowStartEpochMs..fired)) return false
        val payload = JSONObject().put("alarm_id",native.alarmId).put("alarm_revision",native.revision)
            .put("outcome",if (arrival) "arrival" else "cutoff").put("fired_at",java.time.Instant.ofEpochMilli(fired).toString())
        if (arrival) payload.put("qualified_at",java.time.Instant.ofEpochMilli(requireNotNull(qualified)).toString())
        val db = writableDatabase
        db.beginTransaction()
        try {
            val stored = get(plan.id) ?: return false
            if (stored.consumed || stored.canceled || stored.revision != plan.desiredRevision || stored.hash != plan.definitionHash ||
                stored.grantId != plan.grantId) return false
            val consumed = stored.cursor.copy(consumed=true,state=ContextState.COMMITTED,stageOrdinal=0,placeOrigin=null,
                activeOccurrenceId=null,activeOccurrenceEndsAtMs=null)
            db.execSQL("UPDATE plan SET consumed=1,cursor_json=? WHERE plan_id=?",
                arrayOf(cursorJson(consumed).toString(),plan.id))
            appendReport(db,plan.id,stored.grantId,"daily_completion",stored.revision,stored.hash,payload,observedAt)
            db.execSQL("DELETE FROM evidence WHERE plan_id=?",arrayOf(plan.id))
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    fun dispatch(planId:String):Dispatch? = readableDatabase.rawQuery("SELECT r.plan_id,r.activation_id,d.alarm_revision,d.fire_at,r.qualified_at,r.mode,r.delivery,r.label,r.notes,r.timezone,d.status,r.note_title,r.notes_preview FROM dispatch d JOIN receipt r ON r.plan_id=d.plan_id WHERE d.plan_id=?",arrayOf(planId)).use{c->if(!c.moveToFirst())null else Dispatch(c.getString(0),c.getString(1),c.getLong(2),c.getLong(3),c.getLong(4),c.getString(5),c.getString(6),c.getString(7),if(c.isNull(8))null else c.getString(8),c.getString(9),c.getString(10),if(c.isNull(11))null else c.getString(11),c.getString(12))}
    fun pendingDispatch():List<Dispatch> = readableDatabase.rawQuery("SELECT r.plan_id,r.activation_id,d.alarm_revision,d.fire_at,r.qualified_at,r.mode,r.delivery,r.label,r.notes,r.timezone,d.status,r.note_title,r.notes_preview FROM dispatch d JOIN receipt r ON r.plan_id=d.plan_id JOIN plan p ON p.plan_id=d.plan_id WHERE d.status='PENDING' OR (p.canceled=1 AND d.status!='CANCELED') ORDER BY r.qualified_at LIMIT 20",null).use{c->buildList{while(c.moveToNext())add(Dispatch(c.getString(0),c.getString(1),c.getLong(2),c.getLong(3),c.getLong(4),c.getString(5),c.getString(6),c.getString(7),if(c.isNull(8))null else c.getString(8),c.getString(9),c.getString(10),if(c.isNull(11))null else c.getString(11),c.getString(12)))}}
    fun markDispatch(planId:String,status:String,error:String?=null){
        val db=writableDatabase;db.beginTransaction()
        try{
            val prior=dispatch(planId)?:return
            if(prior.status==status || prior.status=="CANCELED")return
            db.execSQL("UPDATE dispatch SET status=?,last_error=? WHERE plan_id=? AND status!='CANCELED'",arrayOf(status,error,planId))
            val row=get(planId)
            if(row!=null && status in setOf("ARMED","MISSED")){
                val payload=JSONObject().put("result",if(status=="ARMED")"scheduled" else "missed").put("reason",error)
                appendReport(db,planId,row.grantId,"delivery",row.revision,row.hash,payload,java.time.Instant.now().toString())
            }
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }
    fun retryDispatch(planId:String,expectedRevision:Long,nextFireAt:Long,observedAt:String):Boolean {
        val db=writableDatabase;db.beginTransaction()
        try{
            val row=get(planId)?:return false
            val receipt=dispatch(planId)?:return false
            if(receipt.status!="PENDING" || receipt.alarmRevision!=expectedRevision || row.canceled)return false
            db.execSQL("UPDATE dispatch SET alarm_revision=alarm_revision+1,fire_at=? WHERE plan_id=? AND status='PENDING' AND alarm_revision=?",arrayOf(nextFireAt,planId,expectedRevision))
            val changed=db.rawQuery("SELECT changes()",null).use{it.moveToFirst();it.getInt(0)>0}
            if(changed){
                val payload=JSONObject().put("activation_id",receipt.activationId).put("alarm_revision",expectedRevision+1).put("fire_at",java.time.Instant.ofEpochMilli(nextFireAt).toString()).put("state","rescheduled").put("reason","dispatch_retry")
                appendReport(db,planId,row.grantId,"delivery",row.revision,row.hash,payload,observedAt)
            }
            db.setTransactionSuccessful();return changed
        }finally{db.endTransaction()}
    }


    data class Report(val planId:String,val sequence:Long,val grantId:String,val kind:String,val revision:Long,val hash:String,val payload:JSONObject,val observedAt:String)
    /** Ordinary lifecycle may upload only after this activation's causal context reports. */
    fun lifecycleReady(alarmId:String):Boolean = readableDatabase.rawQuery("SELECT EXISTS(SELECT 1 FROM receipt r JOIN report p ON p.plan_id=r.plan_id WHERE r.activation_id=? AND p.acknowledged=0 AND p.kind IN ('trigger','delivery'))",arrayOf(alarmId)).use{c->c.moveToFirst();c.getInt(0)==0}

    fun pendingReports(limit:Int=50):List<Report> = readableDatabase.rawQuery("SELECT plan_id,device_sequence,grant_id,kind,revision,definition_hash,payload_json,observed_at FROM report WHERE acknowledged=0 ORDER BY plan_id,device_sequence LIMIT ?",arrayOf(limit.toString())).use{c->buildList{while(c.moveToNext())add(Report(c.getString(0),c.getLong(1),c.getString(2),c.getString(3),c.getLong(4),c.getString(5),JSONObject(c.getString(6)),c.getString(7)))}}

    /** A snapshot gets a sequence exactly once and cannot replace a report in flight. */
    fun enqueueDiagnostic(planId: String, payload: JSONObject, observedAt: String): Boolean {
        if (payload.toString().toByteArray().size > 16 * 1024) return false
        val db = writableDatabase
        db.beginTransaction()
        try {
            val row = get(planId) ?: return false
            if (payload.optLong("revision") != row.revision) return false
            val pending = db.rawQuery(
                "SELECT 1 FROM report WHERE plan_id=? AND kind='diagnostic' AND acknowledged=0 LIMIT 1",
                arrayOf(planId)
            ).use { it.moveToFirst() }
            if (pending) return false
            appendReport(db, planId, row.grantId, "diagnostic", row.revision, row.hash, payload, observedAt)
            db.setTransactionSuccessful()
            return true
        } finally { db.endTransaction() }
    }

    fun acknowledge(planId: String, through: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("UPDATE report SET acknowledged=1 WHERE plan_id=? AND device_sequence<=?", arrayOf(planId, through))
            db.execSQL("""DELETE FROM report WHERE plan_id=? AND kind='diagnostic' AND acknowledged=1
                AND device_sequence < (SELECT MAX(device_sequence) FROM report WHERE plan_id=? AND kind='diagnostic' AND acknowledged=1)""",
                arrayOf(planId, planId))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun appendReport(db:SQLiteDatabase,planId:String,grantId:String,kind:String,revision:Long,hash:String,payload:JSONObject,observedAt:String){db.execSQL("UPDATE plan SET sequence=sequence+1 WHERE plan_id=?",arrayOf(planId));val sequence=db.rawQuery("SELECT sequence FROM plan WHERE plan_id=?",arrayOf(planId)).use{it.moveToFirst();it.getLong(0)};db.execSQL("INSERT INTO report(plan_id,device_sequence,grant_id,kind,revision,definition_hash,payload_json,observed_at) VALUES(?,?,?,?,?,?,?,?)",arrayOf(planId,sequence,grantId,kind,revision,hash,payload.toString(),observedAt))}

    private fun cursorJson(c: ContextCursor) = JSONObject()
        .put("stage", c.stageOrdinal).put("closed", JSONArray(c.closedOccurrenceIds.toList()))
        .put("activated_at", c.activationEpochMs).put("activated_elapsed", c.activationElapsedMs)
        .put("generation", c.generation).put("boot_id", c.bootId).put("state", c.state.name)
        .put("gap", c.gapReason).put("consumed", c.consumed).put("active_occurrence", c.activeOccurrenceId)
        .put("place_policy_version", c.placePolicyVersion).put("active_occurrence_ends_at", c.activeOccurrenceEndsAtMs)
        .put("place_origin", c.placeOrigin?.let { origin ->
            JSONObject().put("hash", origin.definitionHash).put("revision", origin.desiredRevision)
                .put("stage", origin.stageId).put("occurrence", origin.occurrenceId)
                .put("generation", origin.generation).put("boot_id", origin.bootId)
                .put("first_elapsed", origin.firstElapsedMs).put("last_elapsed", origin.lastElapsedMs)
        })

    private fun cursorFromJson(json: JSONObject): ContextCursor {
        val closed = json.optJSONArray("closed") ?: JSONArray()
        val origin = json.optJSONObject("place_origin")?.let { row ->
            ContextPlaceOrigin(row.getString("hash"), row.getLong("revision"), row.getString("stage"),
                row.getString("occurrence"), row.getLong("generation"), row.getString("boot_id"),
                row.getLong("first_elapsed"), row.getLong("last_elapsed"))
        }
        return ContextCursor(json.getInt("stage"), (0 until closed.length()).map { closed.getString(it) }.toSet(),
            json.getLong("activated_at"), json.getLong("activated_elapsed"), json.getLong("generation"),
            json.getString("boot_id"), ContextState.valueOf(json.getString("state")),
            json.optString("gap").takeUnless { it == "null" || it.isEmpty() }, json.optBoolean("consumed"),
            json.optString("active_occurrence").takeUnless { it == "null" || it.isEmpty() }, origin,
            json.optInt("place_policy_version"), json.optLong("active_occurrence_ends_at").takeIf { json.has("active_occurrence_ends_at") })
    }
}
