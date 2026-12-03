import type { Env } from "./types.ts";
import {effectiveUrgency,type AlertPolicy} from "./delivery.ts";
import { GOOGLE_AUTHORIZED_EMAIL } from "./instance-config.ts";

const HEADERS = ["entity_type","stable_id","revision","event_type","label","scheduled_time","status","updated_at","series_id","sheet_synced_at","canonical_json"];
const DEFAULT_TAB = "Alarm Companion Raw";
const MAX_BATCH = 25;
type Fetcher = typeof fetch;
interface OutboxRow { event_id:string;entity_type:"alarm"|"series";entity_id:string;canonical_revision:number;event_type:string;attempt_count:number }
interface SheetIndex { rows:Map<string,{row:number;revision:number}>;duplicates:number }
let cachedToken: {
  sheetId: string;
  clientId: string;
  clientSecret: string;
  refreshToken: string;
  token: string;
  expiresAt: number;
} | null = null;

export function sheetConfigured(env:Env):boolean {
  return Boolean(env.GOOGLE_OAUTH_CLIENT_ID&&env.GOOGLE_OAUTH_CLIENT_SECRET&&env.GOOGLE_OAUTH_REFRESH_TOKEN&&
    GOOGLE_AUTHORIZED_EMAIL&&env.GOOGLE_AUTHORIZED_EMAIL===GOOGLE_AUTHORIZED_EMAIL&&env.GOOGLE_SHEETS_SPREADSHEET_ID);
}

export function googleIdentityAccepted(configured:string|undefined,actual:string|undefined,verified:string|boolean|undefined):boolean {
  return GOOGLE_AUTHORIZED_EMAIL !== "" && configured === GOOGLE_AUTHORIZED_EMAIL &&
    typeof actual === "string" && actual.toLowerCase() === configured && (verified === true || verified === "true");
}

async function accessToken(env:Env,fetcher:Fetcher,sheetId=env.GOOGLE_SHEETS_SPREADSHEET_ID!):Promise<string> {
  if(!sheetConfigured(env))throw new Error("sheets_not_configured");
  const email = GOOGLE_AUTHORIZED_EMAIL;
  const clientId = env.GOOGLE_OAUTH_CLIENT_ID!;
  const clientSecret = env.GOOGLE_OAUTH_CLIENT_SECRET!;
  const refreshToken = env.GOOGLE_OAUTH_REFRESH_TOKEN!;
  if (cachedToken?.sheetId === sheetId && cachedToken.clientId === clientId &&
      cachedToken.clientSecret === clientSecret && cachedToken.refreshToken === refreshToken &&
      cachedToken.expiresAt > Date.now() + 60_000) return cachedToken.token;
  const response=await fetcher("https://oauth2.googleapis.com/token",{method:"POST",headers:{"Content-Type":"application/x-www-form-urlencoded"},body:new URLSearchParams({
    grant_type:"refresh_token",client_id:clientId,client_secret:clientSecret,refresh_token:refreshToken
  })});
  if(!response.ok)throw new Error(`sheets_oauth_${response.status}`);
  const token=await response.json() as {access_token?:string;expires_in?:number};if(!token.access_token)throw new Error("sheets_oauth_missing_token");
  const tokenInfo=await fetcher(`https://oauth2.googleapis.com/tokeninfo?access_token=${encodeURIComponent(token.access_token)}`);
  if(!tokenInfo.ok)throw new Error(`google_identity_check_${tokenInfo.status}`);
  const identity=await tokenInfo.json() as {email?:string;email_verified?:string|boolean};
  if(!googleIdentityAccepted(email,identity.email,identity.email_verified))throw new Error("unauthorized_google_identity");
  const file=await fetcher(`https://www.googleapis.com/drive/v3/files/${encodeURIComponent(sheetId)}?fields=id,owners(emailAddress),capabilities(canEdit)`,{headers:{Authorization:`Bearer ${token.access_token}`}});
  if(!file.ok)throw new Error(`sheet_resource_check_${file.status}`);
  const metadata=await file.json() as {id?:string;owners?:Array<{emailAddress?:string}>;capabilities?:{canEdit?:boolean}};
  if(metadata.id!==sheetId||metadata.capabilities?.canEdit!==true||!metadata.owners?.some(owner=>owner.emailAddress?.toLowerCase()===email.toLowerCase()))throw new Error("unauthorized_sheet_resource");
  cachedToken = {sheetId, clientId, clientSecret, refreshToken, token: token.access_token, expiresAt: Date.now() + (token.expires_in ?? 3600) * 1000};
  return token.access_token;
}

