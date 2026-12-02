-- Importance is independent of alert delivery. Legacy rows remain normal priority;
-- in particular, historical `urgent` delivery must not become maximum priority.
ALTER TABLE alarms ADD COLUMN priority_level INTEGER NOT NULL DEFAULT 2
  CHECK(priority_level BETWEEN 0 AND 4);
