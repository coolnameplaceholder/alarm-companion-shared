import test from "node:test";
import assert from "node:assert/strict";
import {getActivity,getStats} from "../src/activity.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

const FROM="2026-01-01T00:00:00Z",TO="2026-12-31T23:59:59Z";
function alarm(env:ReturnType<typeof sqliteEnv>,id:string,label=id,series:string|null=null){
  env.sqlite.prepare(`INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,canceled,created_at,updated_at,alert_policy,series_id,entity_kind)
    VALUES(?,1,'2026-10-07T10:00:00.000Z',1791367200000,'UTC',?,'loud',0,'2026-10-01T00:00:00.000Z','2026-10-01T00:00:00.000Z','gentle',?,'reminder')`).run(id,label,series);
}
function history(env:ReturnType<typeof sqliteEnv>,id:string,state:string,at:string,ack:string|null,count:number|null=null,until:string|null=null,revision=1){
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,acknowledgement_id,snooze_count,snoozed_until) VALUES(?,?,?,?,?,?,?)").run(id,revision,state,at,ack,count,until);
}

test("timeline keyset pages are stable, dedupe by acknowledgement identity and filter before limit",async()=>{
  const env=sqliteEnv();alarm(env,"a","Wake up");alarm(env,"b","Low and High");
  history(env,"a","fired","2026-10-07T10:00:00.000Z","ack-fire",null);
  history(env,"a","snoozed","2026-10-07T10:01:00.000Z","ack-s1",1,"2026-10-07T10:11:00.000Z");
  history(env,"a","snoozed","2026-10-07T10:12:00.000Z","ack-s2",2,"2026-10-07T10:22:00.000Z");
  history(env,"a","dismissed","2026-10-07T10:23:00.000Z","ack-dismiss");
  history(env,"b","fired","2026-10-06T10:00:00.000Z","ack-old",null);
  // Output bookkeeping is hidden, legacy rows with sequence IDs remain visible.
  history(env,"b","output_started","2026-10-07T10:30:00.000Z","ack-output");
  history(env,"b","missed","2026-10-07T10:31:00.000Z",null);
  const first=await getActivity(env,{from:FROM,to:TO,limit:2});
  assert.equal(first.events.length,2);assert.ok(first.next_cursor);
  history(env,"b","missed","2026-10-07T09:59:00.000Z","late-ack");
  env.sqlite.prepare("UPDATE alarm_history SET received_at='9999-01-01T00:00:00Z' WHERE acknowledgement_id='late-ack'").run();
  const next=await getActivity(env,{from:FROM,to:TO,limit:2,cursor:first.next_cursor!});
  assert.equal(new Set([...first.events,...next.events].map(x=>x.event_id)).size,4);
  assert.equal([...first.events,...next.events].some(x=>x.event_id.includes("late-ack")),false);
  assert.equal([...first.events,...next.events].some(x=>x.event_id.includes("ack-output")),false);
  assert.equal([...first.events,...next.events].some(x=>x.title_source==="current_fallback"),true);
  const filtered=await getActivity(env,{from:FROM,to:TO,limit:1,action:"snooze"});
  assert.equal(filtered.events.length,1);assert.equal(filtered.events[0].action,"snooze");
  assert.equal(filtered.events[0].snooze_count,2);
  assert.equal(filtered.events[0].duration_ms,600000);
  await assert.rejects(getActivity(env,{from:FROM,to:TO,limit:1,cursor:first.next_cursor!,action:"dismiss"}),/cursor_query_mismatch/);
  env.sqlite.close();
});

