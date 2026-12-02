import assert from "node:assert/strict";
import test from "node:test";
import { deviceRoute } from "../src/device.ts";
import { sqliteEnv } from "./sqlite-d1.ts";

const encoder=new TextEncoder();

async function signedPost(env:ReturnType<typeof sqliteEnv>,url:string,body:string,secret:Uint8Array,keyId:string){
  let binary="";for(const byte of secret)binary+=String.fromCharCode(byte);
  await env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").bind(keyId,btoa(binary),Math.floor(Date.now()/1000)).run();
  const timestamp=Math.floor(Date.now()/1000).toString();const nonce=crypto.randomUUID();const parsed=new URL(url);
  const digest=await crypto.subtle.digest("SHA-256",encoder.encode(body));
  const bodyHash=Array.from(new Uint8Array(digest),b=>b.toString(16).padStart(2,"0")).join("");
  const canonical=["alarm-auth-v1","POST",parsed.pathname+parsed.search,keyId,timestamp,nonce,bodyHash].join("\n");
  const key=await crypto.subtle.importKey("raw",Uint8Array.from(secret).buffer,{name:"HMAC",hash:"SHA-256"},false,["sign"]);
  const signature=Array.from(new Uint8Array(await crypto.subtle.sign("HMAC",key,encoder.encode(canonical))),b=>b.toString(16).padStart(2,"0")).join("");
  return new Request(url,{method:"POST",body,headers:{"Content-Type":"application/json","X-Alarm-Auth-Version":"1","X-Alarm-Key-Id":keyId,"X-Alarm-Timestamp":timestamp,"X-Alarm-Nonce":nonce,"X-Alarm-Signature":signature}});
}

test("device health accepts bounded privacy-safe calendar diagnostics",async()=>{
  const env=sqliteEnv();const secret=crypto.getRandomValues(new Uint8Array(32));const keyId=crypto.randomUUID();
  const body=JSON.stringify({version:"1",health_report_id:crypto.randomUUID(),observed_at:new Date().toISOString(),calendar_diagnostics:[{event:"RANGE_REFRESH",result:"FAILED",count:3,elapsed_ms:125,observed_at:new Date().toISOString()}]});
  const response=await deviceRoute(await signedPost(env,"https://example.test/v1/device/health",body,secret,keyId),env);
  assert.equal(response?.status,200);
  const row=await env.ALARM_DB.prepare("SELECT report_json FROM health_reports WHERE key_id=?").bind(keyId).first<{report_json:string}>();
  assert.deepEqual(JSON.parse(row!.report_json).calendar_diagnostics,JSON.parse(body).calendar_diagnostics);
  env.sqlite.close();
});

test("device health rejects free text or unbounded diagnostic payloads",async()=>{
  for(const diagnostic of [
    {event:"RANGE_REFRESH",result:"FAILED",count:3,elapsed_ms:125,observed_at:new Date().toISOString(),label:"private"},
    {event:"RANGE_REFRESH",result:"FAILED",count:10001,elapsed_ms:125,observed_at:new Date().toISOString()},
    {event:"UNKNOWN",result:"FAILED",count:3,elapsed_ms:125,observed_at:new Date().toISOString()},
  ]){
    const env=sqliteEnv();const secret=crypto.getRandomValues(new Uint8Array(32));const keyId=crypto.randomUUID();
    const body=JSON.stringify({version:"1",observed_at:new Date().toISOString(),calendar_diagnostics:[diagnostic]});
    const response=await deviceRoute(await signedPost(env,"https://example.test/v1/device/health",body,secret,keyId),env);
    assert.equal(response?.status,400);
    env.sqlite.close();
  }
});
