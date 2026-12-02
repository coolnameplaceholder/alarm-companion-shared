-- Context definitions and one-device causal receipts. No timed row conversion.
CREATE TABLE conditional_places(place_id TEXT PRIMARY KEY,alias TEXT NOT NULL UNIQUE,revision INTEGER NOT NULL CHECK(revision>0),definition_json TEXT NOT NULL,updated_at TEXT NOT NULL);
CREATE TABLE conditional_place_versions(place_id TEXT NOT NULL,revision INTEGER NOT NULL,definition_json TEXT NOT NULL,PRIMARY KEY(place_id,revision));
CREATE TABLE conditional_plans(plan_id TEXT PRIMARY KEY,revision INTEGER NOT NULL CHECK(revision>0),definition_json TEXT NOT NULL,definition_hash TEXT NOT NULL,device_id TEXT NOT NULL,grant_id TEXT NOT NULL UNIQUE,canceled INTEGER NOT NULL DEFAULT 0,consumed INTEGER NOT NULL DEFAULT 0,activation_id TEXT,created_at TEXT NOT NULL,updated_at TEXT NOT NULL);
CREATE TABLE conditional_versions(plan_id TEXT NOT NULL,revision INTEGER NOT NULL,definition_json TEXT NOT NULL,definition_hash TEXT NOT NULL,canceled INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(plan_id,revision));
CREATE TABLE conditional_grants(grant_id TEXT PRIMARY KEY,plan_id TEXT NOT NULL UNIQUE,device_id TEXT NOT NULL,applied_revision INTEGER NOT NULL DEFAULT 0,applied_canceled INTEGER NOT NULL DEFAULT 0,device_sequence INTEGER NOT NULL DEFAULT 0);
CREATE TABLE conditional_commands(request_id TEXT PRIMARY KEY,operation TEXT NOT NULL,payload_json TEXT NOT NULL,entity_id TEXT NOT NULL,response_json TEXT NOT NULL);
CREATE TABLE conditional_events(plan_id TEXT NOT NULL,device_sequence INTEGER NOT NULL,grant_id TEXT NOT NULL,revision INTEGER NOT NULL,kind TEXT NOT NULL,payload_json TEXT NOT NULL,observed_at TEXT NOT NULL,received_at TEXT NOT NULL,PRIMARY KEY(plan_id,device_sequence));
CREATE TABLE conditional_activations(plan_id TEXT PRIMARY KEY,activation_id TEXT NOT NULL UNIQUE,receipt_json TEXT NOT NULL,execution_mode TEXT NOT NULL CHECK(execution_mode IN('dry_run','live')));
CREATE INDEX idx_conditional_device ON conditional_plans(device_id,updated_at,plan_id);
CREATE INDEX idx_conditional_event_time ON conditional_events(observed_at,plan_id);
-- A bounded transaction guard prevents partial multi-plan place edits.
CREATE TABLE conditional_transaction_guard(id INTEGER PRIMARY KEY CHECK(id=1),valid INTEGER NOT NULL CHECK(valid=1));