async function google(env:Env,fetcher:Fetcher,url:string,init:RequestInit={}):Promise<Response> {
  const token=await accessToken(env,fetcher);
  const response=await fetcher(url,{...init,headers:{Authorization:`Bearer ${token}`,"Content-Type":"application/json",...(init.headers??{})}});
  if(!response.ok)throw new Error(`sheets_api_${response.status}:${(await response.text()).slice(0,200)}`);
  return response;
}

function title(env:Env):string{return env.GOOGLE_SHEETS_RAW_TAB?.trim()||DEFAULT_TAB;}
function range(env:Env,cells:string):string{return encodeURIComponent(`'${title(env).replace(/'/g,"''")}'!${cells}`);}
function base(env:Env):string {return `https://sheets.googleapis.com/v4/spreadsheets/${encodeURIComponent(env.GOOGLE_SHEETS_SPREADSHEET_ID!)}`;}

function sheetDateTime(env:Env,value:unknown):string {
  const date=new Date(String(value??""));if(!Number.isFinite(date.getTime()))return "";
  const parts=new Intl.DateTimeFormat("en-CA",{
    timeZone:env.GOOGLE_SHEETS_TIMEZONE?.trim()||"UTC",hourCycle:"h23",
    year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",second:"2-digit",
  }).formatToParts(date);
  const part=(type:Intl.DateTimeFormatPartTypes)=>parts.find(item=>item.type===type)?.value??"";
  return `${part("year")}-${part("month")}-${part("day")} ${part("hour")}:${part("minute")}:${part("second")}`;
}

async function ensureRawTab(env:Env,fetcher:Fetcher):Promise<void> {
  const metadata=await google(env,fetcher,`${base(env)}?fields=sheets.properties`);
  const data=await metadata.json() as {sheets?:Array<{properties?:{title?:string}}>} ;
  if(!data.sheets?.some(s=>s.properties?.title===title(env))) {
    await google(env,fetcher,`${base(env)}:batchUpdate`,{method:"POST",body:JSON.stringify({requests:[{addSheet:{properties:{title:title(env),hidden:true}}}]})});
  }
  await google(env,fetcher,`${base(env)}/values/${range(env,"A1:K1")}?valueInputOption=RAW`,{method:"PUT",body:JSON.stringify({range:`'${title(env)}'!A1:K1`,majorDimension:"ROWS",values:[HEADERS]})});
}

async function loadIndex(env:Env,fetcher:Fetcher):Promise<SheetIndex> {
  const response=await google(env,fetcher,`${base(env)}/values/${range(env,"A:K")}`);
  const values=((await response.json()) as {values?:unknown[][]}).values??[];
  const rows=new Map<string,{row:number;revision:number}>();let duplicates=0;
  for(let i=1;i<values.length;i++){
    const key=String(values[i]?.[1]??"");const revision=Number(values[i]?.[2]??0);if(!key)continue;
    if(rows.has(key)){duplicates++;continue;} rows.set(key,{row:i+1,revision:Number.isSafeInteger(revision)?revision:0});
  }
  return {rows,duplicates};
}

