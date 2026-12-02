-- Append-only, body-free snapshots of accepted Worker mutations. Lifecycle
-- observations remain in alarm_history and materialized occurrences do not
-- create rows here; series_commands represent one user operation per series.
CREATE TABLE IF NOT EXISTS activity_mutations (
  event_id TEXT PRIMARY KEY NOT NULL,
  command_id TEXT NOT NULL UNIQUE,
  entity_id TEXT NOT NULL,
  series_id TEXT,
  revision INTEGER,
  happened_at TEXT NOT NULL,
  received_at TEXT,
  action TEXT NOT NULL,
  source TEXT NOT NULL,
  entity_kind TEXT,
  before_json TEXT,
  after_json TEXT,
  notes_changed INTEGER NOT NULL DEFAULT 0 CHECK(notes_changed IN (0,1))
);
CREATE INDEX IF NOT EXISTS idx_activity_mutations_time ON activity_mutations(happened_at DESC,event_id DESC);
CREATE INDEX IF NOT EXISTS idx_activity_mutations_entity ON activity_mutations(entity_id,happened_at DESC);
CREATE INDEX IF NOT EXISTS idx_activity_mutations_series ON activity_mutations(series_id,happened_at DESC);
ALTER TABLE alarm_history ADD COLUMN received_at TEXT;
CREATE INDEX IF NOT EXISTS idx_activity_history_time ON alarm_history(observed_at DESC,sequence DESC);
CREATE TABLE IF NOT EXISTS activity_before_images (
  entity_id TEXT NOT NULL,
  revision INTEGER NOT NULL,
  before_json TEXT NOT NULL,
  PRIMARY KEY(entity_id,revision)
);

CREATE TRIGGER IF NOT EXISTS activity_capture_before_update BEFORE UPDATE OF revision,fire_at,label,alert_policy,canceled,mode,notes,entity_kind,display_timezone,calendar_event_id ON alarms
WHEN OLD.revision<>NEW.revision OR OLD.fire_at<>NEW.fire_at OR OLD.label<>NEW.label OR OLD.alert_policy<>NEW.alert_policy OR OLD.canceled<>NEW.canceled OR OLD.mode<>NEW.mode OR OLD.notes IS NOT NEW.notes OR OLD.entity_kind<>NEW.entity_kind OR OLD.display_timezone<>NEW.display_timezone OR OLD.calendar_event_id IS NOT NEW.calendar_event_id
BEGIN
  DELETE FROM activity_before_images WHERE entity_id=OLD.alarm_id;
  INSERT OR REPLACE INTO activity_before_images(entity_id,revision,before_json)
  VALUES(OLD.alarm_id,NEW.revision,json_object('fire_at',OLD.fire_at,'display_timezone',OLD.display_timezone,'title',OLD.label,'alert_policy',OLD.alert_policy,'entity_kind',OLD.entity_kind,'recurring',CASE WHEN OLD.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN OLD.calendar_event_id IS NULL THEN 0 ELSE 1 END,'canceled',OLD.canceled,'skipped',OLD.skipped));
END;

CREATE TRIGGER IF NOT EXISTS activity_history_ingest AFTER INSERT ON alarm_history WHEN NEW.received_at IS NULL BEGIN
  UPDATE alarm_history SET received_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE sequence=NEW.sequence;
END;
CREATE TRIGGER IF NOT EXISTS activity_mutation_ingest AFTER INSERT ON activity_mutations WHEN NEW.received_at IS NULL BEGIN
  UPDATE activity_mutations SET received_at=strftime('%Y-%m-%dT%H:%M:%fZ','now') WHERE event_id=NEW.event_id;
END;
CREATE TRIGGER IF NOT EXISTS activity_mutation_consume_before AFTER INSERT ON activity_mutations BEGIN
  DELETE FROM activity_before_images WHERE entity_id=NEW.entity_id AND revision=NEW.revision;
END;

