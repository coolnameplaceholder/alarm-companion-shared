import type {Env} from "./types.ts";
import {fundingCells} from "./sheets.ts";
import {mutateAlarm} from "./ledger.ts";
import {sendWakeHints} from "./fcm.ts";

const zone="America/New_York", minute=60_000, day=86400000;
const eastern=new Intl.DateTimeFormat("en-US",{timeZone:zone,year:"numeric",month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",hourCycle:"h23"});
const ranges=["A2:B13","D2:E4","E15","F16:J46","L1:M12","L16:R500"];
const header=["Date NY","Kind","Risk episode","Request ID","Alarm ID","Delivery result","Last checked"];
const suffix="-7f4d-47d4-a826-41a90e010001";
const iso=(time:number)=>new Date(time).toISOString();
function local(time:number){
  const p=Object.fromEntries(eastern.formatToParts(time).map(({type,value})=>[type,value]));
  return p.year+"-"+p.month+"-"+p.day+" "+p.hour+":"+p.minute;
}
async function stage<T>(name:string,fn:()=>Promise<T>){
  try{return await fn();}catch(e){
    const error=e instanceof Error?e:new Error();
    const safe=/^(funding_|sheets_|sheet_resource_check_|google_identity_check_|unauthorized_)[a-z0-9_]+$/.test(error.message)?error.message:
      /invalid time value/i.test(error.message)?"invalid_time":/illegal invocation/i.test(error.message)?"illegal_invocation":
      /subrequest/i.test(error.message)?"subrequest_limit":/D1_ERROR/i.test(error.message)?"database_error":
      /network|connection|fetch failed/i.test(error.message)?"network_error":error.name.replace(/[^a-zA-Z]/g,"").toLowerCase();
    // Only code coordinates are retained. Never include cell values or upstream response text.
    const coordinates=error.stack?.match(/:(\d+):(\d+)\)?(?:\n|$)/);
    throw Error("funding_"+name+"_"+safe+(coordinates?"_"+coordinates[1]+"_"+coordinates[2]:""));
  }
}
const requestFor=(date:string)=>date.replaceAll("-","")+suffix;
type Grid=unknown[][];
type State={key:string;since:string};
type Receipt={row:number;values:unknown[]};
type Clock=()=>number;
type Access={read:()=>Promise<Grid[]>;write:(ranges:string[],grids:Grid[])=>Promise<unknown>;wake:()=>Promise<void>};
function sheetDay(value:unknown){
  if(typeof value==="number"&&value>36525&&value<73050)return iso((Math.floor(value)-25569)*day).slice(0,10);
  return typeof value==="string"&&/^20\d\d-\d\d-\d\d$/.test(value)?value:"";
}
function isoSnapshot(value:unknown){
  return typeof value==="string"&&/^20\d\d-\d\d-\d\dT.*(?:Z|[+-]\d\d:\d\d)$/.test(value)&&Number.isFinite(Date.parse(value))?iso(Date.parse(value)):"";
}
function sendWindow(at:number,date:string){
  const ny=local(at);
  return ny.slice(0,10)===date && ny.slice(-5)>="10:00" && ny.slice(-5)<="10:18";
}
function commissioning(env:Env,at:number){
  const until=Date.parse(env.FUNDING_COMMISSION_UNTIL??"");
  return at<=until && until-at<3600000;
}
export function fundingTickDue(env:Env,at:number){
  if(!env.FUNDING_SHEET_ID||!/^\d+$/.test(env.FUNDING_MONITOR_GID??""))return false;
  const time=local(at).slice(-5);
  return ["10:00","10:05","10:10","10:15","10:18","10:25"].includes(time) ||
    commissioning(env,at);
}
function controls(rows:Grid){return Object.fromEntries(rows.map(row=>[String(row[0]),row[1]]));}
function checkLabels(rows:Grid,expected:string[]){
  if(expected.some((label,i)=>rows[i]?.[0]!==label))throw Error("funding_schema_mismatch");
}
function journalRows(rows:Grid){
  if(header.some((v,i)=>rows[0]?.[i]!==v))throw Error("funding_journal_schema");
  const seen=new Set<string>(),entries:Receipt[]=[];
  for(let i=1;i<rows.length;i++){
    const values=rows[i]; if(!values?.some(v=>v!==null&&v!==undefined&&v!==""))continue;
    const date=sheetDay(values[0]);
    if(i>484||!date||values[3]!==requestFor(date)||seen.has(date))throw Error("funding_journal_integrity");
    seen.add(date);entries.push({row:16+i,values:[date,...values.slice(1)]});
  }
  return entries;
}
function previousState(value:unknown):State {
  if(!value)return {key:"",since:""};
  const s=JSON.parse(String(value)) as State;
  if(typeof s.key!=="string"||typeof s.since!=="string")throw Error("funding_state_invalid");
  return s;
}
async function digest(value:string){
  const bytes=await crypto.subtle.digest("SHA-256",new TextEncoder().encode(value));
  return [...new Uint8Array(bytes)].map(n=>n.toString(16).padStart(2,"0")).join("");
}

export async function evaluateFunding(data:Grid[],at:number){
  const [forecast,bank,scheduleDate,bills,control,journal]=data;
  checkLabels(forecast,["Delivery","Forecast result","Evaluated at","Bank data updated","Available checking","Payments and estimates","Projected remaining","Warning threshold","Scheduled through","Fresh business-day reads","Balance status","Payment coverage"]);
  checkLabels(bank,["Last verified available","Last bank snapshot","Alarm business day"]);
  checkLabels(control,["Alarm delivery controls","Readiness status","Test alarm ID","Test request ID","Last readiness check","Phone proof","Delivery pause","Sender mode","Sender checked (UTC)","Sender result","Risk episode state","Shadow comparison"]);
  if(["Scheduled bill / estimated withdrawal","Date","USD","Basis","Evidence"].some((v,i)=>bills[0]?.[i]!==v))throw Error("funding_schedule_schema");
  const c=controls(control), date=local(at).slice(0,10), prior=previousState(c["Risk episode state"]);
  const entries=journalRows(journal), today=entries.find(e=>e.values[0]===date);
  const result={date,entries,today,state:prior,episode:"",kind:String(forecast[1][1]),action:"HOLD",reason:""};
  function stop(reason:string){return {...result,reason};}
  if(c["Delivery pause"]!=="AUTO")return stop("PAUSED");
  if(c["Readiness status"]!=="READY"||!c["Phone proof"])return stop("READINESS_REQUIRED");
  if(sheetDay(forecast[2][1])!==date||sheetDay(scheduleDate[0]?.[0])!==date)return stop("FORECAST_NOT_CURRENT");
  if(bank[2][1]!==true||[0,6].includes(new Date(date+"T12:00:00Z").getUTCDay()))return stop("NON_BUSINESS_DAY");
  if(today)return stop("ALREADY_JOURNALED");
  if(!["BELOW_CUSHION","CHECK_BALANCE"].includes(result.kind)){
    if(["NO_SOURCED_PAYMENTS","ABOVE_CUSHION_FOR_LISTED_PAYMENTS"].includes(result.kind))result.state={key:"",since:""};
    return stop(["NO_SOURCED_PAYMENTS","ABOVE_CUSHION_FOR_LISTED_PAYMENTS","CHECK_PAYMENT_EVIDENCE"].includes(result.kind)?"NO_WARNING":"FORECAST_UNRECOGNIZED");
  }
  const through=sheetDay(forecast[8][1]);
  // Provider errors can leave an empty horizon after the dated schedule has been refreshed.
  const listed=bills.slice(1).filter(r=>r[0] && sheetDay(r[1])>=date && (!through||sheetDay(r[1])<=through) &&
    typeof r[2]==="number"&&r[2]>0 && r[4]);
  const verified=listed.filter(r=>String(r[3]).startsWith("Autopay,"));
  if(!verified.length)return stop("NO_IMMINENT_SOURCED_PAYMENT");
  if(result.kind==="BELOW_CUSHION"){
    const observed=Date.parse(isoSnapshot(forecast[3][1]));
    if(!through||typeof forecast[4][1]!=="number"||typeof forecast[6][1]!=="number"||typeof forecast[7][1]!=="number"||
        forecast[6][1]>=forecast[7][1]||forecast[10][1]!=="Fresh provider snapshot"||
        !Number.isFinite(observed)||observed>at||at-observed>day) result.kind="CHECK_BALANCE";
  }
  const key=await digest(JSON.stringify([...new Set(listed.map(r=>JSON.stringify([String(r[0]),sheetDay(r[1])])))].sort()));
  result.state=key===prior.key?prior:{key,since:date};
  const lastFresh=isoSnapshot(bank[1][1])||"none";
  result.episode=JSON.stringify([key,result.state.since,lastFresh]);
  const active=entries.filter(e=>e.values[5]!=="EXPIRED_UNSENT");
  let count=0;
  for(const entry of active){
    const episode=JSON.parse(String(entry.values[2]));
    if(!Array.isArray(episode)||episode.length!==3)throw Error("funding_journal_episode");
    if(episode[0]===key&&episode[1]===result.state.since)count++;
    if(result.kind==="CHECK_BALANCE"&&entry.values[1]==="CHECK_BALANCE"&&episode[2]===lastFresh)return stop("BALANCE_OUTAGE_ALREADY_WARNED");
  }
  if(count>=2)return stop("EPISODE_LIMIT");
  return {...result,action:"WARN",reason:result.kind};
}

async function phoneReady(env:Env,now:number){
  const records=await env.ALARM_DB.prepare("SELECT h.observed_at,h.report_json FROM devices d LEFT JOIN health_reports h ON h.key_id=d.key_id WHERE d.revoked_at IS NULL LIMIT 2").all<{observed_at:string;report_json:string}>();
  if(records.results.length!==1)return false;
  const r=records.results[0],observed=Date.parse(r.observed_at);
  if(!Number.isFinite(observed)||observed>now||now-observed>15*minute)return false;
  const health=JSON.parse(r.report_json);
  return health.exact_alarm_capable===true&&health.notifications_enabled===true;
}
async function evidence(env:Env,request:string){
  const command=await env.ALARM_DB.prepare("SELECT alarm_id,revision FROM alarm_commands WHERE request_id=? AND command_type='schedule'").bind(request).first<{alarm_id:string;revision:number}>();
  if(!command)return null;
  const history=await env.ALARM_DB.prepare("SELECT DISTINCT state FROM alarm_history WHERE alarm_id=? AND revision=? AND acknowledgement_id IS NOT NULL").bind(command.alarm_id,command.revision).all<{state:string}>();
  const states=new Set(history.results.map(r=>r.state));
  const status=states.has("fired")&&states.has("vibration_started")?"PHONE_CONFIRMED":states.has("failed")?"PHONE_FAILED":"PENDING_PHONE";
  return {id:command.alarm_id,status};
}
function journalRange(row:number){return "L"+row+":R"+row;}
export async function runFundingTick(env:Env,scheduled:number,clock:Clock=Date.now,io:Access={
  read:()=>fundingCells(env,ranges),write:(r,v)=>fundingCells(env,r,v),wake:()=>sendWakeHints(env)
}){
  const data=await stage("read",io.read),c=controls(data[4]);
  const shadow=c["Sender mode"]==="SHADOW",now=clock(),date=local(now).slice(0,10);
  if(!shadow&&c["Sender mode"]!=="LIVE")return;
  const scheduledMorning=local(scheduled).slice(-5).startsWith("10:")&&local(scheduled).slice(0,10)===date;
  if(!scheduledMorning&&!(shadow&&commissioning(env,now)))return;
  // Commissioning replays today's morning forecast without permission to create an alarm.
  const decisionTime=shadow&&!scheduledMorning?now-(Number(local(now).slice(-5,-3))*60+Number(local(now).slice(-2))-600)*minute:now;
  const d=await stage("forecast",()=>evaluateFunding(data,decisionTime));
  if(shadow){
    if(!c["Shadow comparison"]){
      const proof=await stage("trial",()=>evidence(env,String(c["Test request ID"])));
      const verified=proof?.id===c["Test alarm ID"]&&proof?.status==="PHONE_CONFIRMED";
      await stage("receipt",()=>io.write(["M12"],[[[date+" 10:00 NY replay: "+d.action+" "+d.reason+"; readiness phone proof "+(verified?"confirmed":"unverified")]]]));
    }
    return;
  }
  const checked=()=>iso(clock());
  const save=(result:string)=>io.write(["M9:M11"],[[[checked()],[result],[JSON.stringify(d.state)]]]);
  let today=d.today;
  for(const entry of d.entries){
    const [entryDate,,,request,id,status]=entry.values;
    if(["PHONE_CONFIRMED","EXPIRED_UNSENT"].includes(String(status)))continue;
    // Accept late evidence for a week, then retain the last explicit result for review.
    if(status!=="RESERVED"&&String(entryDate)<iso(now-7*day).slice(0,10))continue;
    const proof=await evidence(env,String(request));
    if(id&&proof?.id!==id)throw Error("funding_receipt_mismatch");
    const inWindow=sendWindow(clock(),date);
    let delivery=proof?.status;
    if(delivery==="PENDING_PHONE"&&(!inWindow||entryDate!==date))delivery="PHONE_UNCONFIRMED";
    if(!proof&&(!inWindow||entryDate!==date))delivery="EXPIRED_UNSENT";
    if(proof && status==="RESERVED" && proof.status==="PENDING_PHONE" && entryDate===date && inWindow)await io.wake();
    if(delivery && (status!==delivery||(proof && id!==proof.id))){
      entry.values=[...entry.values.slice(0,4),proof?.id??"",delivery,checked()];
      await io.write([journalRange(entry.row)],[[entry.values]]);
    }
  }
  if(today&&today.values[5]!=="RESERVED"){await save(String(today.values[5]));return;}
  // A reservation can be resumed only after rechecking the current forecast and pause.
  const decision=today?await evaluateFunding(data.map((g,i)=>i===5?g.map((r,j)=>j===today!.row-16?[]:r):g),clock()):d;
  if(decision.action!=="WARN"){await save(decision.reason);return;}
  if(!sendWindow(clock(),date)){await save(c["Sender result"]==="PHONE_NOT_READY"?"PHONE_UNAVAILABLE_WINDOW_CLOSED":"WINDOW_CLOSED_UNSENT");return;}
  if(!await phoneReady(env,clock())){
    await save("PHONE_NOT_READY");
    if(local(scheduled).endsWith("10:00"))await io.wake();
    return;
  }
  if(!today){
    const occupied=new Set(d.entries.map(e=>e.row));
    let row=17;while(occupied.has(row))row++;
    if(row>500){await save("JOURNAL_FULL");return;}
    today={row,values:[date,d.kind,d.episode,requestFor(date),"","RESERVED",checked()]};
    await io.write([journalRange(row),"M9:M11"],[[today.values],[[checked()],["RESERVED"],[JSON.stringify(d.state)]]]);
  }else if(today.values[1]!==decision.kind||today.values[2]!==decision.episode){
    await save("RESERVATION_CHANGED");return;
  }
  const at=clock();
  if(!sendWindow(at,date))return;
  const request=String(today.values[3]);
  const alarm=await mutateAlarm(env,request,null,{fire_at:iso(at+2*minute),label:"Check autopay funding",display_timezone:zone,entity_kind:"reminder",alert_policy:"vibrate",
    notes:"https://docs.google.com/spreadsheets/d/"+env.FUNDING_SHEET_ID+"/edit#gid="+env.FUNDING_MONITOR_GID});
  // An interrupted response is reconciled through the same unique command on the next tick.
  await io.wake();
  await io.write([journalRange(today.row),"M9:M11"],[[[...today.values.slice(0,4),alarm.alarm_id,"PENDING_PHONE",checked()]],[[checked()],["PENDING_PHONE"],[JSON.stringify(decision.state)]]]);
}
