-- Vision plugin runtime domain. Additive and safe to replay.
CREATE TABLE IF NOT EXISTS tb_vision_orchestration (
    orchestration_id VARCHAR(1024) PRIMARY KEY, owner_type VARCHAR(1024) NOT NULL, owner_id VARCHAR(1024) NOT NULL,
    organization_id VARCHAR(1024), name VARCHAR(1024) NOT NULL, description VARCHAR(1024), draft_revision INTEGER NOT NULL DEFAULT 0,
    published_revision_id VARCHAR(1024), state VARCHAR(1024) NOT NULL DEFAULT 'DRAFT', version INTEGER NOT NULL DEFAULT 0,
    create_time VARCHAR(1024) NOT NULL, update_time VARCHAR(1024) NOT NULL
);
CREATE TABLE IF NOT EXISTS tb_vision_orchestration_revision (
    revision_id VARCHAR(1024) PRIMARY KEY, orchestration_id VARCHAR(1024) NOT NULL, revision_no INTEGER NOT NULL,
    state VARCHAR(1024) NOT NULL, graph_json LONGTEXT NOT NULL, compiled_plan_json LONGTEXT, graph_sha256 VARCHAR(1024) NOT NULL,
    plan_sha256 VARCHAR(1024), created_by VARCHAR(1024), created_at VARCHAR(1024) NOT NULL, published_at VARCHAR(1024), revoked_at VARCHAR(1024),
    version INTEGER NOT NULL DEFAULT 0, UNIQUE(orchestration_id, revision_no)
);
CREATE INDEX IF NOT EXISTS idx_vision_revision_graph_sha ON tb_vision_orchestration_revision(graph_sha256);
CREATE INDEX IF NOT EXISTS idx_vision_revision_plan_sha ON tb_vision_orchestration_revision(plan_sha256);
CREATE TABLE IF NOT EXISTS tb_vision_plugin_contract (
    contract_id VARCHAR(1024) PRIMARY KEY, site_key VARCHAR(1024) NOT NULL, plugin_id VARCHAR(1024) NOT NULL, plugin_version VARCHAR(1024) NOT NULL,
    manifest_sha256 VARCHAR(1024) NOT NULL, executor_type VARCHAR(1024) NOT NULL, entrypoint VARCHAR(1024) NOT NULL, ports_json LONGTEXT NOT NULL,
    config_schema_json LONGTEXT, input_schema_json LONGTEXT, output_schema_json LONGTEXT, capabilities_json LONGTEXT,
    contract_sha256 VARCHAR(1024) NOT NULL, created_at VARCHAR(1024) NOT NULL,
    UNIQUE(site_key, plugin_id, plugin_version)
);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task (
    task_id VARCHAR(1024) PRIMARY KEY, orchestration_id VARCHAR(1024) NOT NULL, release_id VARCHAR(1024) NOT NULL,
    release_sha256 VARCHAR(1024) NOT NULL, plan_sha256 VARCHAR(1024) NOT NULL, device_id VARCHAR(1024) NOT NULL, channel_id VARCHAR(1024) NOT NULL,
    device_name_snapshot VARCHAR(1024), channel_name_snapshot VARCHAR(1024), interval_seconds INTEGER NOT NULL DEFAULT 5,
    frame_ttl_seconds INTEGER NOT NULL DEFAULT 900, transition_retention VARCHAR(1024) NOT NULL DEFAULT 'EVENT_EVIDENCE',
    latest_asset_id VARCHAR(1024), latest_frame_at VARCHAR(1024), last_frame_seq INTEGER NOT NULL DEFAULT 0,
    source_mode VARCHAR(1024) NOT NULL, runtime_health VARCHAR(1024) NOT NULL DEFAULT 'HEALTHY',
    consecutive_invalid_frames INTEGER NOT NULL DEFAULT 0, last_invalid_at VARCHAR(1024), last_error_code VARCHAR(1024),
    blocked_reason VARCHAR(1024), fencing_token INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 0,
    create_time VARCHAR(1024) NOT NULL, update_time VARCHAR(1024) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_vision_pipeline_task_source ON tb_vision_pipeline_task(device_id, channel_id, update_time);
CREATE INDEX IF NOT EXISTS idx_vision_pipeline_task_release ON tb_vision_pipeline_task(release_id, create_time);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_state (
    state_id VARCHAR(1024) PRIMARY KEY, task_id VARCHAR(1024) NOT NULL, node_id VARCHAR(1024) NOT NULL, state_key VARCHAR(1024) NOT NULL,
    value_type VARCHAR(1024) NOT NULL, value_json VARCHAR(1024) NOT NULL, value_sha256 VARCHAR(1024) NOT NULL,
    last_observed_at VARCHAR(1024), last_transition_at VARCHAR(1024), last_event_id VARCHAR(1024), fencing_token INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 0, update_time VARCHAR(1024) NOT NULL, UNIQUE(task_id, node_id, state_key)
);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_checkpoint (
    checkpoint_id VARCHAR(1024) PRIMARY KEY, task_id VARCHAR(1024) NOT NULL, execution_id VARCHAR(1024) NOT NULL, frame_id VARCHAR(1024) NOT NULL,
    completed_node_id VARCHAR(1024), image_asset_id VARCHAR(1024), checkpoint_status VARCHAR(1024) NOT NULL, input_sha256 VARCHAR(1024),
    fencing_token INTEGER NOT NULL, version INTEGER NOT NULL DEFAULT 0, update_time VARCHAR(1024) NOT NULL,
    UNIQUE(task_id)
);
CREATE TABLE IF NOT EXISTS tb_vision_asset_retention_request (
    request_id VARCHAR(1024) PRIMARY KEY, asset_id VARCHAR(1024) NOT NULL, event_id VARCHAR(1024) NOT NULL, task_id VARCHAR(1024) NOT NULL,
    requested_policy VARCHAR(1024) NOT NULL, grace_until VARCHAR(1024) NOT NULL, status VARCHAR(1024) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0, next_retry_at VARCHAR(1024), last_error VARCHAR(1024), fencing_token INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 0, update_time VARCHAR(1024) NOT NULL, UNIQUE(asset_id, event_id)
);
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_transition (
    transition_key VARCHAR(1024) PRIMARY KEY, transition_digest VARCHAR(1024) NOT NULL, event_id VARCHAR(1024) NOT NULL,
    task_id VARCHAR(1024) NOT NULL, fencing_token INTEGER NOT NULL, created_at VARCHAR(1024) NOT NULL
);