async function canonicalRow(env:Env,event:OutboxRow,now:string):Promise<unknown[]|null> {
  if(event.entity_type==="alarm"){
    const row=await env.ALARM_DB.prepare(`SELECT a.*,h.state AS latest_state,h.observed_at AS latest_observed_at
      FROM alarms a LEFT JOIN alarm_history h ON h.sequence=(SELECT sequence FROM alarm_history WHERE alarm_id=a.alarm_id AND revision=a.revision ORDER BY observed_at DESC,sequence DESC LIMIT 1)
      WHERE a.alarm_id=?`).bind(event.entity_id).first<Record<string,unknown>>();
    if(!row)return null;
    const status=Boolean(row.canceled)?(Boolean(row.skipped)?"SKIPPED":"CANCELED"):(row.snoozed_until?"SNOOZED":String(row.latest_state??"PENDING_SYNC").toUpperCase());
    const eventType=status==="CANCELED"?"canceled":status==="SKIPPED"?"skipped":status==="SNOOZED"?"snoozed":event.event_type;
    const policy=String(row.alert_policy??"") as AlertPolicy;
    return ["alarm",event.entity_id,Number(row.revision),eventType,row.label,sheetDateTime(env,row.fire_at),status,row.updated_at,row.series_id??"",now,JSON.stringify({...row,urgency:effectiveUrgency(policy),calendar_only:policy==="none"})];
  }
  const row=await env.ALARM_DB.prepare(`SELECT s.*,r.spec_json,r.effective_from_date FROM alarm_series s
    LEFT JOIN series_rules r ON r.series_id=s.series_id AND r.revision=(SELECT MAX(revision) FROM series_rules WHERE series_id=s.series_id)
    WHERE s.series_id=?`).bind(event.entity_id).first<Record<string,unknown>>();
  if(!row)return null;
  const spec=row.spec_json?JSON.parse(String(row.spec_json)) as Record<string,unknown>:{};
  const policy=String(spec.alert_policy??"") as AlertPolicy;
  return ["series",event.entity_id,Number(row.revision),event.event_type,spec.label??"","",Boolean(row.enabled)?"ENABLED":"DISABLED",row.updated_at,event.entity_id,now,JSON.stringify({...row,spec,urgency:effectiveUrgency(policy),calendar_only:policy==="none"})];
}

async function writeRow(env:Env,fetcher:Fetcher,index:SheetIndex,row:unknown[]):Promise<void> {
  const key=String(row[1]);const revision=Number(row[2]);const existing=index.rows.get(key);
  if(existing&&existing.revision>revision)return;
  if(existing){
    await google(env,fetcher,`${base(env)}/values/${range(env,`A${existing.row}:K${existing.row}`)}?valueInputOption=RAW`,{method:"PUT",body:JSON.stringify({majorDimension:"ROWS",values:[row]})});
    existing.revision=revision;
  } else {
    // OVERWRITE writes the next logical table row without structurally inserting a
    // sheet row, which would rewrite formulas that intentionally reference A2:K.
    await google(env,fetcher,`${base(env)}/values/${range(env,"A:K")}:append?valueInputOption=RAW&insertDataOption=OVERWRITE`,{method:"POST",body:JSON.stringify({majorDimension:"ROWS",values:[row]})});
    index.rows.set(key,{row:index.rows.size+2,revision});
  }
}

async function processSheetOutboxUnlocked(env:Env,fetcher:Fetcher,nowMs:number) {
  if(!sheetConfigured(env))return {configured:false,delivered:0,failed:0,pending:await pendingCount(env)};
  const now=new Date(nowMs).toISOString();let delivered=0,failed=0;
  await env.ALARM_DB.prepare("UPDATE sheet_sync_health SET last_attempt_at=? WHERE singleton=1").bind(now).run();
  let index:SheetIndex;
  try{await ensureRawTab(env,fetcher);index=await loadIndex(env,fetcher);}catch(error){
    const detail=message(error);await env.ALARM_DB.prepare("UPDATE sheet_sync_health SET last_error=? WHERE singleton=1").bind(detail).run();
    return {configured:true,delivered:0,failed:1,pending:await pendingCount(env),error:detail};
  }
  const events=(await env.ALARM_DB.prepare("SELECT * FROM sheet_sync_outbox WHERE delivered_at IS NULL AND next_attempt_at<=? ORDER BY created_at ASC LIMIT ?").bind(now,MAX_BATCH).all<OutboxRow>()).results;
  const newest=new Map<string,OutboxRow>();for(const event of events){const key=`${event.entity_type}:${event.entity_id}`;const old=newest.get(key);if(!old||event.canonical_revision>=old.canonical_revision)newest.set(key,event);}
  for(const event of events){
    const selected=newest.get(`${event.entity_type}:${event.entity_id}`)!;
    if(selected.event_id!==event.event_id){await markDelivered(env,event,now,"superseded");delivered++;continue;}
    try{
      const row=await canonicalRow(env,event,now);if(row)await writeRow(env,fetcher,index,row);
      await markDelivered(env,event,now,row?event.event_type:"entity_missing");delivered++;
    }catch(error){
      failed++;const delay=Math.min(3600,Math.pow(2,Math.min(event.attempt_count+1,10))*5);
      await env.ALARM_DB.prepare("UPDATE sheet_sync_outbox SET attempt_count=attempt_count+1,last_error=?,next_attempt_at=? WHERE event_id=?")
        .bind(message(error),new Date(nowMs+delay*1000).toISOString(),event.event_id).run();
    }
  }
  await env.ALARM_DB.prepare("UPDATE sheet_sync_health SET last_success_at=CASE WHEN ?=0 THEN ? ELSE last_success_at END,duplicate_row_count=?,last_error=? WHERE singleton=1")
    .bind(failed,now,index.duplicates,failed?`${failed}_delivery_failure(s)`:null).run();
  return {configured:true,delivered,failed,pending:await pendingCount(env),duplicates:index.duplicates};
}