test("Activity outcome filters map UI choices to observed lifecycle and accepted edits",async()=>{
  const env=sqliteEnv();alarm(env,"delivery","Gentle delivery");
  history(env,"delivery","fired","2026-10-07T10:00:00Z","gentle-fire");
  env.sqlite.prepare(`INSERT INTO activity_mutations(event_id,command_id,entity_id,revision,happened_at,action,source,entity_kind)
    VALUES('mutation:edit','edit-request','delivery',2,'2026-10-07T10:01:00Z','edit','worker_control','reminder')`).run();

  const success=await getActivity(env,{from:FROM,to:TO,alert_policy:"gentle",outcome:"success"});
  assert.equal(success.events.length,1);
  assert.equal(success.events[0].event_id,"history:gentle-fire");
  assert.equal(success.events[0].action,"fire");
  const unknown=await getActivity(env,{from:FROM,to:TO,outcome:"unknown"});
  assert.deepEqual(unknown.events.map(x=>x.action),["edit"]);
  const failure=await getActivity(env,{from:FROM,to:TO,outcome:"failed"});
  assert.deepEqual(failure.events,[]);
  await assert.rejects(getActivity(env,{from:FROM,to:TO,outcome:"anything"}),/invalid_activity_outcome/);
  await assert.rejects(getActivity(env,{from:FROM,to:TO,source:"made_up_source"}),/invalid_activity_source/);
  await assert.rejects(getActivity(env,{from:FROM,to:TO,provenance:"made_up_provenance"}),/invalid_activity_provenance/);
  env.sqlite.close();
});

test("multi-select dimensions OR internally, combine by AND, and bind cursors to canonical filters",async()=>{
  const env=sqliteEnv();alarm(env,"high","High","series-high");alarm(env,"low","Low");alarm(env,"high-2","High two","series-high");
  env.sqlite.prepare("UPDATE alarms SET alert_policy='urgent',entity_kind='event',calendar_event_id='calendar-1' WHERE alarm_id='high'").run();
  env.sqlite.prepare("UPDATE alarms SET alert_policy='urgent' WHERE alarm_id='high-2'").run();
  history(env,"high","snoozed","2026-10-07T10:00:00Z","s-high",1,"2026-10-07T10:10:00Z");
  history(env,"low","dismissed","2026-10-07T10:01:00Z","d-low");
  history(env,"high-2","dismissed","2026-10-07T10:02:00Z","d-high");
  const either=await getActivity(env,{from:FROM,to:TO,action:"snooze,dismiss",alert_policy:"gentle,urgent"});
  assert.equal(either.events.length,3,"OR within action and delivery dimensions");
  const highOnly=await getActivity(env,{from:FROM,to:TO,action:["snooze","dismiss"],alert_policy:"urgent"});
  assert.deepEqual(highOnly.events.map(e=>e.event_id),["history:d-high","history:s-high"],"(Snooze OR Dismiss) AND High");
  const combined=await getActivity(env,{from:FROM,to:TO,action:["dismiss","snooze"],alert_policy:["urgent","gentle"],entity_kind:"event",recurring:true,linked:true});
  assert.deepEqual(combined.events.map(e=>e.event_id),["history:s-high"],"each filter dimension combines by AND");
  const first=await getActivity(env,{from:FROM,to:TO,limit:1,action:"dismiss,snooze,snooze",alert_policy:"urgent,gentle"});
  assert.ok(first.next_cursor);
  const next=await getActivity(env,{from:FROM,to:TO,limit:1,cursor:first.next_cursor!,action:["snooze","dismiss"],alert_policy:["gentle","urgent","urgent"]});
  assert.equal(next.events.length,1,"cursor accepts an equivalent reordered/deduplicated selection set");
  assert.ok(next.next_cursor);
  const last=await getActivity(env,{from:FROM,to:TO,limit:1,cursor:next.next_cursor!,action:["snooze","dismiss"],alert_policy:["gentle","urgent"]});
  assert.equal(last.next_cursor,null);
  assert.equal(new Set([...first.events,...next.events,...last.events].map(e=>e.event_id)).size,3,"pagination returns every selected row once");
  await assert.rejects(getActivity(env,{from:FROM,to:TO,limit:1,cursor:first.next_cursor!,action:["dismiss"],alert_policy:["gentle","urgent"]}),/cursor_query_mismatch/);
  await assert.rejects(getActivity(env,{from:FROM,to:TO,action:Array(17).fill("snooze")}),/invalid_activity_action/);
  env.sqlite.close();
});

