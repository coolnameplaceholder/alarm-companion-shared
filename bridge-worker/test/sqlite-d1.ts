import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import type { Env } from "../src/types.ts";

export function sqliteEnv(): Env & { sqlite: DatabaseSync } {
  const sqlite = new DatabaseSync(":memory:");
  sqlite.exec(readFileSync(new URL("../migrations/0001_initial.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0002_recurring.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0003_sheet_mirror_outbox.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0004_control_center.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0005_native_schedule_items.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0006_priority_level.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0007_priority_three_levels.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0008_two_priority_levels.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0009_scheduled_media_pause.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0010_project_checkpoint.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0011_activity.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0012_notes.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0013_conditional.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0014_notes_activity_audit.sql", import.meta.url), "utf8"));
  sqlite.exec(readFileSync(new URL("../migrations/0015_conditional_daily.sql", import.meta.url), "utf8"));
  const database = {
    prepare(sql: string) {
      let values: unknown[] = [];
      const prepared = {
        bind(...args: unknown[]) { values = args; return prepared; },
        first<T>() { return (sqlite.prepare(sql).get(...values as []) ?? null) as T | null; },
        all<T>() { return {results: sqlite.prepare(sql).all(...values as []) as T[]}; },
        run() { const result=sqlite.prepare(sql).run(...values as []); return {meta:{changes:Number(result.changes)}}; },
      };
      return prepared;
    },
    async batch(statements: Array<{run(): unknown}>) {
      sqlite.exec("BEGIN");
      try { const results=statements.map(s=>s.run()); sqlite.exec("COMMIT"); return results; }
      catch (error) { sqlite.exec("ROLLBACK"); throw error; }
    },
  };
  return {ALARM_DB:database as unknown as D1Database, sqlite} as Env & {sqlite:DatabaseSync};
}
