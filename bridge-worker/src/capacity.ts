import type { Env } from "./types.ts";
import { sendWakeHints } from "./fcm.ts";

export const CAPACITY_KEY = "capacity-monitor:v1:latest";
const MINUTE = 60_000;
const limits = { reads: 5_000_000, writes: 100_000 };
type Metric = keyof typeof limits;
type Counts = Record<Metric,number>;
export type Sample = {day:string; at:number; level:"ok"|"warning"|"critical"; metric:Metric; percent:number; minutesLeft:number|null; urgency?:"low"|"high"};

function deliveryLevel(sample: Sample) {
  if (sample.level !== "critical") return sample.level;
  // Earlier collectors encoded both a 30% crossing and an imminent lockout as critical.
  return sample.urgency ?? (sample.percent >= 50 || sample.percent < 30 ||
    (sample.minutesLeft !== null && sample.minutesLeft <= 60) ? "high" : "low");
}
export function assess(today:Counts,recent:Counts,previous:Counts,history:Counts[],at:number):Sample {
  const day=new Date(at).toISOString().slice(0,10);
  const toReset=(Date.parse(day+"T00:00:00Z")+86400000-at)/MINUTE;
  const candidates=(Object.keys(limits) as Metric[]).map(metric=>{
    const limit=limits[metric], used=today[metric];
    const normal=history.map(x=>x[metric]).sort((a,b)=>a-b);
    const sustained=Math.min(recent[metric],previous[metric]);
    const burst=recent[metric]>=0.10*limit;
    const rate=(burst?recent[metric]:sustained)/15;
    const left=rate>0?Math.max(0,(limit-used)/rate):Infinity;
    const trend=left<toReset && (burst || (normal.length>=3 && sustained>=Math.max(0.01*limit,2*(normal[Math.floor(normal.length/2)]??0))));
    const high = used >= 0.50 * limit || (trend && left <= 60);
    const critical = high || used >= 0.30 * limit;
    const warning = used >= 0.15 * limit || (trend && left <= 360);
    const level = critical ? "critical" : warning ? "warning" : "ok";
    const urgency = high ? "high" : critical ? "low" : undefined;
    return {day,at,level,urgency,metric,percent:Math.floor(100*used/limit),minutesLeft:Number.isFinite(left)?Math.ceil(left):null} satisfies Sample;
  });
  const rank={ok:0,warning:1,low:2,high:3};
  return candidates.sort((a,b)=>rank[deliveryLevel(b)]-rank[deliveryLevel(a)]||b.percent-a.percent)[0]!;
}

// Account-wide control-plane analytics. These calls do not query D1.
export async function sampleCapacity(account:string,token:string,now=Date.now(),requester:typeof fetch=fetch):Promise<Sample>{
  if(!/^[0-9a-f]{32}$/.test(account)||!token)throw Error("capacity_credentials_missing");
  const at=Math.floor((now-5*MINUTE)/MINUTE)*MINUTE,day=Math.floor(now/86400000)*86400000;
  if(at<=day)throw Error("capacity_new_day");
  const bins:Record<string,[number,number]>={today:[day,at],recent:[Math.max(day,at-15*MINUTE),at],previous:[Math.max(day,at-30*MINUTE),Math.max(day,at-15*MINUTE)]};
  for(let i=1;i<=7;i++)bins["h"+i]=[at-i*86400000-15*MINUTE,at-i*86400000];
  const fields=Object.entries(bins).map(([key,[a,b]])=>key+':d1AnalyticsAdaptiveGroups(limit:1,filter:{datetime_geq:"'+new Date(a).toISOString()+'",datetime_lt:"'+new Date(b).toISOString()+'"}){sum{rowsRead rowsWritten}}').join(" ");
  const response=await requester("https://api.cloudflare.com/client/v4/graphql",{method:"POST",redirect:"error",signal:AbortSignal.timeout(15000),headers:{Authorization:"Bearer "+token,"Content-Type":"application/json"},body:JSON.stringify({query:'query($a:string!){viewer{accounts(filter:{accountTag:$a}){'+fields+'}}}',variables:{a:account}})});
  if(!response.ok)throw Error("capacity_analytics_http_"+response.status);
  const data=await response.json() as {errors?:unknown[];data?:{viewer:{accounts:Record<string,{sum:{rowsRead:number;rowsWritten:number}}[]>[]}}};
  const rows=data.data?.viewer.accounts[0];if(!rows||data.errors?.length)throw Error("capacity_analytics_unavailable");
  function counts(key:string):Counts {
    const group=rows![key];if(!Array.isArray(group)||group.length>1)throw Error("capacity_bad_metrics");
    if(!group.length)return {reads:0,writes:0};
    const s=group[0]?.sum;
    if(!s||![s.rowsRead,s.rowsWritten].every(x=>Number.isSafeInteger(x)&&x>=0))throw Error("capacity_bad_metrics");
    return {reads:s.rowsRead,writes:s.rowsWritten};
  }
  return assess(counts("today"),counts("recent"),counts("previous"),Array.from({length:7},(_,i)=>counts("h"+(i+1))),at);
}
export function isCapacityLimit(error:unknown):boolean {
  for(let depth=0;error instanceof Error && depth<4;depth++,error=error.cause){
    if(/exceeded D1's free tier daily row (?:read|write) limit/i.test(error.message))return true;
  }
  return false;
}
export async function capacityForPhone(env:Env,now=Date.now(),tiered=false):Promise<string>{
  const s=await env.OAUTH_KV.get<Sample>(CAPACITY_KEY,"json");
  if(s && s.at<=now && now-s.at<20*MINUTE && s.day!==new Date(now).toISOString().slice(0,10) && now%86400000<15*MINUTE)return "rollover";
  if(!s||!Number.isFinite(s.at)||s.at>now||now-s.at>45*MINUTE||s.day!==new Date(now).toISOString().slice(0,10)||!["ok","warning","critical"].includes(s.level))return "stale";
  return [tiered ? deliveryLevel(s) : s.level,s.day,s.metric,s.percent,s.minutesLeft??"-",s.at].join(",");
}
export async function capacityTick(env:Env,now:number){
  if (env.CAPACITY_ANALYTICS_TOKEN && env.CAPACITY_ACCOUNT_ID && Math.floor(now/MINUTE)%10===0 && now%86400000>=6*MINUTE) {
    try {
      const sample=await sampleCapacity(env.CAPACITY_ACCOUNT_ID,env.CAPACITY_ANALYTICS_TOKEN,now);
      await env.OAUTH_KV.put(CAPACITY_KEY,JSON.stringify({...sample,source:"cloud"}),{expirationTtl:86400});
    } catch {
      // Keep the last verifiable sample. The Mac can take over when it ages out.
      console.warn("capacity_cloud_sample_unavailable");
    }
  }
  const [level,day]=(await capacityForPhone(env,now,true)).split(",");
  if(level!=="warning"&&level!=="low"&&level!=="high")return;
  // Reuse the previously issued 30% wake when upgrading in the middle of a quota day.
  const key="capacity-monitor:v1:wake:"+day+":"+(level==="low"?"critical":level);
  if(await env.OAUTH_KV.get(key))return;
  try { await sendWakeHints(env); } catch(error) { if(!isCapacityLimit(error))throw error; return; }
  await env.OAUTH_KV.put(key,"1",{expirationTtl:86400});
}
