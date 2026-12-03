import assert from "node:assert/strict";
import test, { beforeEach } from "node:test";
import { sqliteEnv } from "./sqlite-d1.ts";
import { mutateAlarm } from "../src/ledger.ts";
import { fundingCells, googleIdentityAccepted, processSheetOutbox, repairSheetMirror, sheetConfigured } from "../src/sheets.ts";
import { createSeries } from "../src/series.ts";
import { rescheduleAlarm } from "../src/reschedule.ts";
import { GOOGLE_AUTHORIZED_EMAIL } from "../src/instance-config.ts";

// The ledger clock and the simulated delivery windows must describe the same day.
beforeEach(t => t.mock.timers.enable({ apis: ["Date"], now: Date.parse("2026-12-01T00:00:00Z") }));

async function fixture(){
  const env=sqliteEnv();
  Object.assign(env,{GOOGLE_SHEETS_SPREADSHEET_ID:"sheet",GOOGLE_SHEETS_RAW_TAB:"Alarm Companion Raw",GOOGLE_SHEETS_TIMEZONE:"America/New_York",GOOGLE_AUTHORIZED_EMAIL,GOOGLE_OAUTH_CLIENT_ID:"client",GOOGLE_OAUTH_CLIENT_SECRET:"secret",GOOGLE_OAUTH_REFRESH_TOKEN:"refresh"});
  const rows:unknown[][]=[["entity_type","stable_id","revision","event_type","label","scheduled_time","status","updated_at","series_id","sheet_synced_at","canonical_json"]];
  let failWrites=false;let appendUsedInsertRows=false;
  const fetcher=async(input:RequestInfo|URL,init?:RequestInit)=>{
    const url=String(input);const method=init?.method??"GET";
    if(url==="https://oauth2.googleapis.com/token")return Response.json({access_token:"token",expires_in:3600});
    if(url.includes("oauth2.googleapis.com/tokeninfo"))return Response.json({email:GOOGLE_AUTHORIZED_EMAIL,email_verified:true});
    if(url.includes("www.googleapis.com/drive/v3/files/sheet"))return Response.json({id:"sheet",owners:[{emailAddress:GOOGLE_AUTHORIZED_EMAIL}],capabilities:{canEdit:true}});
    if(url.endsWith("?fields=sheets.properties"))return Response.json({sheets:[{properties:{title:"Alarm Companion Raw"}}]});
    if(failWrites&&["PUT","POST"].includes(method))return new Response("down",{status:503});
    if(method==="GET"&&url.includes("/values/"))return Response.json({values:rows});
    if(method==="PUT"&&url.includes("A1%3AK1"))return Response.json({updatedRows:1});
    if(method==="POST"&&url.includes(":append")){appendUsedInsertRows ||= url.includes("insertDataOption=INSERT_ROWS");const body=JSON.parse(String(init?.body)) as {values:unknown[][]};rows.push(body.values[0]!);return Response.json({updates:{updatedRows:1}});}
    if(method==="PUT"&&url.includes("/values/")){const body=JSON.parse(String(init?.body)) as {values:unknown[][]};const match=decodeURIComponent(url).match(/A(\d+):K\1/);if(match)rows[Number(match[1])-1]=body.values[0]!;return Response.json({updatedRows:1});}
    return Response.json({});
  };
  return {env,rows,fetcher:fetcher as typeof fetch,setFailure:(value:boolean)=>{failWrites=value},appendUsedInsertRows:()=>appendUsedInsertRows};
}

