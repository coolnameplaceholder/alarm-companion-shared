import assert from "node:assert/strict";
import test from "node:test";
import {effectiveUrgency,legacyModeForPolicy,resolveDelivery} from "../src/delivery.ts";
import {mutateAlarm,validateAlarm} from "../src/ledger.ts";
import {sqliteEnv} from "./sqlite-d1.ts";
import {createSeries,overrideOccurrence,updateSeries} from "../src/series.ts";

const future=()=>new Date(Date.now()+86_400_000).toISOString();
const base=()=>({fire_at:future(),display_timezone:"UTC",label:"Synthetic delivery test"});

test("creation defaults distinguish Events from Reminders; explicit delivery overrides either default",()=>{
  assert.deepEqual(resolveDelivery({}),{mode:"vibrate",alert_policy:"vibrate"});
  assert.deepEqual(resolveDelivery({entity_kind:"reminder"}),{mode:"vibrate",alert_policy:"vibrate"});
  assert.deepEqual(resolveDelivery({entity_kind:"event"}),{mode:"silent",alert_policy:"none"});
  assert.deepEqual(resolveDelivery({entity_kind:"event",urgency:"no_urgency"}),{mode:"vibrate",alert_policy:"vibrate"});
  assert.deepEqual(resolveDelivery({entity_kind:"event",urgency:"low"}),{mode:"loud",alert_policy:"gentle"});
  assert.deepEqual(resolveDelivery({entity_kind:"event",urgency:"high"}),{mode:"loud",alert_policy:"urgent"});
  assert.deepEqual(resolveDelivery({entity_kind:"event",alert_policy:"vibrate"}),{mode:"vibrate",alert_policy:"vibrate"});
  assert.deepEqual(resolveDelivery({entity_kind:"event",mode:"silent"}),{mode:"silent",alert_policy:"legacy_silent"});
  assert.deepEqual(resolveDelivery({entity_kind:"event"},"gentle"),{mode:"loud",alert_policy:"gentle"});
  assert.deepEqual(resolveDelivery({urgency:"no_urgency"}),{mode:"vibrate",alert_policy:"vibrate"});
  assert.deepEqual(resolveDelivery({urgency:"low"}),{mode:"loud",alert_policy:"gentle"});
  assert.deepEqual(resolveDelivery({urgency:"high"}),{mode:"loud",alert_policy:"urgent"});
  assert.deepEqual(resolveDelivery({calendar_only:true}),{mode:"silent",alert_policy:"none"});
  assert.equal(effectiveUrgency("legacy_silent"),null);
  assert.equal(validateAlarm(base()),null);
  assert.equal(validateAlarm({...base(),urgency:"low"}),null);
  assert.equal(validateAlarm({...base(),calendar_only:true}),null);
});

test("direct Event and Reminder creation defaults never rewrite existing delivery during unrelated edits",async()=>{
  const env=sqliteEnv();
  for(const entity_kind of ["event","reminder",undefined] as const){
    const input={...base(),entity_kind,duration_minutes:60};
    const created=await mutateAlarm(env,crypto.randomUUID(),null,input);
    const read=()=>env.sqlite.prepare("SELECT alert_policy,mode FROM alarms WHERE alarm_id=?").get(created.alarm_id);
    assert.equal(read()?.alert_policy,entity_kind==="event"?"none":"vibrate");
    await mutateAlarm(env,crypto.randomUUID(),created.alarm_id,{...input,label:"Unrelated rename"});
    assert.equal(read()?.alert_policy,entity_kind==="event"?"none":"vibrate");
  }
  for(const alert_policy of ["none","vibrate","gentle","urgent","legacy_silent"] as const){
    const input={...base(),entity_kind:"event" as const,duration_minutes:60};
    const created=await mutateAlarm(env,crypto.randomUUID(),null,{...input,alert_policy});
    await mutateAlarm(env,crypto.randomUUID(),created.alarm_id,{...input,label:"Policy-preserving rename"});
    assert.equal(env.sqlite.prepare("SELECT alert_policy FROM alarms WHERE alarm_id=?").get(created.alarm_id)?.alert_policy,alert_policy);
  }
  env.sqlite.close();
});

