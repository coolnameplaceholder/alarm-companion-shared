-- Add recurrence without changing existing one-time alarm identifiers or history.
CREATE TABLE IF NOT EXISTS alarm_series (
  series_id TEXT PRIMARY KEY NOT NULL,
  revision INTEGER NOT NULL CHECK(revision > 0),
  enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  disabled_at TEXT,
  materialized_through TEXT
);
CREATE TABLE IF NOT EXISTS series_rules (
  series_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  effective_from_date TEXT NOT NULL,
  spec_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY(series_id,revision),
  UNIQUE(series_id,effective_from_date),
  FOREIGN KEY(series_id) REFERENCES alarm_series(series_id)
);
CREATE INDEX IF NOT EXISTS idx_series_rules_effective ON series_rules(series_id,effective_from_date DESC);
CREATE TABLE IF NOT EXISTS series_commands (
  request_id TEXT PRIMARY KEY NOT NULL,
  series_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  command_type TEXT NOT NULL CHECK(command_type IN ('create','update','disable')),
  payload_json TEXT,
  created_at TEXT NOT NULL,
  FOREIGN KEY(series_id) REFERENCES alarm_series(series_id)
);
CREATE TABLE IF NOT EXISTS occurrence_exceptions (
  series_id TEXT NOT NULL,
  local_date TEXT NOT NULL,
  kind TEXT NOT NULL CHECK(kind IN ('skip','override')),
  override_json TEXT,
  updated_at TEXT NOT NULL,
  PRIMARY KEY(series_id,local_date),
  FOREIGN KEY(series_id) REFERENCES alarm_series(series_id)
);
ALTER TABLE alarms ADD COLUMN series_id TEXT;
ALTER TABLE alarms ADD COLUMN occurrence_local_date TEXT;
ALTER TABLE alarms ADD COLUMN scheduled_local_datetime TEXT;
ALTER TABLE alarms ADD COLUMN recurrence_summary TEXT;
ALTER TABLE alarms ADD COLUMN skipped INTEGER NOT NULL DEFAULT 0 CHECK(skipped IN (0,1));
ALTER TABLE alarms ADD COLUMN skip_reason TEXT;
ALTER TABLE alarms ADD COLUMN override_json TEXT;
ALTER TABLE alarms ADD COLUMN snoozed_until TEXT;
ALTER TABLE alarms ADD COLUMN snooze_count INTEGER NOT NULL DEFAULT 0;
CREATE UNIQUE INDEX IF NOT EXISTS idx_alarm_series_occurrence ON alarms(series_id,occurrence_local_date) WHERE series_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_alarm_phone_window ON alarms(fire_at_epoch_ms,canceled,series_id);
CREATE INDEX IF NOT EXISTS idx_alarm_series ON alarms(series_id,fire_at_epoch_ms);
ALTER TABLE alarm_history ADD COLUMN snoozed_until TEXT;
ALTER TABLE alarm_history ADD COLUMN snooze_count INTEGER;
CREATE INDEX IF NOT EXISTS idx_history_current ON alarm_history(alarm_id,revision,observed_at DESC,sequence DESC);