test("Sheets identity policy fails closed and has no alternate-account fallback",()=>{
  const env=sqliteEnv();
  Object.assign(env,{GOOGLE_SHEETS_SPREADSHEET_ID:"sheet",GOOGLE_AUTHORIZED_EMAIL:"unrelated@example.test",GOOGLE_OAUTH_CLIENT_ID:"client",GOOGLE_OAUTH_CLIENT_SECRET:"secret",GOOGLE_OAUTH_REFRESH_TOKEN:"refresh"});
  assert.equal(sheetConfigured(env),false);
  assert.equal(googleIdentityAccepted(GOOGLE_AUTHORIZED_EMAIL,GOOGLE_AUTHORIZED_EMAIL,true),true);
  assert.equal(googleIdentityAccepted(GOOGLE_AUTHORIZED_EMAIL,GOOGLE_AUTHORIZED_EMAIL,"true"),true);
  assert.equal(googleIdentityAccepted(GOOGLE_AUTHORIZED_EMAIL,"unrelated@example.test",true),false);
  assert.equal(googleIdentityAccepted(GOOGLE_AUTHORIZED_EMAIL,GOOGLE_AUTHORIZED_EMAIL,undefined),false);
  assert.equal(googleIdentityAccepted(GOOGLE_AUTHORIZED_EMAIL,undefined,undefined),false);
  env.sqlite.close();
});

function isolatedOAuthEnv(sheetId:string){
  const env=sqliteEnv();
  Object.assign(env,{GOOGLE_SHEETS_SPREADSHEET_ID:sheetId,GOOGLE_SHEETS_RAW_TAB:"Alarm Companion Raw",GOOGLE_SHEETS_TIMEZONE:"America/New_York",GOOGLE_AUTHORIZED_EMAIL,GOOGLE_OAUTH_CLIENT_ID:"client",GOOGLE_OAUTH_CLIENT_SECRET:"secret",GOOGLE_OAUTH_REFRESH_TOKEN:"refresh"});
  return env;
}

test("revoked Google credential fails closed before identity, Drive, or Sheets access",async()=>{
  const env=isolatedOAuthEnv("revoked-sheet");const calls:string[]=[];
  const fetcher=async(input:RequestInfo|URL)=>{calls.push(String(input));return new Response("revoked",{status:401});};
  const result=await processSheetOutbox(env,fetcher as typeof fetch,Date.parse("2026-12-01T00:00:00Z"));
  assert.equal(result.failed,1);assert.match("error" in result?String(result.error):"",/sheets_oauth_401/);
  assert.deepEqual(calls,["https://oauth2.googleapis.com/token"]);
  env.sqlite.close();
});

test("wrong Google identity is rejected without Drive discovery or Sheet access",async()=>{
  const env=isolatedOAuthEnv("wrong-identity-sheet");const calls:string[]=[];
  const fetcher=async(input:RequestInfo|URL)=>{
    const url=String(input);calls.push(url);
    if(url==="https://oauth2.googleapis.com/token")return Response.json({access_token:"wrong-account-token",expires_in:3600});
    if(url.includes("tokeninfo"))return Response.json({email:"unrelated@example.test",email_verified:true});
    throw new Error(`unexpected_request:${url}`);
  };
  const result=await processSheetOutbox(env,fetcher as typeof fetch,Date.parse("2026-12-01T00:00:00Z"));
  assert.equal(result.failed,1);assert.match("error" in result?String(result.error):"",/unauthorized_google_identity/);
  assert.equal(calls.some(url=>url.includes("googleapis.com/drive")),false);
  assert.equal(calls.some(url=>url.includes("sheets.googleapis.com")),false);
  env.sqlite.close();
});

test("unavailable pinned Sheet fails closed without name discovery or replacement",async()=>{
  const env=isolatedOAuthEnv("missing-pinned-sheet");const calls:string[]=[];
  const fetcher=async(input:RequestInfo|URL)=>{
    const url=String(input);calls.push(url);
    if(url==="https://oauth2.googleapis.com/token")return Response.json({access_token:"authorized-token",expires_in:3600});
    if(url.includes("tokeninfo"))return Response.json({email:GOOGLE_AUTHORIZED_EMAIL,email_verified:true});
    if(url.includes("/drive/v3/files/missing-pinned-sheet?"))return new Response("missing",{status:404});
    throw new Error(`unexpected_request:${url}`);
  };
  const result=await processSheetOutbox(env,fetcher as typeof fetch,Date.parse("2026-12-01T00:00:00Z"));
  assert.equal(result.failed,1);assert.match("error" in result?String(result.error):"",/sheet_resource_check_404/);
  assert.equal(calls.some(url=>url.includes("sheets.googleapis.com")),false);
  assert.equal(calls.some(url=>url.includes("/drive/v3/files?")||url.includes("name=")),false);
  env.sqlite.close();
});

