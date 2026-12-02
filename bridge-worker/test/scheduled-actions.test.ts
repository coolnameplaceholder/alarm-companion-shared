import assert from "node:assert/strict";
import test from "node:test";
import {deviceRoute} from "../src/device.ts";
import {ACTION_EXPIRY_MS,cancelScheduledAction,listScheduledActions,scheduleMediaPause,validateMediaPauseTime} from "../src/scheduled-actions.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

test("media pause scheduling is durable, idempotent, expiring, and cancellation advances revision",async()=>{
  const env=sqliteEnv();const request=crypto.randomUUID();const executeAt=new Date(Date.now()+30*60_000).toISOString();
  const first=await scheduleMediaPause(env,request,executeAt);const duplicate=await scheduleMediaPause(env,request,executeAt);
  assert.equal(first.duplicate,false);assert.deepEqual(duplicate,{action_id:first.action_id,revision:1,duplicate:true});
  const row=env.sqlite.prepare("SELECT * FROM scheduled_actions WHERE action_id=?").get(first.action_id) as Record<string,unknown>;
  assert.equal(row.action_type,"pause_media");assert.equal(Number(row.expires_at_epoch_ms)-Number(row.execute_at_epoch_ms),ACTION_EXPIRY_MS);assert.equal(row.canceled,0);
  const cancelRequest=crypto.randomUUID();const cancelled=await cancelScheduledAction(env,cancelRequest,first.action_id);assert.equal(cancelled.revision,2);assert.equal(cancelled.duplicate,false);
  assert.deepEqual(await cancelScheduledAction(env,cancelRequest,first.action_id),{action_id:first.action_id,revision:2,duplicate:true});
  const listed=await listScheduledActions(env,true);assert.equal(listed.length,1);assert.equal(listed[0]?.canceled,1);env.sqlite.close();
});

test("invalid, past, and unbounded sleep timers fail closed",()=>{
  assert.equal(validateMediaPauseTime("not-a-time"),"invalid_execute_at");
  assert.equal(validateMediaPauseTime(new Date(Date.now()-1000).toISOString()),"execute_at_not_future");
  assert.equal(validateMediaPauseTime(new Date(Date.now()+8*86_400_000).toISOString()),"execute_at_too_far");
});

test("scheduled action device endpoint uses existing HMAC and nonce replay protection",async()=>{
  const env=sqliteEnv();await scheduleMediaPause(env,crypto.randomUUID(),new Date(Date.now()+30*60_000).toISOString());
  const plain=await deviceRoute(new Request("https://example.test/v1/device/scheduled-actions"),env);assert.equal(plain?.status,401);
  const request=await signedGet(env,"https://example.test/v1/device/scheduled-actions");
  const accepted=await deviceRoute(request.clone() as unknown as Parameters<typeof deviceRoute>[0],env);assert.equal(accepted?.status,200);
  const payload=await accepted!.json() as {scheduled_actions:Array<{action_type:string}>};assert.equal(payload.scheduled_actions[0]?.action_type,"pause_media");
  const replay=await deviceRoute(request.clone() as unknown as Parameters<typeof deviceRoute>[0],env);assert.equal(replay?.status,401);env.sqlite.close();
});

