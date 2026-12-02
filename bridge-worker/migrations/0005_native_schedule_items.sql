-- Alarm Companion-native calendar entities. Existing rows are reminders by design.
ALTER TABLE alarms ADD COLUMN entity_kind TEXT NOT NULL DEFAULT 'reminder'
  CHECK(entity_kind IN ('event','reminder'));
ALTER TABLE alarms ADD COLUMN duration_minutes INTEGER NOT NULL DEFAULT 0
  CHECK(duration_minutes BETWEEN 0 AND 10080);
ALTER TABLE alarms ADD COLUMN all_day INTEGER NOT NULL DEFAULT 0
  CHECK(all_day IN (0,1));
ALTER TABLE alarms ADD COLUMN notes TEXT;
ALTER TABLE alarms ADD COLUMN location TEXT;