export async function processSheetOutbox(env:Env,fetcher:Fetcher=fetch,nowMs=Date.now()) {
  if(!sheetConfigured(env))return {configured:false,delivered:0,failed:0,pending:await pendingCount(env)};
  const owner=crypto.randomUUID();const now=new Date(nowMs).toISOString();const until=new Date(nowMs+120_000).toISOString();
  let claimed=false;let leaseWaits=0;
  for(;leaseWaits<5;leaseWaits++){
    const result=await env.ALARM_DB.prepare(`UPDATE sheet_sync_health SET lease_owner=?,lease_until=?
      WHERE singleton=1 AND (lease_until IS NULL OR lease_until<=?)`).bind(owner,until,now).run();
    if(result.meta.changes){claimed=true;break;}
    await new Promise(resolve=>setTimeout(resolve,200));
  }
  if(!claimed)return {configured:true,delivered:0,failed:0,pending:await pendingCount(env),busy:true};
  try{return await processSheetOutboxUnlocked(env,fetcher,nowMs);}
  finally{await env.ALARM_DB.prepare("UPDATE sheet_sync_health SET lease_owner=NULL,lease_until=NULL WHERE singleton=1 AND lease_owner=?").bind(owner).run();}
}

async function markDelivered(env:Env,event:OutboxRow,now:string,eventType:string){
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE sheet_sync_outbox SET delivered_at=?,last_error=NULL WHERE event_id=?").bind(now,event.event_id),
    env.ALARM_DB.prepare(`INSERT INTO sheet_sync_state(entity_type,entity_id,canonical_revision,event_type,synced_at) VALUES(?,?,?,?,?)
      ON CONFLICT(entity_type,entity_id) DO UPDATE SET canonical_revision=MAX(canonical_revision,excluded.canonical_revision),event_type=CASE WHEN excluded.canonical_revision>=canonical_revision THEN excluded.event_type ELSE event_type END,synced_at=CASE WHEN excluded.canonical_revision>=canonical_revision THEN excluded.synced_at ELSE synced_at END`)
      .bind(event.entity_type,event.entity_id,event.canonical_revision,eventType,now),
  ]);
}

export async function repairSheetMirror(env:Env,fetcher:Fetcher=fetch,nowMs=Date.now()) {
  if(!sheetConfigured(env))return {configured:false,enqueued:0};
  await ensureRawTab(env,fetcher);const index=await loadIndex(env,fetcher);const now=new Date(nowMs).toISOString();let enqueued=0;
  const alarms=(await env.ALARM_DB.prepare("SELECT alarm_id AS entity_id,revision,updated_at FROM alarms ORDER BY updated_at DESC LIMIT 500").all<{entity_id:string;revision:number;updated_at:string}>()).results;
  const series=(await env.ALARM_DB.prepare("SELECT series_id AS entity_id,revision,updated_at FROM alarm_series ORDER BY updated_at DESC LIMIT 100").all<{entity_id:string;revision:number;updated_at:string}>()).results;
  for(const [entityType,items] of [["alarm",alarms],["series",series]] as const)for(const item of items){
    const sheet=index.rows.get(item.entity_id);if(sheet&&sheet.revision>=item.revision)continue;
    await env.ALARM_DB.prepare(`INSERT INTO sheet_sync_outbox(event_id,entity_type,entity_id,canonical_revision,event_type,created_at,next_attempt_at)
      VALUES(?,?,?,?, 'repair',?,?) ON CONFLICT(event_id) DO UPDATE SET delivered_at=NULL,next_attempt_at=excluded.next_attempt_at,last_error=NULL`)
      .bind(`${entityType}:${item.entity_id}:${item.revision}`,entityType,item.entity_id,item.revision,now,now).run();enqueued++;
  }
  await env.ALARM_DB.prepare("UPDATE sheet_sync_health SET last_repair_at=?,duplicate_row_count=? WHERE singleton=1").bind(now,index.duplicates).run();
  return {configured:true,enqueued,duplicates:index.duplicates};
}

