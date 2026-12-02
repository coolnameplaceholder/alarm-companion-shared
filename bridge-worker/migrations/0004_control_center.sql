-- Control Center alert policies and stable Calendar linkage. All changes are additive.
ALTER TABLE alarms ADD COLUMN alert_policy TEXT NOT NULL DEFAULT 'legacy_silent'
  CHECK(alert_policy IN ('none','vibrate','gentle','urgent','legacy_silent'));
UPDATE alarms SET alert_policy=CASE mode
  WHEN 'loud' THEN 'urgent'
  WHEN 'vibrate' THEN 'vibrate'
  ELSE 'legacy_silent'
END;
ALTER TABLE alarms ADD COLUMN calendar_event_id TEXT;
ALTER TABLE alarms ADD COLUMN calendar_instance_start_ms INTEGER;
ALTER TABLE alarms ADD COLUMN calendar_lead_minutes INTEGER;
ALTER TABLE alarms ADD COLUMN calendar_link_mode TEXT
  CHECK(calendar_link_mode IS NULL OR calendar_link_mode IN ('follow_event','fixed'));
CREATE UNIQUE INDEX IF NOT EXISTS idx_alarm_calendar_instance
  ON alarms(calendar_event_id,calendar_instance_start_ms)
  WHERE calendar_event_id IS NOT NULL AND calendar_instance_start_ms IS NOT NULL;

ALTER TABLE alarm_series ADD COLUMN terminate_from_date TEXT;
ALTER TABLE alarm_series ADD COLUMN split_from_series_id TEXT;
ALTER TABLE alarm_series ADD COLUMN split_from_date TEXT;
ALTER TABLE alarm_series ADD COLUMN calendar_event_id TEXT;
ALTER TABLE alarm_series ADD COLUMN calendar_lead_minutes INTEGER;
ALTER TABLE alarm_series ADD COLUMN calendar_link_mode TEXT
  CHECK(calendar_link_mode IS NULL OR calendar_link_mode IN ('follow_event','fixed'));

CREATE TABLE IF NOT EXISTS control_commands (
  request_id TEXT PRIMARY KEY NOT NULL,
  entity_id TEXT NOT NULL,
  operation TEXT NOT NULL,
  revision INTEGER NOT NULL,
  payload_json TEXT NOT NULL,
  created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_control_commands_entity
  ON control_commands(entity_id,created_at DESC);
