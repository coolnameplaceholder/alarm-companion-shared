import assert from "node:assert/strict";
import test from "node:test";
import {Client} from "@modelcontextprotocol/sdk/client/index.js";
import {InMemoryTransport} from "@modelcontextprotocol/sdk/inMemory.js";
import {createServer} from "../src/mcp.ts";
import {READ_SCOPE,WRITE_SCOPE} from "../src/constants.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

test("MCP exposes entity-specific creation defaults, explicit overrides, and policy-preserving edits",async()=>{
  const env=sqliteEnv();const server=createServer(env,{scopes:new Set([READ_SCOPE,WRITE_SCOPE])});
  const client=new Client({name:"delivery-default-test",version:"1"});
  const [clientTransport,serverTransport]=InMemoryTransport.createLinkedPair();
  await server.connect(serverTransport);await client.connect(clientTransport);
  try{
    const tools=(await client.listTools()).tools;
    for(const name of ["create_alarm","create_recurring_alarm"]){
      const tool=tools.find(t=>t.name===name)!;
      assert.match(tool.description!,/entity_kind=event is calendar-only/);
      assert.match(tool.description!,/reminder or omitted entity_kind defaults to vibration/);
      assert.ok(!tool.inputSchema.required?.includes("mode"));
      assert.ok(!tool.inputSchema.required?.includes("alert_policy"));
    }
    const call=async(name:string,input:Record<string,unknown>)=>{
      const response=await client.callTool({name,arguments:{request_id:crypto.randomUUID(),...input}});
      assert.notEqual(response.isError,true,JSON.stringify(response));
      return response.structuredContent as Record<string,unknown>;
    };
    const oneTime={fire_at:new Date(Date.now()+86_400_000).toISOString(),display_timezone:"UTC",label:"Synthetic MCP creation",duration_minutes:60};
    for(const entity_kind of ["event","reminder",undefined]){
      const made=await call("create_alarm",{...oneTime,...(entity_kind?{entity_kind}:{})});
      assert.equal(made.alert_policy,entity_kind==="event"?"none":"vibrate");
      assert.equal(made.calendar_only,entity_kind==="event");
    }
    for(const urgency of ["no_urgency","low","high"]){
      const made=await call("create_alarm",{...oneTime,entity_kind:"event",urgency});
      assert.equal(made.alert_policy,urgency==="low"?"gentle":urgency==="high"?"urgent":"vibrate");
      const edited=await call("update_alarm",{...oneTime,entity_kind:"event",alarm_id:made.alarm_id,label:"MCP unrelated edit"});
      assert.equal(edited.alert_policy,made.alert_policy);
    }
    const start_date=new Date(Date.now()+86_400_000).toISOString().slice(0,10);
    const series={label:"Synthetic recurring MCP creation",duration_minutes:60,time_local:"09:00",timezone:"UTC",start_date,recurrence:{kind:"daily"}};
    for(const entity_kind of ["event","reminder",undefined]){
      const made=await call("create_recurring_alarm",{...series,...(entity_kind?{entity_kind}:{})});
      assert.equal(made.alert_policy,entity_kind==="event"?"none":"vibrate");
      assert.equal(made.calendar_only,entity_kind==="event");
    }
    for(const urgency of ["no_urgency","low","high"]){
      const made=await call("create_recurring_alarm",{...series,entity_kind:"event",urgency});
      assert.equal(made.alert_policy,urgency==="low"?"gentle":urgency==="high"?"urgent":"vibrate");
      const edited=await call("update_recurring_alarm",{...series,entity_kind:"event",series_id:made.series_id,effective_from_date:start_date,label:"MCP unrelated series edit"});
      assert.equal(edited.alert_policy,made.alert_policy);
    }
  }finally{await client.close();await server.close();env.sqlite.close();}
});
