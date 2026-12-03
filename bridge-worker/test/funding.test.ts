import assert from "node:assert/strict";
import test from "node:test";
import {sqliteEnv} from "./sqlite-d1.ts";
import {runFundingTick,evaluateFunding,fundingTickDue} from "../src/funding.ts";

const at=Date.parse("2026-06-10T14:00:00Z"),minute=60000,day=86400000;
const serial=(ms:number)=>Math.floor(ms/day)+25569;
const labels=["Delivery","Forecast result","Evaluated at","Bank data updated","Available checking","Payments and estimates","Projected remaining","Warning threshold","Scheduled through","Fresh business-day reads","Balance status","Payment coverage"];
const ctl=["Alarm delivery controls","Readiness status","Test alarm ID","Test request ID","Last readiness check","Phone proof","Delivery pause","Sender mode","Sender checked (UTC)","Sender result","Risk episode state","Shadow comparison"];
function fixture(){
 const env=Object.assign(sqliteEnv(),{FUNDING_SHEET_ID:"demo",FUNDING_MONITOR_GID:"1",FUNDING_COMMISSION_UNTIL:""});
 let now=at, wakes=0, interrupt=false;
 const snap=new Date(at-8*3600000).toISOString(), n=serial(at);
 const forecast=["Ready","BELOW_CUSHION",n,snap,210,145,65,200,n+2,5,"Fresh provider snapshot","Sourced only"];
 const values=["Value","READY","trial","trial-request","","Confirmed proof","AUTO","LIVE","","","",""];
 const data:unknown[][][]=[labels.map((x,i)=>[x,forecast[i]]),[["Last verified available",210],["Last bank snapshot",snap],["Alarm business day",true]],[[n]],
 [["Scheduled bill / estimated withdrawal","Date","USD","Basis","Evidence"],["Card A",n+2,145,"Autopay, verified","statement"]],ctl.map((x,i)=>[x,values[i]]),[["Date NY","Kind","Risk episode","Request ID","Alarm ID","Delivery result","Last checked"]]];
 env.sqlite.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES('device','test',0)").run();
 function health(){env.sqlite.prepare("INSERT OR REPLACE INTO health_reports VALUES('device',?,?)").run(JSON.stringify({exact_alarm_capable:true,notifications_enabled:true}),new Date(now).toISOString());}
 health();
 const io={read:async()=>structuredClone(data),wake:async()=>{if(interrupt){interrupt=false;throw Error("interrupted");}wakes++;},write:async(rs:string[],grids:unknown[][][])=>{
   rs.forEach((r,i)=>{if(r==="M9:M11")grids[i].forEach((v,j)=>data[4][8+j][1]=v[0]);
   else if(r==="M12")data[4][11][1]=grids[i][0][0];
   else data[5][Number(r.match(/\d+/)![0])-16]=grids[i][0];});
 }};
 return {env,data,run:()=>runFundingTick(env,now,()=>now,io),get wakes(){return wakes;},failWake(){interrupt=true;},time(t:number){now=t;},next(t:number){
   now=t;data[0][2][1]=data[2][0][0]=serial(t);data[0][3][1]=data[1][1][1]=new Date(t-minute).toISOString();health();
 }};
}
test("decision requires a current business forecast, sourced obligation, readiness and owner controls",async()=>{
 for(const [change,want] of [
  [(d:any)=>d[4][6][1]="PAUSED","PAUSED"],[(d:any)=>d[4][1][1]="PREVIEW","READINESS_REQUIRED"],
  [(d:any)=>d[2][0][0]--,"FORECAST_NOT_CURRENT"],[(d:any)=>d[1][2][1]=false,"NON_BUSINESS_DAY"],
  [(d:any)=>d[3][1][3]="Estimated checking withdrawal","NO_IMMINENT_SOURCED_PAYMENT"],
  [(d:any)=>d[0][1][1]="ABOVE_CUSHION_FOR_LISTED_PAYMENTS","NO_WARNING"],[(d:any)=>d[0][3][1]="","CHECK_BALANCE"],
  [(d:any)=>d[0][3][1]=new Date(at-day-1).toISOString(),"CHECK_BALANCE"]
 ] as const){const f=fixture();change(f.data);assert.equal((await evaluateFunding(f.data,at)).reason,want);}
});
test("after-hours shadow replays eligibility without any phone command or wake",async()=>{
 const f=fixture();const time=at+6*3600000;f.time(time);f.env.FUNDING_COMMISSION_UNTIL=new Date(time+minute).toISOString();
 f.data[4][7][1]="SHADOW";await f.run();assert.match(String(f.data[4][11][1]),/WARN BELOW_CUSHION.*unverified/);
 assert.equal(f.data[5].length,1);assert.equal(f.wakes,0);assert.equal(f.env.sqlite.prepare("SELECT COUNT(*) n FROM alarms").get()!.n,0);
 f.data[4][7][1]="LIVE";await f.run();assert.equal(f.data[5].length,1);
});
test("an interrupted send recovers one command and requires both independent handset acknowledgements",async()=>{
 const f=fixture();f.failWake();await assert.rejects(f.run(),/interrupted/);assert.equal(f.data[5][1][5],"RESERVED");
 f.time(at+5*minute);await f.run();assert.equal(f.data[5][1][5],"PENDING_PHONE");
 const id=f.data[5][1][4];const alarm=f.env.sqlite.prepare("SELECT * FROM alarms").get()!;
 assert.equal(alarm.fire_at,new Date(at+2*minute).toISOString());assert.equal(alarm.alert_policy,"vibrate");assert.equal(alarm.entity_kind,"reminder");
 assert.equal(alarm.label,"Check autopay funding");assert.equal(alarm.notes,"https://docs.google.com/spreadsheets/d/demo/edit#gid=1");
 assert.equal(f.env.sqlite.prepare("SELECT COUNT(*) n FROM alarm_commands").get()!.n,1);
 const ack=(state:string)=>f.env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,acknowledgement_id) VALUES(?,1,?,?,?)").run(id as string,state,new Date(at+3*minute).toISOString(),state);
 ack("fired");f.time(at+25*minute);await f.run();assert.equal(f.data[5][1][5],"PHONE_UNCONFIRMED");
 ack("vibration_started");await f.run();assert.equal(f.data[5][1][5],"PHONE_CONFIRMED");assert.equal(f.data[5].length,2);
});
test("first empty reservation, capped episode, and once per outage across changed bills",async()=>{
 const f=fixture();await f.run();f.next(at+day);await f.run();f.next(at+2*day);await f.run();
 assert.equal(f.data[5].length,3);assert.equal(f.data[4][9][1],"EPISODE_LIMIT");
 const u=fixture();u.data[0][1][1]="CHECK_BALANCE";await u.run();const prior=u.data[1][1][1];
 u.next(at+day);u.data[1][1][1]=prior;u.data[3][1][0]="Another card";await u.run();assert.equal(u.data[4][9][1],"BALANCE_OUTAGE_ALREADY_WARNED");
 u.data[1][1][1]=new Date(at+day-minute).toISOString();await u.run();assert.equal(u.data[5].length,3);
});
test("stale phone and elapsed window stay silent; summer and winter use New York time",async()=>{
 const f=fixture();f.time(at+16*minute);await f.run();assert.equal(f.data[4][9][1],"PHONE_NOT_READY");
 f.time(at+25*minute);await f.run();assert.equal(f.data[4][9][1],"PHONE_UNAVAILABLE_WINDOW_CLOSED");assert.equal(f.data[5].length,1);
 for(const t of [at,Date.parse("2026-12-03T15:00:00Z")])assert.equal(fundingTickDue(f.env,t),true);
 assert.equal(fundingTickDue(f.env,at+61*minute),false); assert.equal(fundingTickDue({} as any,at),false);
});
test("duplicate journal dates or changed headers fail closed",async()=>{
 const f=fixture();await f.run();f.data[5].push([...f.data[5][1]]);await assert.rejects(f.run(),/journal_integrity/);
 f.data[5].pop();f.data[4][6][0]="other";await assert.rejects(f.run(),/schema_mismatch/);
});
