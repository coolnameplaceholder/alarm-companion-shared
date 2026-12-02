import test from "node:test";
import assert from "node:assert/strict";
import {Client} from "@modelcontextprotocol/sdk/client/index.js";
import {InMemoryTransport} from "@modelcontextprotocol/sdk/inMemory.js";
import {createServer} from "../src/mcp.ts";
import {createConditional,ingestConditionalReports} from "../src/conditional.ts";
import {mutateAlarm} from "../src/ledger.ts";
import {READ_SCOPE,WRITE_SCOPE} from "../src/constants.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

async function connected(scopes:string[],env:ReturnType<typeof sqliteEnv>){
 const server=createServer(env,{scopes:new Set(scopes)});
 const client=new Client({name:"bounded-mcp-test",version:"1.0.0"},{capabilities:{}});
 const [a,b]=InMemoryTransport.createLinkedPair();
 await Promise.all([server.connect(b),client.connect(a)]);
 return {client,close:async()=>{await client.close();await server.close();}};
}
async function deniedOrInvalid(call:()=>Promise<unknown>){
 try{const value=await call() as {isError?:boolean};assert.equal(value.isError,true);}
 catch(error){assert.ok(error instanceof Error);}
}

test("MCP plan diagnostics use the existing alarm read scope",async()=>{
 const env=sqliteEnv(),deviceId=crypto.randomUUID(),at=Date.now(),observed_at=new Date(at).toISOString();
 env.sqlite.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").run(deviceId,"",Math.floor(at/1000));
 const plan=await createConditional(env,crypto.randomUUID(),{schema:"conditional_plan.v1",label:"Synthetic context",timezone:"UTC",
  stages:[{stage_id:"walk",condition:{kind:"sustained_activity",activity:"WALKING"},windows:{kind:"always"}}]},deviceId);
 const base={plan_id:plan.plan_id,grant_id:plan.grant_id,definition_hash:plan.definition_hash,observed_at,revision:1};
 const trace={schema:1,revision:1,dropped:0,started_at:at,updated_at:at,summary:{provider_state:"pending"},records:[]};
 await ingestConditionalReports(env,deviceId,{version:"1",events:[
  {...base,device_sequence:1,kind:"applied",payload:{canceled:false,mode:"dry_run"}},
  {...base,device_sequence:2,kind:"diagnostic",payload:trace},
 ]});
 const reader=await connected([READ_SCOPE],env),writer=await connected([WRITE_SCOPE],env);
 try{
  const args={name:"get_conditional_reminder",arguments:{plan_id:plan.plan_id}};
  const denied=await writer.client.callTool(args);
  assert.equal(denied.structuredContent?.error,"insufficient_scope");
  const read=await reader.client.callTool(args);
  assert.notEqual(read.isError,true);
  const result=read.structuredContent?.location_diagnostics as {current_revision:boolean;summary:unknown};
  assert.equal(result.current_revision,true);
  assert.deepEqual(result.summary,trace.summary);
 }finally{await reader.close();await writer.close();env.sqlite.close();}
});