test("accepted command audit snapshots a move and urgency change without note bodies, duplicate requests stay one row",async()=>{
  const env=sqliteEnv();alarm(env,"move","Morning");
  env.sqlite.prepare("UPDATE alarms SET fire_at='2026-10-07T12:00:00Z',alert_policy='urgent',mode='loud',revision=2 WHERE alarm_id='move'").run();
  env.sqlite.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES('req-1','move','set_policy',2,'{\"alert_policy\":\"urgent\"}','2026-10-07T09:00:00Z')").run();
  env.sqlite.prepare("INSERT OR IGNORE INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES('req-1','move','set_policy',2,'{\"alert_policy\":\"urgent\"}','2026-10-07T09:00:00Z')").run();
  env.sqlite.prepare("UPDATE alarms SET fire_at='2026-10-07T13:00:00Z',revision=3 WHERE alarm_id='move'").run();
  env.sqlite.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) VALUES('cmd-move','req-move','move',3,'schedule','2026-10-07T10:00:00Z')").run();
  const audited=env.sqlite.prepare("SELECT * FROM activity_mutations").all() as Array<Record<string,unknown>>;
  assert.equal(audited.length,2);assert.ok(audited.some(x=>x.action==="urgency"));assert.ok(audited.some(x=>x.action==="move"));
  assert.equal(audited.some(x=>JSON.stringify(x.after_json).includes("notes")),false);
  const rows=await getActivity(env,{from:FROM,to:TO,action:"urgency"});
  assert.equal(rows.events.length,1);assert.equal(rows.events[0].provenance,"accepted_mutation");
  assert.equal((rows.events[0].before as Record<string,unknown>).fire_at,"2026-10-07T10:00:00.000Z");
  assert.equal((rows.events[0].after as Record<string,unknown>).fire_at,"2026-10-07T12:00:00Z");
  assert.equal((rows.events[0].before as Record<string,unknown>).alert_policy,"gentle");
  assert.equal((rows.events[0].after as Record<string,unknown>).alert_policy,"urgent");
  assert.equal(rows.events[0].title,"Morning");assert.equal(rows.events[0].title_source,"snapshot");assert.equal(rows.events[0].metadata_source,"snapshot");assert.equal(rows.events[0].action,"urgency");
  assert.ok(rows.events[0].received_at);
  const move=await getActivity(env,{from:FROM,to:TO,action:"move"});
  assert.equal(move.events.length,1);assert.equal((move.events[0].before as Record<string,unknown>).fire_at,"2026-10-07T12:00:00Z");
  assert.equal((move.events[0].after as Record<string,unknown>).fire_at,"2026-10-07T13:00:00Z");
  env.sqlite.close();
});

test("legacy sequence identities, stale observations and large keyset pages remain honest",async()=>{
  const env=sqliteEnv();alarm(env,"old","Legacy");
  // Same acknowledgement replay is one lifecycle row; stale revision evidence
  // remains historical and cannot change the canonical current revision.
  history(env,"old","fired","2026-10-01T10:00:00Z","same-ack",null, null,1);
  env.sqlite.prepare("INSERT OR IGNORE INTO alarm_history(alarm_id,revision,state,observed_at,acknowledgement_id) VALUES('old',1,'fired','2026-10-01T10:00:00Z','same-ack')").run();
  history(env,"old","snoozed","2026-10-01T10:01:00Z",null,1,"2026-10-01T10:11:00Z",1);
  assert.equal(env.sqlite.prepare("SELECT revision FROM alarms WHERE alarm_id='old'").get()?.revision,1);
  for(let i=0;i<1_050;i++)history(env,"old","missed",`2026-10-${String(2+(i%29)).padStart(2,"0")}T${String(Math.floor(i/29)%24).padStart(2,"0")}:${String(i%60).padStart(2,"0")}:00Z`,null);
  const seen=new Set<string>();let cursor:string|undefined;let pages=0;
  do {const page=await getActivity(env,{from:FROM,to:TO,limit:100,cursor});for(const event of page.events){assert.equal(seen.has(event.event_id),false);seen.add(event.event_id);}cursor=page.next_cursor??undefined;pages++;} while(cursor);
  assert.ok(pages>10);assert.equal(seen.size,1_052);
  assert.ok([...seen].some(id=>id.startsWith("history:")&&id!=="history:same-ack"));
  env.sqlite.close();
});

