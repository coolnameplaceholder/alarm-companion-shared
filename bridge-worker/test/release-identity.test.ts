import assert from "node:assert/strict";
import test from "node:test";
import {healthResponse,workerIdentity} from "../src/config.ts";

test("runtime identity reports the executing version and exact supplied source without trusting legacy deployment metadata",async()=>{
 const source="a".repeat(40);
 const version="12345678-1234-1234-1234-123456789abc";
 const env={WORKER_SOURCE_COMMIT:source,WORKER_DEPLOYMENT_ID:"stale",CF_VERSION_METADATA:{id:version,tag:"release",timestamp:"2026-10-07T00:00:00Z"}};
 assert.deepEqual(workerIdentity(env),{version:"1.8.21",source_commit:source,version_id:version,deployment_id:null});
 const response=healthResponse(env);
 assert.equal(response.headers.get("Cache-Control"),"no-store");
 const health=await response.json() as Record<string,unknown>;
 assert.equal(health.source_commit,source);assert.equal(health.version_id,version);
 assert.equal(health.deployment_id,null);
});

test("runtime identity is unknown when metadata is absent or malformed",()=>{
 assert.equal(workerIdentity({WORKER_SOURCE_COMMIT:"old",WORKER_DEPLOYMENT_ID:"stale"}).source_commit,null);
 assert.equal(workerIdentity({CF_VERSION_METADATA:{id:"stale",tag:"",timestamp:""}}).version_id,null);
 assert.equal(workerIdentity({}).deployment_id,null);
});
