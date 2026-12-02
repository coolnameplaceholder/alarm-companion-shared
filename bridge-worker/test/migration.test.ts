import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import test from "node:test";

test("migration dry-run has exact counts, skips, and no production writes",()=>{
  const raw=execFileSync(process.execPath,["--experimental-strip-types","scripts/migration-dry-run.ts","test/fixtures/migration-sample.json","2026-10-07","2026-10-09"],{cwd:new URL("..",import.meta.url),encoding:"utf8"});
  const report=JSON.parse(raw);
  assert.equal(report.counts.proposed_one_time,1);
  assert.equal(report.counts.proposed_series,1);
  assert.equal(report.counts.generated_occurrences,4);
  assert.equal(report.counts.skipped_occurrences,1);
  assert.equal(report.production_writes,0);
});