test("series operation appears once; stats count snoozes and occurrences honestly with legacy dismissal unknown",async()=>{
  const env=sqliteEnv();alarm(env,"daily-1","Daily", "series-1");alarm(env,"daily-2","Daily", "series-1");
  alarm(env,"daily-3","Daily", "series-1");
  env.sqlite.prepare("INSERT INTO alarm_series(series_id,revision,created_at,updated_at) VALUES('series-1',2,'2026-01-01T00:00:00Z','2026-10-07T08:00:00Z')").run();
  env.sqlite.prepare("INSERT INTO series_commands(request_id,series_id,revision,command_type,payload_json,created_at) VALUES('series-req','series-1',2,'update','{}','2026-10-07T08:00:00Z')").run();
  history(env,"daily-1","fired","2026-10-07T10:00:00Z","f",null);
  history(env,"daily-1","snoozed","2026-10-07T10:01:00Z","s1",1,"2026-10-07T10:11:00Z");
  history(env,"daily-1","snoozed","2026-10-07T10:12:00Z","s2",2,"2026-10-07T10:22:00Z");
  history(env,"daily-1","dismissed","2026-10-07T10:23:00Z","d");
  history(env,"daily-2","fired","2026-10-08T10:00:00Z","f2",null);
  history(env,"daily-2","failed","2026-10-08T10:01:00Z","bad");
  history(env,"daily-3","snoozed","2026-10-09T10:01:00Z","s3a",2,"2026-10-09T10:11:00Z");
  history(env,"daily-3","snoozed","2026-10-09T10:12:00Z","s3b",3,"2026-10-09T10:22:00Z");
  alarm(env,"immediate","Immediate");
  history(env,"immediate","fired","2026-10-10T10:00:00Z","if",null);
  history(env,"immediate","dismissed","2026-10-10T10:00:02Z","id",0);
  const activity=await getActivity(env,{from:FROM,to:TO,provenance:"accepted_mutation"});
  assert.equal(activity.events.length,1);assert.equal(activity.events[0].entity_id,"series-1");
  assert.equal((activity.events[0].before as Record<string,unknown>).revision,1);
  assert.equal(activity.events[0].linked,null);
  assert.equal(activity.events[0].metadata_source,"snapshot");
  const stats=await getStats(env,{from:FROM,to:TO});
  assert.equal(stats.metrics.observed_firings.value,3);
  assert.equal(stats.metrics.observed_snoozes.value,4);
  assert.equal(stats.metrics.observed_snoozes.known_count_gap,1);
  assert.equal(stats.metrics.snoozed_occurrences.value,2);
  assert.equal(stats.metrics.snoozed_occurrences.denominator_n,3);
  assert.equal(stats.metrics.snoozed_occurrences.fired_with_snooze_n,1);
  assert.equal(stats.metrics.observed_failed_missed.value,1);
  assert.equal(stats.metrics.mean_snoozes_per_fired.value,0);
  assert.equal(stats.metrics.mean_snoozes_per_fired.sample_n,1);
  assert.equal(stats.metrics.mean_snoozes_per_fired.denominator_n,3);
  assert.equal(stats.metrics.mean_snoozes_per_fired.unknown_n,2);
  assert.equal(stats.metrics.dismissals.immediate,1);assert.equal(stats.metrics.dismissals.snoozed,0);assert.equal(stats.metrics.dismissals.unknown,1);
  assert.equal(stats.metrics.mean_snooze_duration_ms.value,600000);
  env.sqlite.close();
});