test("direct recurring creation uses entity defaults and omitted update delivery preserves all existing policies",async()=>{
  const env=sqliteEnv();const now=Date.parse("2026-10-01T00:00:00Z");
  const baseSpec={label:"Synthetic default series",duration_minutes:60,time_local:"09:00",timezone:"UTC",start_date:"2026-10-02",recurrence:{kind:"daily" as const}};
  for(const entity_kind of ["event","reminder",undefined] as const){
    const made=await createSeries(env,crypto.randomUUID(),{...baseSpec,entity_kind},now);
    assert.equal(env.sqlite.prepare("SELECT DISTINCT alert_policy FROM alarms WHERE series_id=?").get(made.series_id)?.alert_policy,entity_kind==="event"?"none":"vibrate");
  }
  for(const alert_policy of ["none","vibrate","gentle","urgent","legacy_silent"] as const){
    const input={...baseSpec,entity_kind:"event" as const};
    const made=await createSeries(env,crypto.randomUUID(),{...input,alert_policy},now);
    await updateSeries(env,crypto.randomUUID(),made.series_id,{...input,label:"Unrelated series rename"},"2026-10-02",now);
    assert.deepEqual(env.sqlite.prepare("SELECT DISTINCT alert_policy FROM alarms WHERE series_id=?").all(made.series_id).map(row=>row.alert_policy),[alert_policy]);
    const rule=env.sqlite.prepare("SELECT spec_json FROM series_rules WHERE series_id=? ORDER BY revision DESC LIMIT 1").get(made.series_id)!;
    assert.equal(JSON.parse(String(rule.spec_json)).alert_policy,alert_policy);
  }
  env.sqlite.close();
});

test("series delivery normalization preserves production note fields and accepted retries",async()=>{
  const env=sqliteEnv();const now=Date.parse("2026-10-01T00:00:00Z");
  const input={label:"Synthetic note preservation",entity_kind:"event" as const,duration_minutes:60,time_local:"09:00",timezone:"UTC",start_date:"2026-10-02",recurrence:{kind:"daily" as const}};
  const original={notes:"  Full body  ",note_title:"Small title",notes_preview:"title" as const};
  const made=await createSeries(env,crypto.randomUUID(),{...input,...original,alert_policy:"gentle"},now);
  const request=crypto.randomUUID();const edit={...input,label:"Unrelated rename"};
  await updateSeries(env,request,made.series_id,edit,input.start_date,now);
  const read=()=>env.sqlite.prepare("SELECT DISTINCT notes,note_title,notes_preview,alert_policy FROM alarms WHERE series_id=?").all(made.series_id).map(row=>({...row}));
  assert.deepEqual(read(),[{...original,alert_policy:"gentle"}]);
  await updateSeries(env,crypto.randomUUID(),made.series_id,{...input,notes:null,note_title:null,notes_preview:"body",alert_policy:"none"},input.start_date,now);
  assert.equal((await updateSeries(env,request,made.series_id,edit,input.start_date,now)).duplicate,true);
  assert.deepEqual(read(),[{notes:null,note_title:null,notes_preview:"body",alert_policy:"none"}]);
  env.sqlite.close();
});

test("legacy series mode echoes preserve canonical delivery; different modes override and retries retain their accepted meaning",async()=>{
  const env=sqliteEnv();const now=Date.parse("2026-10-01T00:00:00Z");
  const input={label:"Synthetic legacy series",entity_kind:"event" as const,duration_minutes:60,time_local:"09:00",timezone:"UTC",start_date:"2026-10-02",recurrence:{kind:"daily" as const}};
  for(const alert_policy of ["gentle","none","legacy_silent"] as const){
    const mode=legacyModeForPolicy(alert_policy);
    const made=await createSeries(env,crypto.randomUUID(),{...input,mode,alert_policy},now);
    const echoed={...input,label:"Legacy client unrelated rename",mode};const request=crypto.randomUUID();
    const changed=await updateSeries(env,request,made.series_id,echoed,input.start_date,now);
    const policies=()=>env.sqlite.prepare("SELECT DISTINCT alert_policy FROM alarms WHERE series_id=?").all(made.series_id).map(row=>row.alert_policy);
    assert.deepEqual(policies(),[alert_policy]);
    assert.equal((await updateSeries(env,request,made.series_id,echoed,input.start_date,now)).duplicate,true);
    await updateSeries(env,crypto.randomUUID(),made.series_id,{...input,mode:"vibrate"},input.start_date,now);
    assert.deepEqual(policies(),["vibrate"]);
    const replay=await updateSeries(env,request,made.series_id,echoed,input.start_date,now);
    assert.equal(replay.duplicate,true);assert.equal(replay.revision,changed.revision);
    assert.deepEqual(policies(),["vibrate"]);
    await assert.rejects(updateSeries(env,request,made.series_id,{...echoed,label:"Changed request payload"},input.start_date,now),/request_id_reused/);
  }
  env.sqlite.close();
});

