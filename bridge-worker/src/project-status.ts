import type {Env} from "./types.ts";
import {workerIdentity} from "./config.ts";
import {getDashboard} from "./agenda.ts";
import {contextDiagnosticsProjection} from "./context-diagnostics.ts";
import {conditionalCapabilities} from "./conditional-release.ts";

type Health = Record<string,unknown>;
const safeText=(v:unknown,max=100)=>typeof v==="string"?v.slice(0,max)
  .replace(/[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}/gi,"[redacted email]")
  .replace(/\b(?:\+?1[-. ]?)?\(?\d{3}\)?[-. ]?\d{3}[-. ]?\d{4}\b/g,"[redacted phone]")
  .replace(/\b(?:gh[opsu]_|sk-)[A-Za-z0-9]{12,}\b/g,"[redacted token]")
  .replace(/(?:https?:\/\/|file:\/\/|\/Users\/)[^\s]+/g,"[redacted path or URL]"):null;
const safeBool=(v:unknown)=>typeof v==="boolean"?v:null;
const safeInt=(v:unknown)=>Number.isSafeInteger(v)&&Number(v)>=0?Number(v):null;
const parseObject=(value:string):Record<string,unknown>=>{try{const v=JSON.parse(value) as unknown;return v&&typeof v==="object"&&!Array.isArray(v)?v as Record<string,unknown>:{};}catch{return {};}};
const safeItems=(v:unknown)=>Array.isArray(v)?v.filter((x):x is string=>typeof x==="string").slice(0,12).map(x=>safeText(x,180)):[];
const safeCheckpoint=(value:unknown)=>{
  const obj=value&&typeof value==="object"&&!Array.isArray(value)?value as Record<string,unknown>:{};
  return {completed:safeItems(obj.completed),remaining:safeItems(obj.remaining),blockers:safeItems(obj.blockers),
    test_summary:safeText(obj.test_summary,240),build_summary:safeText(obj.build_summary,240),next_action:safeText(obj.next_action,240),
    apk_sha256:typeof obj.apk_sha256==="string"&&/^[0-9a-f]{64}$/.test(obj.apk_sha256)?obj.apk_sha256:null,
    apk_source_commit:typeof obj.apk_source_commit==="string"&&/^[0-9a-f]{40}$/.test(obj.apk_source_commit)?obj.apk_source_commit:null,
    worker_candidate_source_commit:typeof obj.worker_candidate_source_commit==="string"&&/^[0-9a-f]{40}$/.test(obj.worker_candidate_source_commit)?obj.worker_candidate_source_commit:null,
    worker_deployed_version:safeText(obj.worker_deployed_version,30),worker_deployed_id:safeText(obj.worker_deployed_id,64),
    worker_deployed_source_commit:typeof obj.worker_deployed_source_commit==="string"&&/^[0-9a-f]{40}$/.test(obj.worker_deployed_source_commit)?obj.worker_deployed_source_commit:null,
    phone_observed_version:safeText(obj.phone_observed_version,30),device_observed_at:safeText(obj.device_observed_at,40)};
};

/** Read-only, allowlisted runtime projection. Never return raw health or arbitrary checkpoint JSON. */
export async function getProjectStatus(env:Env,now=Date.now()){
  const checkpoint=await env.ALARM_DB.prepare("SELECT published_at,source_commit,branch,checkpoint_json FROM project_checkpoint WHERE singleton=1").first<{published_at:string;source_commit:string;branch:string;checkpoint_json:string}>();
  const latest=await env.ALARM_DB.prepare("SELECT observed_at,report_json FROM health_reports ORDER BY observed_at DESC LIMIT 1").first<{observed_at:string;report_json:string}>();
  const raw:Health=latest?parseObject(latest.report_json):{};
  const observed=latest?.observed_at??null;
  const age=observed?Math.max(0,now-Date.parse(observed)):null;
  const source=safeText(raw.app_source_commit,40);
  const dashboard=await getDashboard(env);
  const workerSource=env.WORKER_SOURCE_COMMIT&&/^[0-9a-f]{40}$/.test(env.WORKER_SOURCE_COMMIT)?env.WORKER_SOURCE_COMMIT:null;
  const published=checkpoint&&/^[0-9a-f]{40}$/.test(checkpoint.source_commit)&&checkpoint.checkpoint_json.length<=16384
    ?{published_at:safeText(checkpoint.published_at,40),source_commit:checkpoint.source_commit,branch:safeText(checkpoint.branch,80),
      summary:safeCheckpoint(parseObject(checkpoint.checkpoint_json))}:null;
  const candidateApkSource=published?.summary.apk_source_commit??null;
  // The published candidate source is the comparison target; prior deployment evidence is historical.
  const expectedWorkerSource=published?.summary.worker_candidate_source_commit??published?.source_commit??null;
  const expectedPhoneSource=candidateApkSource??published?.source_commit??null;
  const mismatch={source_vs_worker:expectedWorkerSource&&workerSource?expectedWorkerSource!==workerSource:null,
    source_vs_phone:expectedPhoneSource&&source&&source!=="unknown"?expectedPhoneSource!==source:null,
    candidate_apk_vs_phone:candidateApkSource&&source&&source!=="unknown"?candidateApkSource!==source:null};
  return {
    observed_at:new Date(now).toISOString(),
    checkpoint:published,
    worker:{...workerIdentity(env),conditional_capabilities:conditionalCapabilities(env)},
    phone:{observed_at:observed,stale:age===null?null:age>15*60_000,age_ms:age,
      app_version_name:safeText(raw.app_version_name,30),app_version_code:safeInt(raw.app_version_code),source_commit:source,
      exact_alarm_capable:safeBool(raw.exact_alarm_capable),pending_report_count:safeInt(raw.pending_report_count),
      permanent_report_failure_count:safeInt(raw.permanent_report_failure_count),...contextDiagnosticsProjection(raw)},
    canonical:{latest_mutation_at:dashboard.latest_canonical_mutation_at,latest_revision:dashboard.latest_canonical_revision,
      counts:dashboard.counts,phone_last_seen_at:dashboard.phone_last_seen_at,
      sheet_pending:dashboard.sheet_sync.pending,sheet_failed:dashboard.sheet_sync.failed,
      sheet_last_success_at:dashboard.sheet_sync.latest_successful_entity_sync_at},
    mismatch
  };
}
