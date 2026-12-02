-- Capture only whether note presentation/body changed. Keep the body and title
-- out of Activity snapshots, including generic alarm updates from older clients.
ALTER TABLE activity_before_images ADD COLUMN notes_changed INTEGER NOT NULL DEFAULT 0 CHECK(notes_changed IN (0,1));

DROP TRIGGER IF EXISTS activity_capture_before_update;
CREATE TRIGGER activity_capture_before_update BEFORE UPDATE OF revision,fire_at,label,alert_policy,canceled,mode,notes,note_title,notes_preview,entity_kind,display_timezone,calendar_event_id ON alarms
WHEN OLD.revision<>NEW.revision OR OLD.fire_at<>NEW.fire_at OR OLD.label<>NEW.label OR OLD.alert_policy<>NEW.alert_policy OR OLD.canceled<>NEW.canceled OR OLD.mode<>NEW.mode OR OLD.notes IS NOT NEW.notes OR OLD.note_title IS NOT NEW.note_title OR OLD.notes_preview IS NOT NEW.notes_preview OR OLD.entity_kind<>NEW.entity_kind OR OLD.display_timezone<>NEW.display_timezone OR OLD.calendar_event_id IS NOT NEW.calendar_event_id
BEGIN
  DELETE FROM activity_before_images WHERE entity_id=OLD.alarm_id;
  INSERT OR REPLACE INTO activity_before_images(entity_id,revision,before_json,notes_changed)
  VALUES(OLD.alarm_id,NEW.revision,json_object('fire_at',OLD.fire_at,'display_timezone',OLD.display_timezone,'title',OLD.label,'alert_policy',OLD.alert_policy,'entity_kind',OLD.entity_kind,'recurring',CASE WHEN OLD.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN OLD.calendar_event_id IS NULL THEN 0 ELSE 1 END,'canceled',OLD.canceled,'skipped',OLD.skipped),
    CASE WHEN OLD.notes IS NOT NEW.notes OR OLD.note_title IS NOT NEW.note_title OR OLD.notes_preview IS NOT NEW.notes_preview THEN 1 ELSE 0 END);
END;

DROP TRIGGER IF EXISTS activity_alarm_command_insert;
CREATE TRIGGER activity_alarm_command_insert AFTER INSERT ON alarm_commands BEGIN
  INSERT OR IGNORE INTO activity_mutations(event_id,command_id,entity_id,series_id,revision,happened_at,action,source,entity_kind,before_json,after_json,notes_changed)
    SELECT 'mutation:alarm:'||NEW.command_id,'alarm:'||NEW.command_id,a.alarm_id,a.series_id,NEW.revision,NEW.created_at,
    CASE WHEN NEW.command_type='cancel' AND a.skipped=1 THEN 'skip' WHEN NEW.command_type='cancel' THEN 'cancel' WHEN NOT EXISTS(SELECT 1 FROM activity_before_images b WHERE b.entity_id=a.alarm_id AND b.revision=NEW.revision) THEN 'create'
      WHEN json_extract((SELECT before_json FROM activity_before_images b WHERE b.entity_id=a.alarm_id AND b.revision=NEW.revision),'$.fire_at')<>a.fire_at THEN 'move' ELSE 'edit' END,
    'worker_command',a.entity_kind,
    (SELECT before_json FROM activity_before_images WHERE entity_id=a.alarm_id AND revision=NEW.revision),
    json_object('fire_at',a.fire_at,'display_timezone',a.display_timezone,'title',a.label,'alert_policy',a.alert_policy,'entity_kind',a.entity_kind,'recurring',CASE WHEN a.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN a.calendar_event_id IS NULL THEN 0 ELSE 1 END,'canceled',a.canceled,'skipped',a.skipped),
    COALESCE((SELECT notes_changed FROM activity_before_images b WHERE b.entity_id=a.alarm_id AND b.revision=NEW.revision),0)
  FROM alarms a WHERE a.alarm_id=NEW.alarm_id;
END;

DROP TRIGGER IF EXISTS activity_alarm_command_after_update;
CREATE TRIGGER activity_alarm_command_after_update AFTER UPDATE ON alarms BEGIN
  UPDATE activity_mutations SET after_json=json_object('fire_at',NEW.fire_at,'display_timezone',NEW.display_timezone,'title',NEW.label,'alert_policy',NEW.alert_policy,'entity_kind',NEW.entity_kind,'recurring',CASE WHEN NEW.series_id IS NULL THEN 0 ELSE 1 END,'linked',CASE WHEN NEW.calendar_event_id IS NULL THEN 0 ELSE 1 END,'canceled',NEW.canceled,'skipped',NEW.skipped),
    notes_changed=CASE WHEN OLD.revision<>NEW.revision THEN CASE WHEN OLD.notes IS NOT NEW.notes OR OLD.note_title IS NOT NEW.note_title OR OLD.notes_preview IS NOT NEW.notes_preview THEN 1 ELSE 0 END ELSE notes_changed END
  WHERE entity_id=NEW.alarm_id AND revision=NEW.revision AND source IN ('worker_command','worker_control');
  DELETE FROM activity_before_images WHERE entity_id=NEW.alarm_id AND revision=NEW.revision
    AND EXISTS(SELECT 1 FROM activity_mutations WHERE entity_id=NEW.alarm_id AND revision=NEW.revision);
END;
