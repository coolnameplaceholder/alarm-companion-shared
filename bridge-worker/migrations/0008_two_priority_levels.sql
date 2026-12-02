-- Collapse the former unassigned/three-level scale to the product's two-level
-- model without changing alert delivery, schedule identity, or revisions.
-- The preceding migration's 0/1 values become Normal and its 2/3 values become
-- High. Advance active revisions so a phone cannot retain stale same-revision
-- metadata after this canonical change.
UPDATE alarms
SET priority_level=CASE WHEN priority_level>=2 THEN 2 ELSE 1 END,
    revision=revision+1,
    updated_at=strftime('%Y-%m-%dT%H:%M:%fZ','now')
WHERE canceled=0;

UPDATE alarms
SET priority_level=CASE WHEN priority_level>=2 THEN 2 ELSE 1 END
WHERE canceled<>0;

UPDATE series_rules
SET spec_json=json_set(spec_json,'$.priority_level',CASE WHEN COALESCE(json_extract(spec_json,'$.priority_level'),1)>=2 THEN 2 ELSE 1 END);

UPDATE alarms
SET override_json=json_set(override_json,'$.priority_level',CASE WHEN COALESCE(json_extract(override_json,'$.priority_level'),1)>=2 THEN 2 ELSE 1 END)
WHERE override_json IS NOT NULL AND json_valid(override_json);
