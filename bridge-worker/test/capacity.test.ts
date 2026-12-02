import assert from "node:assert/strict";
import test from "node:test";
import type {Env} from "../src/types.ts";
import {assess,capacityForPhone,capacityTick,isCapacityLimit,sampleCapacity} from "../src/capacity.ts";

const at=Date.parse("2026-12-03T08:00:00Z"),minute=60000;
const counts=(reads:number,writes=100)=>({reads,writes});
const history=Array.from({length:7},()=>counts(6000,200));
test("either quota crosses the vibration, Low and High boundaries inclusively",async()=>{
  const quiet={reads:0,writes:0};
  for(const [metric,limit] of [["reads",5_000_000],["writes",100_000]] as const){
    for(const [fraction,below,crossed] of [[0.15,"ok","warning"],[0.30,"warning","low"],[0.50,"low","high"]] as const){
      for(const [used,expected] of [[fraction*limit-1,below],[fraction*limit,crossed]] as const){
        const sample=assess({...quiet,[metric]:used},quiet,quiet,history,at);
        const env={OAUTH_KV:{get:async()=>sample}} as unknown as Env;
        assert.equal((await capacityForPhone(env,at,true)).split(",")[0],expected);
        assert.equal((await capacityForPhone(env,at)).split(",")[0],["low","high"].includes(expected)?"critical":expected);
        assert.equal(sample.metric,metric);
      }
    }
  }
  const risk=assess(counts(2_000_000,30_000),counts(0,30_000),counts(0,0),history,at);
  assert.equal(risk.urgency,"high");assert.equal(risk.metric,"writes");
});
test("forecast still flags a sustained surge or an extreme burst before the fixed thresholds",()=>{
  assert.equal(assess(counts(650_000),counts(250_000),counts(245_000),history,at).level,"warning");
  assert.equal(assess(counts(1_100_000),counts(1_000_000),counts(100),history,at).level,"critical");
  assert.equal(assess(counts(650_000),counts(220_000),counts(1000),history,at).level,"ok");
  assert.equal(assess(counts(650_000),counts(220_000),counts(230_000),history,Date.parse("2026-12-03T23:50:00Z")).level,"ok");
});
test("a stale or prior-day sample cannot replay a quota alarm",async()=>{
  const s=assess(counts(4_750_000),counts(50_000),counts(50_000),history,at);
  const env={OAUTH_KV:{get:async()=>s}} as unknown as Env;
  assert.match(await capacityForPhone(env,at+minute),/^critical,2026-12-03,reads,95,/);
  assert.equal(await capacityForPhone(env,at+50*minute),"stale");
  const end=Date.parse("2026-12-03T23:58:00Z");
  const rollover={OAUTH_KV:{get:async()=>({...s,at:end})}} as unknown as Env;
  assert.equal(await capacityForPhone(rollover,end+4*minute),"rollover");
});
test("only official quota errors map to the emergency path",()=>{
  assert.equal(isCapacityLimit(new Error("D1_ERROR",{cause:new Error("Your account has exceeded D1's free tier daily row write limit.")})),true);
  assert.equal(isCapacityLimit(new Error("SQLITE_BUSY")),false);
});
test("collector rejects unavailable analytics without publishing zero usage",async()=>{
  const fail=async()=>Response.json({errors:[{message:"temporarily unavailable"}]});
  await assert.rejects(sampleCapacity("a".repeat(32),"fixture",at,fail),/unavailable/);
});
test("wake hints deduplicate the old 30% crossing and send a new wake at 50%",async()=>{
  const kv=new Map<string,unknown>();
  kv.set("capacity-monitor:v1:wake:2026-12-03:critical","1");
  kv.set("capacity-monitor:v1:latest",assess(counts(1_500_000),counts(100),counts(100),history,at));
  let puts=0;
  const env={OAUTH_KV:{get:async(k:string)=>kv.get(k),put:async(k:string,v:string)=>{kv.set(k,v);puts++}}} as unknown as Env;
  await capacityTick(env,at);assert.equal(puts,0);
  kv.set("capacity-monitor:v1:latest",assess(counts(2_500_000),counts(100),counts(100),history,at));
  await capacityTick(env,at);await capacityTick(env,at+minute);
  assert.equal(puts,1);assert.equal(kv.has("capacity-monitor:v1:wake:2026-12-03:high"),true);
});
