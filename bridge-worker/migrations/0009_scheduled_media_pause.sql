PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS scheduled_actions (
    action_id TEXT PRIMARY KEY NOT NULL,
    revision INTEGER NOT NULL CHECK(revision > 0),
    action_type TEXT NOT NULL CHECK(action_type IN ('pause_media')),
    execute_at TEXT NOT NULL,
    execute_at_epoch_ms INTEGER NOT NULL,
    expires_at TEXT NOT NULL,
    expires_at_epoch_ms INTEGER NOT NULL,
    canceled INTEGER NOT NULL DEFAULT 0 CHECK(canceled IN (0,1)),
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    canceled_at TEXT
);

CREATE TABLE IF NOT EXISTS scheduled_action_commands (
    command_id TEXT PRIMARY KEY NOT NULL,
    request_id TEXT NOT NULL UNIQUE,
    action_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    command_type TEXT NOT NULL CHECK(command_type IN ('schedule','cancel')),
    created_at TEXT NOT NULL,
    FOREIGN KEY(action_id) REFERENCES scheduled_actions(action_id)
);

CREATE TABLE IF NOT EXISTS scheduled_action_history (
    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
    action_id TEXT NOT NULL,
    revision INTEGER NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('pending','executed','cancelled','failed','expired')),
    observed_at TEXT NOT NULL,
    acknowledgement_id TEXT UNIQUE,
    result_code TEXT,
    result_detail TEXT,
    FOREIGN KEY(action_id) REFERENCES scheduled_actions(action_id)
);

CREATE INDEX IF NOT EXISTS idx_scheduled_actions_due ON scheduled_actions(canceled, execute_at_epoch_ms);
CREATE INDEX IF NOT EXISTS idx_scheduled_action_history_action ON scheduled_action_history(action_id, sequence DESC);
