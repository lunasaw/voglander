-- Vision plugin runtime domain. Additive and safe to replay.
CREATE TABLE IF NOT EXISTS tb_vision_orchestration (
    orchestration_id TEXT PRIMARY KEY, owner_type TEXT NOT NULL, owner_id TEXT NOT NULL,
    organization_id TEXT, name TEXT NOT NULL, description TEXT, draft_revision INTEGER NOT NULL DEFAULT 0,
    published_revision_id TEXT, state TEXT NOT NULL DEFAULT 'DRAFT', version INTEGER NOT NULL DEFAULT 0,
    create_time TEXT NOT NULL, update_time TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS tb_vision_orchestration_revision (
    revision_id TEXT PRIMARY KEY, orchestration_id TEXT NOT NULL, revision_no INTEGER NOT NULL,
    state TEXT NOT NULL, graph_json TEXT NOT NULL, compiled_plan_json TEXT, graph_sha256 TEXT NOT NULL,
    plan_sha256 TEXT, created_by TEXT, created_at TEXT NOT NULL, published_at TEXT, revoked_at TEXT,
    version INTEGER NOT NULL DEFAULT 0, UNIQUE(orchestration_id, revision_no)
);
CREATE INDEX IF NOT EXISTS idx_vision_revision_graph_sha ON tb_vision_orchestration_revision(graph_sha256);
CREATE INDEX IF NOT EXISTS idx_vision_revision_plan_sha ON tb_vision_orchestration_revision(plan_sha256);
CREATE TABLE IF NOT EXISTS tb_vision_plugin_contract (
    contract_id TEXT PRIMARY KEY, site_key TEXT NOT NULL, plugin_id TEXT NOT NULL, plugin_version TEXT NOT NULL,
    manifest_sha256 TEXT NOT NULL, executor_type TEXT NOT NULL, entrypoint TEXT NOT NULL, ports_json TEXT NOT NULL,
    config_schema_json TEXT, input_schema_json TEXT, output_schema_json TEXT, capabilities_json TEXT,
    contract_sha256 TEXT NOT NULL, created_at TEXT NOT NULL,
    UNIQUE(site_key, plugin_id, plugin_version)
);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task (
    task_id TEXT PRIMARY KEY, orchestration_id TEXT NOT NULL, release_id TEXT NOT NULL,
    release_sha256 TEXT NOT NULL, plan_sha256 TEXT NOT NULL, device_id TEXT NOT NULL, channel_id TEXT NOT NULL,
    device_name_snapshot TEXT, channel_name_snapshot TEXT, interval_seconds INTEGER NOT NULL DEFAULT 5,
    frame_ttl_seconds INTEGER NOT NULL DEFAULT 900, transition_retention TEXT NOT NULL DEFAULT 'EVENT_EVIDENCE',
    latest_asset_id TEXT, latest_frame_at TEXT, last_frame_seq INTEGER NOT NULL DEFAULT 0,
    source_mode TEXT NOT NULL, runtime_health TEXT NOT NULL DEFAULT 'HEALTHY',
    consecutive_invalid_frames INTEGER NOT NULL DEFAULT 0, last_invalid_at TEXT, last_error_code TEXT,
    blocked_reason TEXT, fencing_token INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 0,
    create_time TEXT NOT NULL, update_time TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_vision_pipeline_task_source ON tb_vision_pipeline_task(device_id, channel_id, update_time);
CREATE INDEX IF NOT EXISTS idx_vision_pipeline_task_release ON tb_vision_pipeline_task(release_id, create_time);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_state (
    state_id TEXT PRIMARY KEY, task_id TEXT NOT NULL, node_id TEXT NOT NULL, state_key TEXT NOT NULL,
    value_type TEXT NOT NULL, value_json TEXT NOT NULL, value_sha256 TEXT NOT NULL,
    last_observed_at TEXT, last_transition_at TEXT, last_event_id TEXT, fencing_token INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 0, update_time TEXT NOT NULL, UNIQUE(task_id, node_id, state_key)
);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_checkpoint (
    checkpoint_id TEXT PRIMARY KEY, task_id TEXT NOT NULL, execution_id TEXT NOT NULL, frame_id TEXT NOT NULL,
    completed_node_id TEXT, image_asset_id TEXT, checkpoint_status TEXT NOT NULL, input_sha256 TEXT,
    fencing_token INTEGER NOT NULL, version INTEGER NOT NULL DEFAULT 0, update_time TEXT NOT NULL,
    UNIQUE(task_id)
);
CREATE TABLE IF NOT EXISTS tb_vision_asset_retention_request (
    request_id TEXT PRIMARY KEY, asset_id TEXT NOT NULL, event_id TEXT NOT NULL, task_id TEXT NOT NULL,
    requested_policy TEXT NOT NULL, grace_until TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0, next_retry_at TEXT, last_error TEXT, fencing_token INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 0, update_time TEXT NOT NULL, UNIQUE(asset_id, event_id)
);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_transition (
    transition_key TEXT PRIMARY KEY, transition_digest TEXT NOT NULL, event_id TEXT NOT NULL,
    task_id TEXT NOT NULL, fencing_token INTEGER NOT NULL, created_at TEXT NOT NULL
);
