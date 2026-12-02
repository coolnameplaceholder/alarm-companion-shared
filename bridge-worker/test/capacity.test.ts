import assert from "node:assert/strict";
import test from "node:test";
import type {Env} from "../src/types.ts";
import {assess,capacityForPhone,capacityTick,isCapacityLimit,sampleCapacity} from "../src/capacity.ts";

const at=Date.parse("2026-12-03T08:00:00Z"),minute=60000;
const counts=(reads:number,writes=100)=>({reads,writes});
const history=Array.from({length:7},()=>counts(6000,200));
test("either daily quota vibrates at 15 percent and escalates at 30 percent, inclusively",()=>{
  const quiet = {reads:0,writes:0};
  for (const [metric, warning, critical] of [["reads",750_000,1_500_000],["writes",15_000,30_000]] as const) {
    for (const [used, level] of [[warning-1,"ok"],[warning,"warning"],[critical-1,"warning"],[critical,"critical"]] as const) {
      const result = assess({...quiet,[metric]:used},quiet,quiet,history,at);
      assert.equal(result.level,level,metric+" "+used);
      assert.equal(result.metric,metric);
    }
  }
  const mixed=assess(counts(1_100_000,30_000),quiet,quiet,history,at);
  assert.equal(mixed.level,"critical");
  assert.equal(mixed.metric,"writes");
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
test("wake hints are idempotent on repeat checks",async()=>{
  const kv=new Map<string,unknown>();
  kv.set("capacity-monitor:v1:latest",assess(counts(3_900_000),counts(100),counts(100),history,at));
  let puts=0;
  const env={OAUTH_KV:{get:async(k:string)=>kv.get(k),put:async(k:string,v:string)=>{kv.set(k,v);puts++}}} as unknown as Env;
  await capacityTick(env,at);await capacityTick(env,at+minute);
  assert.equal(puts,1);
});
