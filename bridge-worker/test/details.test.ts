import test from "node:test";
import {DatabaseSync as sqliteDatabaseSync} from "node:sqlite";
import {readFileSync,readdirSync} from "node:fs";
import assert from "node:assert/strict";
import {sqliteEnv} from "./sqlite-d1.ts";
import {mutateAlarm} from "../src/ledger.ts";
import {patchItemDetails} from "../src/details.ts";
import {createSeries,materializeSeries} from "../src/series.ts";
import {rescheduleAlarm} from "../src/reschedule.ts";

const future=()=>new Date(Date.now()+86_400_000).toISOString();
const base=()=>({fire_at:future(),display_timezone:"UTC",label:"Test",mode:"vibrate" as const,notes:"  old body  ",note_title:" Heading ",notes_preview:"title" as const});

test("details CAS preserves exact bytes, schedule and omitted fields; replay is idempotent",async()=>{
 const env=sqliteEnv();const created=await mutateAlarm(env,crypto.randomUUID(),null,base());const id=created.alarm_id;
 const before=env.sqlite.prepare("SELECT * FROM alarms WHERE alarm_id=?").get(id) as Record<string,unknown>;
 const request=crypto.randomUUID();const changed=await patchItemDetails(env,request,id,{note_title:null},1);
 assert.equal(changed.duplicate,false);assert.equal(changed.desired?.revision,2);
 const after=env.sqlite.prepare("SELECT * FROM alarms WHERE alarm_id=?").get(id) as Record<string,unknown>;
 for(const field of ["fire_at","fire_at_epoch_ms","mode","alert_policy","notes","notes_preview","label","snooze_count"])assert.equal(after[field],before[field],field);
 assert.equal(after.note_title,null);assert.equal((await patchItemDetails(env,request,id,{note_title:null},1)).duplicate,true);
 await assert.rejects(patchItemDetails(env,request,id,{notes:null},1),/request_id_reused/);
 await assert.rejects(patchItemDetails(env,crypto.randomUUID(),id,{notes:null},1),/revision_conflict/);
 assert.equal(env.sqlite.prepare("SELECT count(*) AS n FROM control_commands WHERE operation='details_patch'").get()?.n,1);
});

test("older update and recurrence materialization retain exact note bytes and occurrence override",async()=>{
 const env=sqliteEnv();const created=await mutateAlarm(env,crypto.randomUUID(),null,base());
 await mutateAlarm(env,crypto.randomUUID(),created.alarm_id,{...base(),notes:undefined,note_title:undefined,notes_preview:undefined,label:"Other"});
 assert.equal((env.sqlite.prepare("SELECT notes FROM alarms WHERE alarm_id=?").get(created.alarm_id) as {notes:string}).notes,"  old body  ");
 const start=new Date(Date.now()+3*86_400_000).toISOString().slice(0,10);
 const made=await createSeries(env,crypto.randomUUID(),{label:"Series",mode:"vibrate",time_local:"10:00",timezone:"UTC",start_date:start,recurrence:{kind:"daily"},notes:"  series body  ",note_title:"Tiny",notes_preview:"title"});
 const row=env.sqlite.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? ORDER BY occurrence_local_date LIMIT 1").get(made.series_id) as {alarm_id:string;revision:number};
 await patchItemDetails(env,crypto.randomUUID(),row.alarm_id,{notes:"  edited  "},row.revision);
 await materializeSeries(env,made.series_id);
 await rescheduleAlarm(env,{request_id:crypto.randomUUID(),alarm_id:row.alarm_id,target_local_date:start,target_time_local:"12:00",timezone:"UTC"});
 await materializeSeries(env,made.series_id);
 const after=env.sqlite.prepare("SELECT notes,note_title,notes_preview FROM alarms WHERE alarm_id=?").get(row.alarm_id) as {notes:string;note_title:string;notes_preview:string};
 assert.deepEqual({...after},{notes:"  edited  ",note_title:"Tiny",notes_preview:"title"});
});

test("following details change respects a separate occurrence override and keeps times",async()=>{
 const env=sqliteEnv();const start=new Date(Date.now()+3*86_400_000).toISOString().slice(0,10);
 const made=await createSeries(env,crypto.randomUUID(),{label:"Series",mode:"vibrate",time_local:"10:00",timezone:"UTC",start_date:start,recurrence:{kind:"daily"},notes:" old ",note_title:"Old",notes_preview:"body"});
 const rows=env.sqlite.prepare("SELECT alarm_id,revision,fire_at_epoch_ms,occurrence_local_date FROM alarms WHERE series_id=? ORDER BY occurrence_local_date LIMIT 3").all(made.series_id) as Array<{alarm_id:string;revision:number;fire_at_epoch_ms:number;occurrence_local_date:string}>;
 assert.equal(rows.length,3);
 await patchItemDetails(env,crypto.randomUUID(),rows[1]!.alarm_id,{notes:" one-off "},rows[1]!.revision);
 await patchItemDetails(env,crypto.randomUUID(),rows[0]!.alarm_id,{notes:" from here ",note_title:"New",notes_preview:"title"},rows[0]!.revision,"this_and_following");
 await materializeSeries(env,made.series_id);
 const after=rows.map(r=>env.sqlite.prepare("SELECT notes,note_title,notes_preview,fire_at_epoch_ms FROM alarms WHERE alarm_id=?").get(r.alarm_id) as {notes:string;note_title:string;notes_preview:string;fire_at_epoch_ms:number});
 assert.deepEqual(after.map(r=>r.notes),[" from here "," one-off "," from here "]);
 assert.deepEqual(after.map(r=>r.note_title),["New","New","New"]);
 assert.deepEqual(after.map(r=>r.notes_preview),["title","title","title"]);
 assert.deepEqual(after.map(r=>r.fire_at_epoch_ms),rows.map(r=>r.fire_at_epoch_ms));
});

test("notes migration is additive and defaults legacy preview to body",()=>{
 const {DatabaseSync}=requireSqlite();
 const db=new DatabaseSync(":memory:");
 for(const file of migrationFiles())if(file<"0012_notes.sql")db.exec(readMigration(file));
 const id=crypto.randomUUID(),fire=future();
 db.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,notes,created_at,updated_at) VALUES(?,4,?,?,?,?,?,?,?, ?,?)")
   .run(id,fire,Date.parse(fire),"UTC","Legacy","vibrate","vibrate","  legacy  ",fire,fire);
 db.exec(readMigration("0012_notes.sql"));
 const row=db.prepare("SELECT revision,notes,note_title,notes_preview FROM alarms WHERE alarm_id=?").get(id) as {revision:number;notes:string;note_title:string|null;notes_preview:string};
 assert.equal(row.revision,4);assert.equal(row.notes,"  legacy  ");assert.equal(row.note_title,null);assert.equal(row.notes_preview,"body");db.close();
});

function requireSqlite(){return {DatabaseSync:sqliteDatabaseSync};}
function migrationFiles(){return readdirSync(new URL("../migrations/",import.meta.url)).filter(file=>/^\d{4}_.*\.sql$/.test(file)).sort();}
function readMigration(file:string){return readFileSync(new URL(`../migrations/${file}`,import.meta.url),"utf8");}
