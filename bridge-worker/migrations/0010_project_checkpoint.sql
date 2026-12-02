-- Owner-published, bounded, non-authoritative project checkpoint.
-- Runtime alarm desired state remains exclusively in the existing tables.
CREATE TABLE IF NOT EXISTS project_checkpoint (
  singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
  published_at TEXT NOT NULL,
  source_commit TEXT NOT NULL,
  branch TEXT NOT NULL,
  checkpoint_json TEXT NOT NULL CHECK(length(checkpoint_json) <= 16384)
);