export async function getSheetSyncHealth(env:Env){
  const health=await env.ALARM_DB.prepare("SELECT * FROM sheet_sync_health WHERE singleton=1").first<Record<string,unknown>>();
  const counts=await env.ALARM_DB.prepare("SELECT COUNT(*) AS pending,SUM(CASE WHEN attempt_count>0 THEN 1 ELSE 0 END) AS failed FROM sheet_sync_outbox WHERE delivered_at IS NULL").first<{pending:number;failed:number}>();
  const latest=await env.ALARM_DB.prepare("SELECT entity_type,entity_id,canonical_revision AS revision,synced_at FROM sheet_sync_state ORDER BY synced_at DESC,entity_id DESC LIMIT 1").first<{entity_type:string;entity_id:string;revision:number;synced_at:string}>();
  return {configured:sheetConfigured(env),pending:counts?.pending??0,failed:counts?.failed??0,
    latest_synced_entity:latest?`${latest.entity_type}:${latest.entity_id}`:null,latest_synced_revision:latest?.revision??null,
    latest_successful_entity_sync_at:latest?.synced_at??null,...health};
}

async function pendingCount(env:Env){return (await env.ALARM_DB.prepare("SELECT COUNT(*) AS n FROM sheet_sync_outbox WHERE delivered_at IS NULL").first<{n:number}>())?.n??0;}
function message(error:unknown){return (error instanceof Error?error.message:String(error)).slice(0,500);}

// Both the identity and ownership check apply to this separate, deployment-pinned workbook.
export async function fundingCells(env:Env, ranges:string[], updates?:unknown[][][], fetcher:Fetcher=fetch) {
  if (!env.FUNDING_SHEET_ID || !/^[A-Za-z0-9_-]+$/.test(env.FUNDING_SHEET_ID)) throw Error("funding_sheet_unconfigured");
  const sheetId=env.FUNDING_SHEET_ID;
  const read=new Set(["A2:B13","D2:E4","E15","F16:J46","L1:M12","L16:R500"]);
  const scoped=ranges.map(cells=>{
    if (updates ? !/^(M9:M11|M12|L(?:[1-9]\d{1,2}):R(?:[1-9]\d{1,2}))$/.test(cells) : !read.has(cells)) throw Error("funding_range_invalid");
    if(updates && cells.startsWith("L")){
      const [a,b]=cells.match(/\d+/g)!.map(Number);
      if(a!==b||a<17||a>500)throw Error("funding_journal_range_invalid");
    }
    return "'Autopay Monitor'!"+cells;
  });
  const params=new URLSearchParams({valueRenderOption:"UNFORMATTED_VALUE"});
  for(const r of scoped) params.append("ranges",r);
  const token=await accessToken(env,fetcher,sheetId);
  const response=await fetcher("https://sheets.googleapis.com/v4/spreadsheets/"+encodeURIComponent(sheetId)+(updates?"/values:batchUpdate":"/values:batchGet?"+params),{
    method:updates?"POST":"GET",redirect:"manual",headers:{Authorization:"Bearer "+token,"Content-Type":"application/json"},
    ...(updates?{body:JSON.stringify({valueInputOption:"RAW",data:scoped.map((range,i)=>({range,values:updates[i]}))})}:{})
  });
  if(!response.ok)throw Error("funding_sheet_http_"+response.status);
  if(updates)return [];
  const payload=await response.json() as {valueRanges?:{values?:unknown[][]}[]};
  if(payload.valueRanges?.length!==scoped.length)throw Error("funding_sheet_incomplete");
  return payload.valueRanges.map(r=>r.values??[]);
}
