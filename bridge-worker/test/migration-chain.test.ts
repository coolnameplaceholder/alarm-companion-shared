import test from "node:test";
import assert from "node:assert/strict";
import {DatabaseSync} from "node:sqlite";
import {readFileSync,readdirSync} from "node:fs";

const files=readdirSync(new URL("../migrations/",import.meta.url)).filter(name=>/^\d{4}_.*\.sql$/.test(name)).sort();
function apply(db:DatabaseSync,name:string){db.exec(readFileSync(new URL(`../migrations/${name}`,import.meta.url),"utf8"));}

test("full additive migration chain retains v1 identity and a monotonic revision",()=>{
 const db=new DatabaseSync(":memory:");apply(db,files[0]!);
 const id=crypto.randomUUID(),date="2030-01-01T10:00:00.000Z";
 db.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,canceled,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)")
  .run(id,4,date,Date.parse(date),"UTC","Legacy","vibrate",0,date,date);
 for(const file of files.slice(1))apply(db,file);
 const row=db.prepare("SELECT alarm_id,revision,label,notes,note_title,notes_preview,fire_at FROM alarms WHERE alarm_id=?").get(id) as Record<string,unknown>;
 assert.equal(row.alarm_id,id);assert.equal(row.revision,5);assert.equal(row.fire_at,date); // v7 priority normalization legitimately advances the head.
 assert.equal(row.notes,null);assert.equal(row.note_title,null);assert.equal(row.notes_preview,"body");db.close();
});

test("v10 snooze, history and exact note bytes survive activity, notes and conditional upgrades",()=>{
 const db=new DatabaseSync(":memory:");for(const file of files.filter(file=>file<"0011_activity.sql"))apply(db,file);
 const id=crypto.randomUUID(),date="2030-01-01T10:00:00.000Z";
 db.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,canceled,created_at,updated_at,notes,snoozed_until,snooze_count) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")
  .run(id,7,date,Date.parse(date),"UTC","Legacy","vibrate",0,date,date,"  exact body  ",date,2);
 db.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at) VALUES(?,?,?,?)").run(id,7,"snoozed",date);
 for(const file of files.filter(file=>file>="0011_activity.sql"))apply(db,file);
 const row=db.prepare("SELECT revision,notes,note_title,notes_preview,snoozed_until,snooze_count FROM alarms WHERE alarm_id=?").get(id) as Record<string,unknown>;
 assert.equal(row.revision,7);assert.equal(row.notes,"  exact body  ");assert.equal(row.note_title,null);assert.equal(row.notes_preview,"body");assert.equal(row.snoozed_until,date);assert.equal(row.snooze_count,2);
 assert.equal((db.prepare("SELECT count(*) AS n FROM alarm_history WHERE alarm_id=?").get(id) as {n:number}).n,1);db.close();
});
