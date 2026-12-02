-- Durable derived-mirror delivery. Triggers keep enqueueing atomic with canonical D1 writes.
CREATE TABLE IF NOT EXISTS sheet_sync_outbox (
  event_id TEXT PRIMARY KEY NOT NULL,
  entity_type TEXT NOT NULL CHECK(entity_type IN ('alarm','series')),
  entity_id TEXT NOT NULL,
  canonical_revision INTEGER NOT NULL CHECK(canonical_revision > 0),
  event_type TEXT NOT NULL,
  created_at TEXT NOT NULL,
  next_attempt_at TEXT NOT NULL,
  attempt_count INTEGER NOT NULL DEFAULT 0,
  delivered_at TEXT,
  last_error TEXT
);
CREATE INDEX IF NOT EXISTS idx_sheet_sync_pending ON sheet_sync_outbox(delivered_at,next_attempt_at,created_at);
CREATE INDEX IF NOT EXISTS idx_sheet_sync_entity ON sheet_sync_outbox(entity_type,entity_id,canonical_revision DESC);

CREATE TABLE IF NOT EXISTS sheet_sync_state (
  entity_type TEXT NOT NULL,
  entity_id TEXT NOT NULL,
  canonical_revision INTEGER NOT NULL,
  event_type TEXT NOT NULL,
  synced_at TEXT NOT NULL,
  PRIMARY KEY(entity_type,entity_id)
);
CREATE TABLE IF NOT EXISTS sheet_sync_health (
  singleton INTEGER PRIMARY KEY NOT NULL DEFAULT 1 CHECK(singleton=1),
  last_attempt_at TEXT,
  last_success_at TEXT,
  last_repair_at TEXT,
  duplicate_row_count INTEGER NOT NULL DEFAULT 0,
  last_error TEXT,
  lease_owner TEXT,
  lease_until TEXT
);
INSERT OR IGNORE INTO sheet_sync_health(singleton) VALUES(1);

CREATE TRIGGER IF NOT EXISTS alarms_sheet_insert AFTER INSERT ON alarms BEGIN
  INSERT INTO sheet_sync_outbox(event_id,entity_type,entity_id,canonical_revision,event_type,created_at,next_attempt_at)
  VALUES('alarm:'||NEW.alarm_id||':'||NEW.revision,'alarm',NEW.alarm_id,NEW.revision,
    CASE WHEN NEW.canceled=1 THEN 'canceled' ELSE 'desired_updated' END,NEW.updated_at,NEW.updated_at)
  ON CONFLICT(event_id) DO UPDATE SET event_type=excluded.event_type,created_at=excluded.created_at,
    next_attempt_at=excluded.next_attempt_at,delivered_at=NULL,last_error=NULL;
END;

CREATE TRIGGER IF NOT EXISTS alarms_sheet_update AFTER UPDATE ON alarms BEGIN
  INSERT INTO sheet_sync_outbox(event_id,entity_type,entity_id,canonical_revision,event_type,created_at,next_attempt_at)
  VALUES('alarm:'||NEW.alarm_id||':'||NEW.revision,'alarm',NEW.alarm_id,NEW.revision,
    CASE WHEN NEW.canceled=1 THEN 'canceled' WHEN NEW.snoozed_until IS NOT NULL THEN 'snoozed' ELSE 'desired_updated' END,
    NEW.updated_at,NEW.updated_at)
  ON CONFLICT(event_id) DO UPDATE SET event_type=excluded.event_type,created_at=excluded.created_at,
    next_attempt_at=excluded.next_attempt_at,delivered_at=NULL,last_error=NULL;
END;

CREATE TRIGGER IF NOT EXISTS alarm_history_sheet_insert AFTER INSERT ON alarm_history BEGIN
  INSERT INTO sheet_sync_outbox(event_id,entity_type,entity_id,canonical_revision,event_type,created_at,next_attempt_at)
  VALUES('alarm:'||NEW.alarm_id||':'||NEW.revision,'alarm',NEW.alarm_id,NEW.revision,NEW.state,NEW.observed_at,NEW.observed_at)
  ON CONFLICT(event_id) DO UPDATE SET event_type=excluded.event_type,created_at=excluded.created_at,
    next_attempt_at=excluded.next_attempt_at,delivered_at=NULL,last_error=NULL;
END;

CREATE TRIGGER IF NOT EXISTS series_sheet_insert AFTER INSERT ON alarm_series BEGIN
  INSERT INTO sheet_sync_outbox(event_id,entity_type,entity_id,canonical_revision,event_type,created_at,next_attempt_at)
  VALUES('series:'||NEW.series_id||':'||NEW.revision,'series',NEW.series_id,NEW.revision,'series_updated',NEW.updated_at,NEW.updated_at)
  ON CONFLICT(event_id) DO UPDATE SET created_at=excluded.created_at,next_attempt_at=excluded.next_attempt_at,
    delivered_at=NULL,last_error=NULL;
END;

CREATE TRIGGER IF NOT EXISTS series_sheet_update AFTER UPDATE ON alarm_series BEGIN
  INSERT INTO sheet_sync_outbox(event_id,entity_type,entity_id,canonical_revision,event_type,created_at,next_attempt_at)
  VALUES('series:'||NEW.series_id||':'||NEW.revision,'series',NEW.series_id,NEW.revision,
    CASE WHEN NEW.enabled=0 THEN 'series_disabled' ELSE 'series_updated' END,NEW.updated_at,NEW.updated_at)
  ON CONFLICT(event_id) DO UPDATE SET event_type=excluded.event_type,created_at=excluded.created_at,
    next_attempt_at=excluded.next_attempt_at,delivered_at=NULL,last_error=NULL;
END;