test("canonical mutations enqueue durably and burst delivery upserts newest revision",async()=>{
  const f=await fixture();
  const created=await mutateAlarm(f.env,crypto.randomUUID(),null,{fire_at:"2027-01-01T12:00:00Z",display_timezone:"America/New_York",label:"First",mode:"silent"});
  await mutateAlarm(f.env,crypto.randomUUID(),created.alarm_id,{fire_at:"2027-01-02T12:00:00Z",display_timezone:"America/New_York",label:"Newest",mode:"silent"});
  assert.equal(f.env.sqlite.prepare("SELECT COUNT(*) n FROM sheet_sync_outbox WHERE delivered_at IS NULL").get()?.n,2);
  const delivered=await processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T00:00:00Z"));
  assert.equal(delivered.failed,0);assert.equal(f.rows.length,2);assert.equal(f.rows[1]?.[2],2);assert.equal(f.rows[1]?.[4],"Newest");
  assert.equal(f.appendUsedInsertRows(),false);
  await processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T00:01:00Z"));assert.equal(f.rows.length,2);
  f.env.sqlite.close();
});

test("concurrent delivery attempts are serialized and cannot append duplicate rows",async()=>{
  const f=await fixture();await mutateAlarm(f.env,crypto.randomUUID(),null,{fire_at:"2027-01-01T12:00:00Z",display_timezone:"America/New_York",label:"One row",mode:"silent"});
  const results=await Promise.all([
    processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T00:00:00Z")),
    processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T00:00:00Z")),
  ]);
  assert.equal(f.rows.length,2);assert.equal(results.reduce((sum,result)=>sum+result.delivered,0),1);
  f.env.sqlite.close();
});

test("Sheet outage cannot roll back alarm mutation and retry remains duplicate-free",async()=>{
  const f=await fixture();const made=await mutateAlarm(f.env,crypto.randomUUID(),null,{fire_at:"2027-01-01T12:00:00Z",display_timezone:"America/New_York",label:"Retry",mode:"silent"});
  f.setFailure(true);const failed=await processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T00:00:00Z"));assert.equal(failed.failed,1);
  assert.equal(f.env.sqlite.prepare("SELECT revision FROM alarms WHERE alarm_id=?").get(made.alarm_id)?.revision,1);
  f.setFailure(false);await processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T00:10:00Z"));assert.equal(f.rows.length,2);
  f.rows.splice(1,1);const repaired=await repairSheetMirror(f.env,f.fetcher,Date.parse("2026-12-01T01:00:00Z"));assert.ok(repaired.enqueued>=1);
  await processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T01:01:00Z"));assert.equal(f.rows.length,2);
  f.env.sqlite.close();
});

test("stale retries cannot overwrite a newer Sheet revision",async()=>{
  const f=await fixture();const made=await mutateAlarm(f.env,crypto.randomUUID(),null,{fire_at:"2027-01-01T12:00:00Z",display_timezone:"America/New_York",label:"Canonical",mode:"silent"});
  // A synthetic newer mirror row proves the revision guard is enforced even if
  // an old outbox delivery arrives after a more recent writer.
  f.rows.push(["alarm",made.alarm_id,99,"desired_updated","Do not replace","2027-02-01T12:00:00Z","ARMED","2026-12-01T00:00:00Z","","", "{}"]);
  await processSheetOutbox(f.env,f.fetcher,Date.parse("2026-12-01T00:01:00Z"));
  assert.equal(f.rows[1]?.[2],99);assert.equal(f.rows[1]?.[4],"Do not replace");
  f.env.sqlite.close();
});

