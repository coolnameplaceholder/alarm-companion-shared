-- Priority is now explicitly unassigned (0) or one of three user-selected levels.
-- The former default (2) was not explicit user intent, so it becomes unassigned.
UPDATE alarms
SET priority_level = CASE priority_level
  WHEN 4 THEN 3
  WHEN 3 THEN 2
  WHEN 2 THEN 0
  ELSE priority_level
END;

UPDATE series_rules
SET spec_json = json_set(
  spec_json,
  '$.priority_level',
  CASE json_extract(spec_json, '$.priority_level')
    WHEN 4 THEN 3
    WHEN 3 THEN 2
    WHEN 2 THEN 0
    ELSE json_extract(spec_json, '$.priority_level')
  END
)
WHERE json_type(spec_json, '$.priority_level') = 'integer';

UPDATE alarms
SET override_json = json_set(
  override_json,
  '$.priority_level',
  CASE json_extract(override_json, '$.priority_level')
    WHEN 4 THEN 3
    WHEN 3 THEN 2
    WHEN 2 THEN 0
    ELSE json_extract(override_json, '$.priority_level')
  END
)
WHERE override_json IS NOT NULL
  AND json_type(override_json, '$.priority_level') = 'integer';
