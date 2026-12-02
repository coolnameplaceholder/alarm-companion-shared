import assert from "node:assert/strict";
import test from "node:test";
import {DatabaseSync} from "node:sqlite";
import {readFileSync} from "node:fs";

test("priority migration deterministically collapses legacy values to Normal or High",()=>{
  const db=new DatabaseSync(":memory:");
  db.exec("CREATE TABLE alarms(priority_level INTEGER NOT NULL,override_json TEXT,revision INTEGER NOT NULL DEFAULT 1,canceled INTEGER NOT NULL DEFAULT 0,updated_at TEXT NOT NULL DEFAULT 'before'); CREATE TABLE series_rules(spec_json TEXT NOT NULL);");
  for(const value of [0,1,2,3,4])db.prepare("INSERT INTO alarms(priority_level,override_json) VALUES(?,?)").run(value,JSON.stringify({priority_level:value}));
  for(const value of [0,1,2,3,4])db.prepare("INSERT INTO series_rules VALUES(?)").run(JSON.stringify({priority_level:value}));
  db.exec(readFileSync(new URL("../migrations/0007_priority_three_levels.sql",import.meta.url),"utf8"));
  db.exec(readFileSync(new URL("../migrations/0008_two_priority_levels.sql",import.meta.url),"utf8"));
  const alarms=db.prepare("SELECT priority_level,override_json FROM alarms ORDER BY rowid").all() as Array<{priority_level:number;override_json:string}>;
  const rules=db.prepare("SELECT spec_json FROM series_rules ORDER BY rowid").all() as Array<{spec_json:string}>;
  assert.deepEqual(alarms.map(row=>row.priority_level),[1,1,1,2,2]);
  assert.deepEqual(alarms.map(row=>JSON.parse(row.override_json).priority_level),[1,1,1,2,2]);
  assert.deepEqual(rules.map(row=>JSON.parse(row.spec_json).priority_level),[1,1,1,2,2]);
  assert.deepEqual((db.prepare("SELECT revision FROM alarms ORDER BY rowid").all() as Array<{revision:number}>).map(row=>row.revision),[2,2,2,2,2]);
  db.close();
});