test("signed device create uses canonical media pause action and idempotent retries",async()=>{
  const env=sqliteEnv(),url="https://example.test/v1/device/scheduled-action-create";
  const requestId=crypto.randomUUID(),executeAt=new Date(Date.now()+30*60_000).toISOString();
  const body=JSON.stringify({version:"1",request_id:requestId,execute_at:executeAt});
  assert.equal((await deviceRoute(new Request(url,{method:"POST",body}),env))?.status,401);
  const firstRequest=await signedRequest(env,url,"POST",body);
  const first=await deviceRoute(firstRequest.clone() as unknown as Parameters<typeof deviceRoute>[0],env);assert.equal(first?.status,200);
  const created=await first!.json() as {duplicate:boolean;scheduled_actions:Array<{action_id:string;action_type:string;execute_at:string}>};
  assert.equal(created.duplicate,false);assert.equal(created.scheduled_actions[0]?.action_type,"pause_media");
  assert.equal(created.scheduled_actions[0]?.execute_at,executeAt);
  assert.equal((await deviceRoute(firstRequest.clone() as unknown as Parameters<typeof deviceRoute>[0],env))?.status,401);
  const tamperedRequest=await signedRequest(env,url,"POST",body);
  assert.equal((await deviceRoute(new Request(url,{method:"POST",headers:tamperedRequest.headers,body:body.replace(executeAt,new Date(Date.now()+40*60_000).toISOString())}),env))?.status,401);
  const retry=await deviceRoute(await signedRequest(env,url,"POST",body),env);assert.equal(retry?.status,200);
  const repeated=await retry!.json() as typeof created;
  assert.equal(repeated.duplicate,true);assert.equal(repeated.scheduled_actions[0]?.action_id,created.scheduled_actions[0]?.action_id);
  assert.equal((env.sqlite.prepare("SELECT count(*) AS count FROM scheduled_actions").get() as {count:number}).count,1);
  assert.deepEqual(await scheduleMediaPause(env,requestId,new Date(Date.now()-1000).toISOString()),{action_id:created.scheduled_actions[0]?.action_id,revision:1,duplicate:true});
  const invalid=JSON.stringify({version:"1",request_id:crypto.randomUUID(),execute_at:new Date(Date.now()-1000).toISOString()});
  assert.equal((await deviceRoute(await signedRequest(env,url,"POST",invalid),env))?.status,400);
  for(const malformed of ["null","[]","{}"]){
    assert.equal((await deviceRoute(await signedRequest(env,url,"POST",malformed),env))?.status,400);
  }
  env.sqlite.close();
});

test("concurrent media pause retries retain one canonical action",async()=>{
  const env=sqliteEnv(),requestId=crypto.randomUUID(),executeAt=new Date(Date.now()+30*60_000).toISOString();
  const [first,second]=await Promise.all([
    scheduleMediaPause(env,requestId,executeAt),scheduleMediaPause(env,requestId,executeAt)
  ]);
  assert.equal(first.action_id,second.action_id);
  assert.equal([first.duplicate,second.duplicate].filter(Boolean).length,1);
  assert.equal((env.sqlite.prepare("SELECT count(*) AS count FROM scheduled_actions").get() as {count:number}).count,1);
  env.sqlite.close();
});

async function signedGet(env:ReturnType<typeof sqliteEnv>,url:string){
  return signedRequest(env,url,"GET","");
}

async function signedRequest(env:ReturnType<typeof sqliteEnv>,url:string,method:string,body:string){
  const secret=crypto.getRandomValues(new Uint8Array(32));const keyId=crypto.randomUUID();let binary="";for(const b of secret)binary+=String.fromCharCode(b);
  await env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").bind(keyId,btoa(binary),Math.floor(Date.now()/1000)).run();
  const timestamp=Math.floor(Date.now()/1000).toString(),nonce=crypto.randomUUID(),path=new URL(url).pathname;
  const digest=await crypto.subtle.digest("SHA-256",new TextEncoder().encode(body));const hash=Array.from(new Uint8Array(digest),b=>b.toString(16).padStart(2,"0")).join("");
  const canonical=["alarm-auth-v1",method,path,keyId,timestamp,nonce,hash].join("\n");const key=await crypto.subtle.importKey("raw",secret,{name:"HMAC",hash:"SHA-256"},false,["sign"]);
  const signature=Array.from(new Uint8Array(await crypto.subtle.sign("HMAC",key,new TextEncoder().encode(canonical))),b=>b.toString(16).padStart(2,"0")).join("");
  return new Request(url,{method,headers:{"X-Alarm-Auth-Version":"1","X-Alarm-Key-Id":keyId,"X-Alarm-Timestamp":timestamp,"X-Alarm-Nonce":nonce,"X-Alarm-Signature":signature},...(body?{body}:{})});
}