-- The command insert is the commit marker in these transaction batches. The
-- after snapshot is intentionally restricted to safe structured fields.
CREATE TRIGGER IF NOT EXISTS activity_alarm_command_insert AFTER INSERT ON alarm_commands BEGIN
  INSERT OR IGNORE INTO activity_mutations(event_id,command_id,entity_id,series_id,revision,happened_at,action,source,entity_kind,before_json,after_json)
    SELECT 'mutation:alarm:'||NEW.command_id,'alarm:'||NEW.command_id,a.alarm_id,a.series_id,NEW.revision,NEW.created_at,
    CASE WHEN NEW.command_type='cancel' AND a.skipped=1 THEN 'skip' WHEN NEW.command_type='cancel' THEN 'cancel' WHEN NOT EXISTS(SELECT 1 FROM activity_before_images b WHERE b.entity_id=a.alarm_id AND b.revision=NEW.revision) THEN 'create'
      WHEN json_extract((SELECT before_json FROM activity_before_images b WHERE b.entity_id=a.alarm_id AND b.revision=NEW.revision),'$.fire_at')<>a.fire_at THEN 'move' ELSE 'edit' END,
    'worker_command',a.entity_kind,
    (SELECT before_json FROM activity_before_images WHERE entity_id=a.alarm_id AND revision=NEW.revision),
    json_object('fire_at',a.fire_at,'display_timezone',a.display_timezone,'title',a.label,'alert_policy',a.alert_policy,'entity_kind',a.entity_kind,'recurring',CASE WHEN a.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN a.calendar_event_id IS NULL THEN 0 ELSE 1 END,'canceled',a.canceled,'skipped',a.skipped)
  FROM alarms a WHERE a.alarm_id=NEW.alarm_id;
END;
CREATE TRIGGER IF NOT EXISTS activity_alarm_command_after_update AFTER UPDATE ON alarms BEGIN
  UPDATE activity_mutations SET after_json=json_object('fire_at',NEW.fire_at,'display_timezone',NEW.display_timezone,'title',NEW.label,'alert_policy',NEW.alert_policy,'entity_kind',NEW.entity_kind,'recurring',CASE WHEN NEW.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN NEW.calendar_event_id IS NULL THEN 0 ELSE 1 END,'canceled',NEW.canceled,'skipped',NEW.skipped)
  WHERE entity_id=NEW.alarm_id AND revision=NEW.revision AND source IN ('worker_command','worker_control');
  DELETE FROM activity_before_images WHERE entity_id=NEW.alarm_id AND revision=NEW.revision
    AND EXISTS(SELECT 1 FROM activity_mutations WHERE entity_id=NEW.alarm_id AND revision=NEW.revision);
END;

CREATE TRIGGER IF NOT EXISTS activity_control_command_insert AFTER INSERT ON control_commands BEGIN
  INSERT OR IGNORE INTO activity_mutations(event_id,command_id,entity_id,series_id,revision,happened_at,action,source,entity_kind,before_json,after_json,notes_changed)
  SELECT 'mutation:control:'||NEW.request_id,'control:'||NEW.request_id,a.alarm_id,a.series_id,NEW.revision,NEW.created_at,
    CASE NEW.operation WHEN 'set_policy' THEN 'urgency' WHEN 'cancel' THEN 'cancel' WHEN 'terminate_series' THEN 'cancel' WHEN 'skip_occurrence' THEN 'skip' WHEN 'reschedule_following' THEN 'move' ELSE 'edit' END,'worker_control',a.entity_kind,
    COALESCE((SELECT before_json FROM activity_before_images WHERE entity_id=a.alarm_id AND revision=NEW.revision),
      json_object('fire_at',a.fire_at,'display_timezone',a.display_timezone,'title',a.label,'alert_policy',a.alert_policy,'entity_kind',a.entity_kind,'recurring',CASE WHEN a.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN COALESCE(a.calendar_event_id,s.calendar_event_id) IS NULL THEN 0 ELSE 1 END,'canceled',a.canceled,'skipped',a.skipped)),
    json_object('fire_at',a.fire_at,'display_timezone',a.display_timezone,'title',a.label,'alert_policy',a.alert_policy,'entity_kind',a.entity_kind,'recurring',CASE WHEN a.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN COALESCE(a.calendar_event_id,s.calendar_event_id) IS NULL THEN 0 ELSE 1 END,'canceled',a.canceled,'skipped',a.skipped),
    CASE WHEN json_valid(NEW.payload_json) AND (json_type(NEW.payload_json,'$.notes') IS NOT NULL OR json_type(NEW.payload_json,'$.note_title') IS NOT NULL OR json_type(NEW.payload_json,'$.notes_preview') IS NOT NULL OR json_type(NEW.payload_json,'$.patch.notes') IS NOT NULL OR json_type(NEW.payload_json,'$.patch.note_title') IS NOT NULL OR json_type(NEW.payload_json,'$.patch.notes_preview') IS NOT NULL) THEN 1 ELSE 0 END
  FROM alarms a LEFT JOIN alarm_series s ON s.series_id=a.series_id WHERE a.alarm_id=NEW.entity_id;