test("recurring definitions and materialized occurrences converge by stable IDs",async()=>{
  const f=await fixture();const now=Date.parse("2026-12-01T12:00:00Z");
  const series=await createSeries(f.env,crypto.randomUUID(),{label:"Daily mirror",mode:"silent",time_local:"09:00",timezone:"America/New_York",start_date:"2026-12-02",recurrence:{kind:"daily"}},now);
  const delivered=await processSheetOutbox(f.env,f.fetcher,now+60_000);assert.equal(delivered.failed,0);
  const stableIds=f.rows.slice(1).map(row=>String(row[1]));
  assert.ok(stableIds.includes(series.series_id));
  assert.equal(new Set(stableIds).size,stableIds.length);
  assert.ok(f.rows.slice(1).some(row=>row[0]==="alarm"&&row[8]===series.series_id));
  f.env.sqlite.close();
});

test("reschedule and cancel update one existing mirror row",async()=>{
  const f=await fixture();const now=Date.parse("2026-12-01T12:00:00Z");
  const made=await mutateAlarm(f.env,crypto.randomUUID(),null,{fire_at:"2026-12-02T12:00:00Z",display_timezone:"UTC",label:"Move me",mode:"silent"});
  await processSheetOutbox(f.env,f.fetcher,now+60_000);
  await rescheduleAlarm(f.env,{request_id:crypto.randomUUID(),alarm_id:made.alarm_id,target_local_date:"2026-12-03",target_time_local:"13:00",timezone:"UTC"},now);
  await processSheetOutbox(f.env,f.fetcher,now+120_000);
  assert.equal(f.rows.length,2);assert.equal(f.rows[1]?.[2],2);assert.equal(f.rows[1]?.[5],"2026-12-03 08:00:00");
  await mutateAlarm(f.env,crypto.randomUUID(),made.alarm_id,null,true);
  await processSheetOutbox(f.env,f.fetcher,now+180_000);
  assert.equal(f.rows.length,2);assert.equal(f.rows[1]?.[2],3);assert.equal(f.rows[1]?.[3],"canceled");assert.equal(f.rows[1]?.[6],"CANCELED");
  f.env.sqlite.close();
});

test("private funding reads and writes pin the owner workbook and reject redirects in the edge runtime",async()=>{
  const env=Object.assign(isolatedOAuthEnv("alarm-mirror"),{FUNDING_SHEET_ID:"funding-test"});
  let status=200;
  const fetcher=async(input:RequestInfo|URL,init?:RequestInit)=>{
    const url=new URL(String(input));
    if(url.pathname==="/token")return Response.json({access_token:"fixture",expires_in:3600});
    if(url.pathname==="/tokeninfo")return Response.json({email:GOOGLE_AUTHORIZED_EMAIL,email_verified:true});
    if(url.pathname==="/drive/v3/files/funding-test")return Response.json({id:"funding-test",owners:[{emailAddress:GOOGLE_AUTHORIZED_EMAIL}],capabilities:{canEdit:true}});
    assert.equal(url.host,"sheets.googleapis.com");assert.equal(init?.redirect,"manual");
    if(status===302)return new Response(null,{status,headers:{Location:"https://unrelated.example/"}});
    if(init?.method==="POST"){
      const payload=JSON.parse(String(init.body));assert.equal(payload.data[0].range,"'Autopay Monitor'!M12");assert.equal(payload.valueInputOption,"RAW");
      return Response.json({});
    }
    assert.deepEqual(url.searchParams.getAll("ranges"),["'Autopay Monitor'!E15"]);
    return Response.json({valueRanges:[{values:[[123]]}]});
  };
  assert.deepEqual(await fundingCells(env,["E15"],undefined,fetcher as typeof fetch),[[[123]]]);
  await fundingCells(env,["M12"],[[["receipt"]]],fetcher as typeof fetch);
  await assert.rejects(fundingCells(env,["A2:B13"],[[["wrong scope"]]],fetcher as typeof fetch),/range_invalid/);
  status=302;await assert.rejects(fundingCells(env,["E15"],undefined,fetcher as typeof fetch),/funding_sheet_http_302/);
});
