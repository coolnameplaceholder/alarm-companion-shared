-- A routine owns one conditional plan and one native cutoff alarm per local day.
CREATE TABLE conditional_routines(
  routine_id TEXT PRIMARY KEY,
  revision INTEGER NOT NULL CHECK(revision>0),
  definition_json TEXT NOT NULL,
  definition_hash TEXT NOT NULL,
  device_id TEXT NOT NULL,
  canceled INTEGER NOT NULL DEFAULT 0,
  effective_from_date TEXT NOT NULL,
  materialized_through TEXT,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);
CREATE INDEX idx_conditional_routine_device ON conditional_routines(device_id,canceled);
CREATE TABLE conditional_daily_occurrences(
  routine_id TEXT NOT NULL REFERENCES conditional_routines(routine_id),
  cycle_date TEXT NOT NULL,
  plan_id TEXT NOT NULL UNIQUE REFERENCES conditional_plans(plan_id),
  alarm_id TEXT NOT NULL UNIQUE REFERENCES alarms(alarm_id),
  routine_revision INTEGER NOT NULL CHECK(routine_revision>0),
  window_start_epoch_ms INTEGER NOT NULL,
  cutoff_epoch_ms INTEGER NOT NULL CHECK(cutoff_epoch_ms>window_start_epoch_ms),
  PRIMARY KEY(routine_id,cycle_date)
);
CREATE VIEW conditional_alarm_owners AS
  SELECT a.activation_id AS alarm_id,p.device_id
  FROM conditional_activations a JOIN conditional_plans p ON p.plan_id=a.plan_id
  UNION
  SELECT o.alarm_id,r.device_id
  FROM conditional_daily_occurrences o JOIN conditional_routines r ON r.routine_id=o.routine_id;