test("stats deduplicate refire and snooze replay rows by logical occurrence and revision/count",async()=>{
  const env=sqliteEnv();alarm(env,"repeat","Repeat");
  history(env,"repeat","fired","2026-10-07T10:00:00Z","fire-first");
  // A snooze refire is another report for the same logical occurrence. Its
  // later date must not create another firing in trends or breakdowns.
  history(env,"repeat","fired","2026-10-08T10:11:00Z","fire-refire");
  history(env,"repeat","snoozed","2026-10-07T10:01:00Z","snooze-1",1);
  // A replay with another acknowledgement ID is still the same snooze step,
  // and can supply duration evidence missing from the first report.
  history(env,"repeat","snoozed","2026-10-08T10:01:00Z","snooze-1-replay",1,"2026-10-08T10:11:00Z");
  history(env,"repeat","snoozed","2026-10-09T10:12:00Z","snooze-2",2,"2026-10-09T10:32:00Z");

  const stats=await getStats(env,{from:FROM,to:TO});
  assert.equal(stats.metrics.observed_firings.value,1);
  assert.equal(Object.values(stats.metrics.by_delivery).reduce((a,b)=>a+b,0),1);
  assert.equal(Object.values(stats.metrics.by_entity_kind).reduce((a,b)=>a+b,0),1);
  assert.equal(stats.metrics.by_recurrence.one_time,1);
  assert.equal(stats.metrics.observed_snoozes.value,2);
  assert.equal(stats.metrics.mean_snooze_duration_ms.value,900000);
  assert.equal(stats.metrics.mean_snooze_duration_ms.sample_n,2);
  assert.deepEqual(stats.metrics.day_trends.map(x=>[x.date,x.firings,x.snoozes]),[
    ["2026-10-07",1,1],
    ["2026-10-09",0,1],
  ]);
  assert.equal(stats.metrics.day_trends.reduce((sum,x)=>sum+x.firings,0),stats.metrics.observed_firings.value);
  assert.equal(stats.metrics.day_trends.reduce((sum,x)=>sum+x.snoozes,0),stats.metrics.observed_snoozes.value);
  env.sqlite.close();
});

test("snooze episode metrics count the same alarm ID at separate revisions",async()=>{
  const env=sqliteEnv();alarm(env,"revised","Revised item");
  env.sqlite.prepare("UPDATE alarms SET revision=2 WHERE alarm_id='revised'").run();
  history(env,"revised","fired","2026-10-07T10:00:00Z","r1-fire",null,null,1);
  history(env,"revised","dismissed","2026-10-07T10:02:00Z","r1-dismiss",0,null,1);
  history(env,"revised","fired","2026-10-07T11:00:00Z","r2-fire",null,null,2);
  history(env,"revised","snoozed","2026-10-07T11:01:00Z","r2-snooze-1",1,"2026-10-07T11:11:00Z",2);
  history(env,"revised","snoozed","2026-10-07T11:12:00Z","r2-snooze-2",2,"2026-10-07T11:22:00Z",2);
  history(env,"revised","dismissed","2026-10-07T11:23:00Z","r2-dismiss",2,null,2);

  const stats=await getStats(env,{from:FROM,to:TO});
  assert.equal(stats.metrics.observed_firings.value,2);
  assert.equal(stats.metrics.observed_snoozes.value,2);
  assert.equal(stats.metrics.snoozed_occurrences.denominator_n,2);
  assert.equal(stats.metrics.snoozed_occurrences.fired_with_snooze_n,1);
  assert.equal(stats.metrics.mean_snoozes_per_fired.value,1);
  assert.equal(stats.metrics.mean_snoozes_per_fired.sample_n,2);
  assert.equal(stats.metrics.mean_snoozes_per_fired.denominator_n,2);
  assert.equal(stats.metrics.mean_snoozes_per_fired.unknown_n,0);
  assert.equal(stats.metrics.median_snoozes_per_fired.value,1);
  assert.equal(stats.metrics.median_snoozes_per_fired.sample_n,2);
  env.sqlite.close();
});

