// Scheduled on the owner's Mac. The existing private Wrangler session stays on this machine.
import {execFileSync} from "node:child_process";
import {existsSync,readFileSync} from "node:fs";
import {fileURLToPath} from "node:url";
import {CAPACITY_KEY,sampleCapacity} from "../src/capacity.ts";
const base=new URL("../",import.meta.url);
const cfg=JSON.parse(readFileSync(new URL("wrangler.jsonc",base),"utf8"));
const ns=cfg.kv_namespaces.find(x=>x.binding==="OAUTH_KV").id;
if(!/^[0-9a-f]{32}$/.test(ns))throw Error("Unexpected namespace");
try {
  const profileFile=new URL("../config/capacity-observer-profile",base);
  const profile=process.env.ALARM_WRANGLER_PROFILE ?? (existsSync(profileFile)?readFileSync(profileFile,"utf8").trim():"");
  const profileArgs=profile?["--profile",profile]:[];
  const auth=JSON.parse(execFileSync(process.execPath,[fileURLToPath(new URL("node_modules/wrangler/bin/wrangler.js",base)),...profileArgs,"auth","token","--json"],{
    cwd:fileURLToPath(base),encoding:"utf8",stdio:["ignore","pipe","pipe"],timeout:25000,env:{...process.env,WRANGLER_SEND_METRICS:"false"}}));
  const token=auth.oauth_token||auth.token||auth.api_token;
  const keyUrl="https://api.cloudflare.com/client/v4/accounts/"+cfg.account_id+"/storage/kv/namespaces/"+ns+"/values/"+encodeURIComponent(CAPACITY_KEY);
  if(!process.argv.includes("--check")){
    const latest=await fetch(keyUrl,{headers:{Authorization:"Bearer "+token},redirect:"error",signal:AbortSignal.timeout(10000)});
    if(latest.ok){
      const state=await latest.json();
      if(state.source==="cloud" && Date.now()-state.at>=0 && Date.now()-state.at<25*60_000)process.exit(0);
    } else if(latest.status!==404)throw Error("capacity_state_read_failed");
  }
  const sample=await sampleCapacity(cfg.account_id,token);
  if(!process.argv.includes("--check")){
    const url=keyUrl+"?expiration_ttl=86400";
    const response=await fetch(url,{method:"PUT",redirect:"error",signal:AbortSignal.timeout(12000),headers:{Authorization:"Bearer "+token,"Content-Type":"text/plain"},body:JSON.stringify({...sample,source:"mac"})});
    if(!response.ok || !(await response.json()).success)throw Error("capacity_publish_failed");
  }
  if(process.argv.includes("--check"))console.log(JSON.stringify(sample));
} catch(error) {
  if(error.message==="capacity_new_day")process.exit(0);
  console.error(new Date().toISOString(),/^capacity_[a-z0-9_]+$/.test(error.message)?error.message:"capacity_collector_failed");
  process.exitCode=1;
}