END;

CREATE TRIGGER IF NOT EXISTS activity_series_command_insert AFTER INSERT ON series_commands BEGIN
  INSERT OR IGNORE INTO activity_mutations(event_id,command_id,entity_id,series_id,revision,happened_at,action,source,entity_kind,before_json,after_json)
  VALUES('mutation:series:'||NEW.request_id,'series:'||NEW.request_id,NEW.series_id,NEW.series_id,NEW.revision,NEW.created_at,
    CASE NEW.command_type WHEN 'disable' THEN 'cancel' WHEN 'create' THEN 'create' ELSE 'edit' END,
    'worker_series',NULL,
    CASE WHEN NEW.command_type='create' THEN NULL ELSE json_object('revision',NEW.revision-1,'recurring',1) END,
    json_object('revision',NEW.revision,'series_id',NEW.series_id,'recurring',1,'enabled',CASE WHEN NEW.command_type='disable' THEN 0 ELSE 1 END,'operation',NEW.command_type));
END;

-- Existing commands predate the detailed audit and deliberately receive no
-- guessed before/after values. The event remains visible with limited detail.
INSERT OR IGNORE INTO activity_mutations(event_id,command_id,entity_id,series_id,revision,happened_at,received_at,action,source,entity_kind,before_json,after_json)
SELECT 'mutation:alarm:'||c.command_id,'alarm:'||c.command_id,c.alarm_id,a.series_id,c.revision,c.created_at,c.created_at,
  CASE c.command_type WHEN 'cancel' THEN 'cancel' ELSE 'edit' END,'worker_command',a.entity_kind,NULL,NULL
FROM alarm_commands c LEFT JOIN alarms a ON a.alarm_id=c.alarm_id;
INSERT OR IGNORE INTO activity_mutations(event_id,command_id,entity_id,series_id,revision,happened_at,received_at,action,source,entity_kind,before_json,after_json,notes_changed)
SELECT 'mutation:control:'||c.request_id,'control:'||c.request_id,c.entity_id,a.series_id,c.revision,c.created_at,c.created_at,
  CASE c.operation WHEN 'set_policy' THEN 'urgency' WHEN 'cancel' THEN 'cancel' WHEN 'terminate_series' THEN 'cancel' WHEN 'skip_occurrence' THEN 'skip' ELSE 'edit' END,
  'worker_control',a.entity_kind,NULL,NULL,
  CASE WHEN json_valid(c.payload_json) AND (json_type(c.payload_json,'$.notes') IS NOT NULL OR json_type(c.payload_json,'$.note_title') IS NOT NULL OR json_type(c.payload_json,'$.notes_preview') IS NOT NULL OR json_type(c.payload_json,'$.patch.notes') IS NOT NULL OR json_type(c.payload_json,'$.patch.note_title') IS NOT NULL OR json_type(c.payload_json,'$.patch.notes_preview') IS NOT NULL) THEN 1 ELSE 0 END
FROM control_commands c LEFT JOIN alarms a ON a.alarm_id=c.entity_id;
INSERT OR IGNORE INTO activity_mutations(event_id,command_id,entity_id,series_id,revision,happened_at,received_at,action,source,entity_kind,before_json,after_json)
SELECT 'mutation:series:'||c.request_id,'series:'||c.request_id,c.series_id,c.series_id,c.revision,c.created_at,c.created_at,
  CASE c.command_type WHEN 'disable' THEN 'cancel' WHEN 'create' THEN 'create' ELSE 'edit' END,'worker_series',NULL,NULL,NULL
FROM series_commands c;