test("stats with no lifecycle evidence report unknown instead of fabricated zero",async()=>{
  const env=sqliteEnv();
  const stats=await getStats(env,{from:FROM,to:TO});
  assert.equal(stats.metrics.observed_firings.value,null);
  assert.equal(stats.metrics.observed_firings.coverage,"unknown");
  assert.equal(stats.metrics.observed_snoozes.value,null);
  assert.equal(stats.metrics.observed_snoozes.known_count_gap,null);
  assert.equal(stats.metrics.snoozed_occurrences.denominator_n,null);
  assert.equal(stats.metrics.observed_failed_missed.value,null);
  assert.equal(stats.metrics.dismissals,null);
  assert.deepEqual(stats.metrics.by_delivery,{});
  assert.deepEqual(stats.metrics.by_recurrence,{});
  assert.deepEqual(stats.metrics.by_entity_kind,{});
  assert.deepEqual(stats.metrics.day_trends,[]);
  assert.equal(stats.metrics.fire_to_dismiss_ms.incomplete_n,null);
  assert.equal(stats.coverage.status,"partial");
  env.sqlite.close();
});

test("accepted note edits project only the changed flag and lifecycle rows leave it unknown",async()=>{
  const env=sqliteEnv();alarm(env,"note","Notes item");
  env.sqlite.prepare(`INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at)
    VALUES('notes-req','note','edit',1,?,'2026-10-07T09:00:00Z')`).run(JSON.stringify({patch:{notes:"private note body"}}));
  history(env,"note","fired","2026-10-07T10:00:00Z","note-fire");
  const page=await getActivity(env,{from:FROM,to:TO});
  const mutation=page.events.find(x=>x.provenance==="accepted_mutation");
  const lifecycle=page.events.find(x=>x.action==="fire");
  assert.equal(mutation?.notes_changed,true);
  assert.equal(mutation?.metadata_source,"snapshot");
  assert.equal(lifecycle?.notes_changed,null);
  assert.equal(JSON.stringify(page.events).includes("private note body"),false);
  env.sqlite.close();
});

test("stale lifecycle fires do not inherit current delivery or title after an edit",async()=>{
  const env=sqliteEnv();alarm(env,"changed","Low before edit");
  history(env,"changed","fired","2026-10-07T10:00:00Z","low-fire",null,null,1);
  env.sqlite.prepare("UPDATE alarms SET revision=2,alert_policy='urgent',label='High after edit' WHERE alarm_id='changed'").run();
  const page=await getActivity(env,{from:FROM,to:TO,action:"fire"});
  assert.equal(page.events.length,1);
  assert.equal(page.events[0].alert_policy,null);
  assert.equal(page.events[0].title,null);
  assert.equal(page.events[0].metadata_source,"unknown");
  const stats=await getStats(env,{from:FROM,to:TO});
  assert.equal(stats.metrics.observed_firings.value,1);
  assert.deepEqual(stats.metrics.by_delivery,{unknown:1});
  assert.equal(stats.metrics.by_recurrence.unknown,1);
  assert.deepEqual(stats.metrics.by_entity_kind,{unknown:1});
  env.sqlite.close();
});

test("invalid range and page sizes reject instead of silently widening or truncating",async()=>{
  const env=sqliteEnv();await assert.rejects(getActivity(env,{from:"2024-01-01T00:00:00Z",to:"2026-01-02T00:00:00Z"}),/invalid_activity_range/);
  await assert.rejects(getActivity(env,{limit:101}),/invalid_activity_limit/);
  env.sqlite.close();
});
