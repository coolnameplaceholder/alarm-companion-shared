import test from "node:test";
import assert from "node:assert/strict";
import {mutateAlarm} from "../src/ledger.ts";
import {patchItemDetails} from "../src/details.ts";
import {getActivity} from "../src/activity.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

test("generic updates and details patches audit actual note changes without storing bodies",async()=>{
  const env=sqliteEnv(),fire=new Date(Date.now()+86_400_000).toISOString();
  const base={fire_at:fire,display_timezone:"UTC",label:"Morning",mode:"vibrate" as const};
  const created=await mutateAlarm(env,crypto.randomUUID(),null,{...base,notes:"  private body  ",note_title:" private heading ",notes_preview:"title"});
  const id=created.alarm_id;
  const expected=new Map<number,number>([[1,0]]);
  await mutateAlarm(env,crypto.randomUUID(),id,{...base,label:"Renamed"});expected.set(2,0);
  await mutateAlarm(env,crypto.randomUUID(),id,{...base,label:"Renamed",notes:"  edited body  "});expected.set(3,1);
  await mutateAlarm(env,crypto.randomUUID(),id,{...base,label:"Renamed",note_title:null});expected.set(4,1);
  await mutateAlarm(env,crypto.randomUUID(),id,{...base,label:"Renamed",notes_preview:"body"});expected.set(5,1);
  await patchItemDetails(env,crypto.randomUUID(),id,{notes:"  second body  "},5);expected.set(6,1);
  await patchItemDetails(env,crypto.randomUUID(),id,{notes:"  second body  "},6);expected.set(7,0);
  const rows=env.sqlite.prepare("SELECT revision,notes_changed,before_json,after_json FROM activity_mutations WHERE entity_id=? ORDER BY revision").all(id) as Array<{revision:number;notes_changed:number;before_json:string|null;after_json:string|null}>;
  assert.deepEqual(rows.map(row=>[row.revision,row.notes_changed]),[...expected]);
  for(const row of rows){
    const serialized=JSON.stringify([row.before_json,row.after_json]);
    for(const secret of ["private body","private heading","edited body","second body","note_title","notes_preview","notes"])
      assert.equal(serialized.includes(secret),false,`revision ${row.revision} leaked ${secret}`);
  }
  const canonical=env.sqlite.prepare("SELECT notes,note_title,notes_preview FROM alarms WHERE alarm_id=?").get(id) as {notes:string;note_title:string|null;notes_preview:string};
  assert.deepEqual({...canonical},{notes:"  second body  ",note_title:null,notes_preview:"body"});
  const activity=await getActivity(env,{entity_id:id});
  assert.deepEqual(activity.events.filter(event=>event.provenance==="accepted_mutation").sort((a,b)=>Number(a.revision)-Number(b.revision)).map(event=>[event.revision,event.notes_changed]),[...expected].map(([revision,changed])=>[revision,Boolean(changed)]));
  env.sqlite.close();
});