test("MCP read scope cannot mutate details or context; write scope can and rejects medium urgency",async()=>{
 const env=sqliteEnv(),fire=new Date(Date.now()+86_400_000).toISOString();
 const alarm=await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:fire,display_timezone:"UTC",label:"Original",mode:"vibrate",notes:" body "});
 const reader=await connected([READ_SCOPE],env);
 try{
   const activity=await reader.client.callTool({name:"get_activity",arguments:{limit:1}});
   assert.notEqual(activity.isError,true);
   await deniedOrInvalid(()=>reader.client.callTool({name:"patch_item_details",arguments:{request_id:crypto.randomUUID(),alarm_id:alarm.alarm_id,expected_revision:1,notes:"read attack"}}));
   await deniedOrInvalid(()=>reader.client.callTool({name:"create_conditional_reminder",arguments:{request_id:crypto.randomUUID(),definition:{}}}));
   await deniedOrInvalid(()=>reader.client.callTool({name:"configure_place",arguments:{request_id:crypto.randomUUID(),place:{}}}));
   assert.equal((env.sqlite.prepare("SELECT notes FROM alarms WHERE alarm_id=?").get(alarm.alarm_id) as {notes:string}).notes," body ");
 }finally{await reader.close();}
 const deviceId=crypto.randomUUID();env.sqlite.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").run(deviceId,btoa("x".repeat(32)),Math.floor(Date.now()/1000));
 const writer=await connected([WRITE_SCOPE],env);
 try{
   const patched=await writer.client.callTool({name:"patch_item_details",arguments:{request_id:crypto.randomUUID(),alarm_id:alarm.alarm_id,expected_revision:1,notes:"  new body  ",notes_preview:"title"}});
   assert.notEqual(patched.isError,true);
   assert.equal((env.sqlite.prepare("SELECT notes FROM alarms WHERE alarm_id=?").get(alarm.alarm_id) as {notes:string}).notes,"  new body  ");
   const updateBase={alarm_id:alarm.alarm_id,fire_at:fire,display_timezone:"UTC",label:"Original",mode:"vibrate"};
   const changedTitle=await writer.client.callTool({name:"update_alarm",arguments:{...updateBase,request_id:crypto.randomUUID(),note_title:"  tiny title  ",notes_preview:"title"}});
   assert.notEqual(changedTitle.isError,true);
   const oldClient=await writer.client.callTool({name:"update_alarm",arguments:{...updateBase,label:"Renamed",request_id:crypto.randomUUID()}});
   assert.notEqual(oldClient.isError,true);
   const cleared=await writer.client.callTool({name:"update_alarm",arguments:{...updateBase,label:"Renamed",request_id:crypto.randomUUID(),notes:null,note_title:null,notes_preview:"body"}});
   assert.notEqual(cleared.isError,true);
   const final=env.sqlite.prepare("SELECT notes,note_title,notes_preview FROM alarms WHERE alarm_id=?").get(alarm.alarm_id) as {notes:string|null;note_title:string|null;notes_preview:string};
   assert.deepEqual({...final},{notes:null,note_title:null,notes_preview:"body"});
   const audit=env.sqlite.prepare("SELECT revision,notes_changed,before_json,after_json FROM activity_mutations WHERE entity_id=? AND revision>=3 ORDER BY revision").all(alarm.alarm_id) as Array<{revision:number;notes_changed:number;before_json:string;after_json:string}>;
   assert.deepEqual(audit.map(row=>[row.revision,row.notes_changed]),[[3,1],[4,0],[5,1]]);
   assert.equal(JSON.stringify(audit).includes("tiny title"),false);
   assert.equal(JSON.stringify(audit).includes("new body"),false);
   const configured=await writer.client.callTool({name:"configure_place",arguments:{request_id:crypto.randomUUID(),place:{alias:"home",category:"property",center:{latitude:40,longitude:-73},radius_m:150}}});
   assert.notEqual(configured.isError,true);
   const context=await writer.client.callTool({name:"create_conditional_reminder",arguments:{request_id:crypto.randomUUID(),device_id:deviceId,definition:{schema:"conditional_plan.v1",label:"Walk",timezone:"UTC",mode:"dry_run",stages:[{stage_id:"walk",windows:{kind:"always"},condition:{kind:"sustained_activity",activity:"WALKING"}}]}}});
   assert.notEqual(context.isError,true);
   assert.equal((env.sqlite.prepare("SELECT count(*) AS n FROM conditional_plans").get() as {n:number}).n,1);
   await deniedOrInvalid(()=>writer.client.callTool({name:"get_activity",arguments:{limit:1}}));
   await deniedOrInvalid(()=>writer.client.callTool({name:"create_alarm",arguments:{request_id:crypto.randomUUID(),fire_at:fire,display_timezone:"UTC",label:"Wrong",urgency:"medium"}}));
 }finally{await writer.close();env.sqlite.close();}
});