test("contradictory delivery requests fail rather than choosing a louder or quieter action",()=>{
  assert.equal(validateAlarm({...base(),urgency:"low" as const,mode:"vibrate" as const}),"contradictory_delivery");
  assert.equal(validateAlarm({...base(),urgency:"high" as const,calendar_only:true}),"contradictory_delivery");
  assert.equal(validateAlarm({...base(),alert_policy:"gentle" as const,mode:"silent" as const}),"contradictory_delivery");
});

test("omitted update delivery preserves existing gentle and legacy silent; explicit change advances revision",async()=>{
  const env=sqliteEnv();const one=await mutateAlarm(env,crypto.randomUUID(),null,{...base(),urgency:"low"});
  const two=await mutateAlarm(env,crypto.randomUUID(),one.alarm_id,{...base(),label:"Renamed"});
  assert.equal(two.revision,2);
  const read=async(id:string)=>env.ALARM_DB.prepare("SELECT alert_policy,mode,revision FROM alarms WHERE alarm_id=?").bind(id).first<{alert_policy:string;mode:string;revision:number}>();
  assert.equal((await read(one.alarm_id))?.alert_policy,"gentle");
  await mutateAlarm(env,crypto.randomUUID(),one.alarm_id,{...base(),label:"Legacy client renamed",mode:"loud"});
  assert.equal((await read(one.alarm_id))?.alert_policy,"gentle");
  const quiet=await mutateAlarm(env,crypto.randomUUID(),null,{...base(),mode:"silent"});
  await mutateAlarm(env,crypto.randomUUID(),quiet.alarm_id,{...base(),label:"Legacy unchanged"});
  assert.equal((await read(quiet.alarm_id))?.alert_policy,"legacy_silent");
  await mutateAlarm(env,crypto.randomUUID(),one.alarm_id,{...base(),calendar_only:true});
  assert.equal((await read(one.alarm_id))?.alert_policy,"none");
  await mutateAlarm(env,crypto.randomUUID(),one.alarm_id,{...base(),label:"Legacy calendar-only edit",mode:"silent"});
  assert.equal((await read(one.alarm_id))?.alert_policy,"none");
  await mutateAlarm(env,crypto.randomUUID(),one.alarm_id,{...base(),urgency:"no_urgency"});
  assert.equal((await read(one.alarm_id))?.alert_policy,"vibrate");
});

test("recurring occurrence urgency override changes only its own delivery and preserves the series",async()=>{
  const env=sqliteEnv();const now=Date.parse("2026-10-01T00:00:00Z");
  const spec={label:"Synthetic series",...resolveDelivery({urgency:"low"}),time_local:"09:00",timezone:"UTC",start_date:"2026-10-02",recurrence:{kind:"daily" as const}};
  const created=await createSeries(env,crypto.randomUUID(),spec,now);
  const rows=(await env.ALARM_DB.prepare("SELECT alarm_id,occurrence_local_date,alert_policy FROM alarms WHERE series_id=? ORDER BY occurrence_local_date LIMIT 2").bind(created.series_id).all<{alarm_id:string;occurrence_local_date:string;alert_policy:string}>()).results;
  assert.equal(rows.length,2);
  await overrideOccurrence(env,crypto.randomUUID(),rows[0].alarm_id,{time_local:"10:00",urgency:"high"},now);
  const selected=await env.ALARM_DB.prepare("SELECT alert_policy,mode FROM alarms WHERE alarm_id=?").bind(rows[0].alarm_id).first<{alert_policy:string;mode:string}>();
  const next=await env.ALARM_DB.prepare("SELECT alert_policy FROM alarms WHERE alarm_id=?").bind(rows[1].alarm_id).first<{alert_policy:string}>();
  assert.equal(selected?.alert_policy,"urgent");assert.equal(selected?.mode,"loud");
  assert.equal(next?.alert_policy,"gentle");
  const rule=await env.ALARM_DB.prepare("SELECT spec_json FROM series_rules WHERE series_id=? LIMIT 1").bind(created.series_id).first<{spec_json:string}>();
  assert.equal(JSON.parse(rule!.spec_json).alert_policy,"gentle");
});
