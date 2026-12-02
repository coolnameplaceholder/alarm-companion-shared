import assert from "node:assert/strict";
import test from "node:test";
import {readFileSync} from "node:fs";
import {getProjectStatus} from "../src/project-status.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

test("project status distinguishes published source, Worker, and observed phone and redacts raw fields",async()=>{
  const env=sqliteEnv();const source="a".repeat(40);const phone="b".repeat(40);
  env.WORKER_SOURCE_COMMIT=source;env.WORKER_DEPLOYMENT_ID="stale-deployment";env.CF_VERSION_METADATA={id:"12345678-1234-1234-1234-123456789abc",tag:"candidate",timestamp:"2026-10-07T00:00:00Z"};
  await env.ALARM_DB.prepare("INSERT INTO project_checkpoint(singleton,published_at,source_commit,branch,checkpoint_json) VALUES(1,?,?,?,?)")
    .bind("2026-10-01T12:00:00Z","e".repeat(40),"codex/home-widget",JSON.stringify({worker_candidate_source_commit:source,worker_deployed_source_commit:"d".repeat(40),completed:["Delivery contract"],remaining:["Device QA"],blockers:[],secret:"must-not-leak",apk_sha256:"c".repeat(64),apk_source_commit:phone,worker_deployed_id:"deployment-1"})).run();
  await env.ALARM_DB.prepare("INSERT INTO health_reports(key_id,report_json,observed_at) VALUES(?,?,?)")
    .bind("test",JSON.stringify({app_version_name:"1.8.0",app_version_code:11,app_source_commit:phone,exact_alarm_capable:true,private_token:"must-not-leak"}),"2026-10-01T11:00:00Z").run();
  const status=await getProjectStatus(env,Date.parse("2026-10-01T12:00:00Z"));
  assert.equal(status.phone.stale,true);
  assert.equal(status.phone.app_version_code,11);
  assert.equal(status.mismatch.source_vs_phone,false);
  assert.equal(status.mismatch.candidate_apk_vs_phone,false);
  assert.equal(status.mismatch.source_vs_worker,false);
  assert.equal(status.checkpoint?.summary.apk_sha256,"c".repeat(64));
  assert.equal(status.worker.deployment_id,null);
  assert.equal(status.worker.version_id,env.CF_VERSION_METADATA.id);
  env.WORKER_DEPLOYMENT_ID=undefined;
  env.CF_VERSION_METADATA=undefined;
  const unavailable=await getProjectStatus(env,Date.parse("2026-10-01T12:00:00Z"));
  assert.equal(unavailable.worker.deployment_id,null);
  assert.equal(unavailable.worker.version_id,null);
  assert.doesNotMatch(JSON.stringify(status),/must-not-leak/);
});

test("project checkpoint migration is additive and repeatable",()=>{
  const env=sqliteEnv();
  env.sqlite.exec(readFileSync(new URL("../migrations/0010_project_checkpoint.sql",import.meta.url),"utf8"));
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM project_checkpoint").get()?.n,0);
});
