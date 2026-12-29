-- Vision plugin runtime domain. Keep full keys under InnoDB's utf8mb4 index limit.
-- Runtime timestamps remain local ISO text, including fractional seconds.
CREATE TABLE IF NOT EXISTS tb_vision_orchestration (
    orchestration_id VARCHAR(96) PRIMARY KEY, owner_type VARCHAR(32) NOT NULL, owner_id VARCHAR(64) NOT NULL,
    organization_id VARCHAR(128), name VARCHAR(1024) NOT NULL, description TEXT, draft_revision INTEGER NOT NULL DEFAULT 0,
    published_revision_id VARCHAR(64), state VARCHAR(32) NOT NULL DEFAULT 'DRAFT', version INTEGER NOT NULL DEFAULT 0,
    create_time VARCHAR(40) NOT NULL, update_time VARCHAR(40) NOT NULL
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_orchestration_revision (
    revision_id VARCHAR(64) PRIMARY KEY, orchestration_id VARCHAR(96) NOT NULL, revision_no INTEGER NOT NULL,
    state VARCHAR(32) NOT NULL, graph_json LONGTEXT NOT NULL, compiled_plan_json LONGTEXT, graph_sha256 VARCHAR(64) NOT NULL,
    plan_sha256 VARCHAR(64), created_by VARCHAR(64), created_at VARCHAR(40) NOT NULL, published_at VARCHAR(40), revoked_at VARCHAR(40),
    version INTEGER NOT NULL DEFAULT 0, UNIQUE(orchestration_id, revision_no),
    INDEX idx_vision_revision_graph_sha (graph_sha256),
    INDEX idx_vision_revision_plan_sha (plan_sha256)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_plugin_contract (
    contract_id VARCHAR(64) PRIMARY KEY, site_key VARCHAR(128) NOT NULL, plugin_id VARCHAR(128) NOT NULL, plugin_version VARCHAR(128) NOT NULL,
    manifest_sha256 VARCHAR(64) NOT NULL, executor_type VARCHAR(32) NOT NULL, entrypoint VARCHAR(1024) NOT NULL, ports_json LONGTEXT NOT NULL,
    config_schema_json LONGTEXT, input_schema_json LONGTEXT, output_schema_json LONGTEXT, capabilities_json LONGTEXT,
    contract_sha256 VARCHAR(64) NOT NULL, created_at VARCHAR(40) NOT NULL,
    UNIQUE(site_key, plugin_id, plugin_version)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task (
    task_id VARCHAR(64) PRIMARY KEY, orchestration_id VARCHAR(96) NOT NULL, release_id VARCHAR(64) NOT NULL,
    release_sha256 VARCHAR(64) NOT NULL, plan_sha256 VARCHAR(64) NOT NULL, device_id VARCHAR(128) NOT NULL, channel_id VARCHAR(256) NOT NULL,
    device_name_snapshot TEXT, channel_name_snapshot TEXT, interval_seconds INTEGER NOT NULL DEFAULT 5,
    frame_ttl_seconds INTEGER NOT NULL DEFAULT 900, transition_retention VARCHAR(32) NOT NULL DEFAULT 'EVENT_EVIDENCE',
    latest_asset_id VARCHAR(64), latest_frame_at VARCHAR(40), last_frame_seq INTEGER NOT NULL DEFAULT 0,
    source_mode VARCHAR(32) NOT NULL, runtime_health VARCHAR(32) NOT NULL DEFAULT 'HEALTHY',
    consecutive_invalid_frames INTEGER NOT NULL DEFAULT 0, last_invalid_at VARCHAR(40), last_error_code VARCHAR(128),
    blocked_reason TEXT, fencing_token INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 0,
    create_time VARCHAR(40) NOT NULL, update_time VARCHAR(40) NOT NULL,
    INDEX idx_vision_pipeline_task_source (device_id, channel_id, update_time),
    INDEX idx_vision_pipeline_task_release (release_id, create_time)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_pipeline_state (
    state_id VARCHAR(64) PRIMARY KEY, task_id VARCHAR(64) NOT NULL, node_id VARCHAR(96) NOT NULL, state_key VARCHAR(128) NOT NULL,
    value_type VARCHAR(32) NOT NULL, value_json LONGTEXT NOT NULL, value_sha256 VARCHAR(64) NOT NULL,
    last_observed_at VARCHAR(40), last_transition_at VARCHAR(40), last_event_id VARCHAR(128), fencing_token INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 0, update_time VARCHAR(40) NOT NULL, UNIQUE(task_id, node_id, state_key)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_pipeline_checkpoint (
    checkpoint_id VARCHAR(64) PRIMARY KEY, task_id VARCHAR(64) NOT NULL, execution_id VARCHAR(64) NOT NULL, frame_id VARCHAR(128) NOT NULL,
    completed_node_id VARCHAR(96), image_asset_id VARCHAR(64), checkpoint_status VARCHAR(32) NOT NULL, input_sha256 VARCHAR(64),
    fencing_token INTEGER NOT NULL, version INTEGER NOT NULL DEFAULT 0, update_time VARCHAR(40) NOT NULL,
    UNIQUE(task_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_asset_retention_request (
    request_id VARCHAR(160) PRIMARY KEY, asset_id VARCHAR(64) NOT NULL, event_id VARCHAR(128) NOT NULL, task_id VARCHAR(64) NOT NULL,
    requested_policy VARCHAR(32) NOT NULL, grace_until VARCHAR(40) NOT NULL, status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0, next_retry_at VARCHAR(40), last_error TEXT, fencing_token INTEGER NOT NULL,
    version INTEGER NOT NULL DEFAULT 0, update_time VARCHAR(40) NOT NULL, UNIQUE(asset_id, event_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- A transition key contains task_id, node_id and the decimal state version separated by colons.
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_transition (
    transition_key VARCHAR(192) PRIMARY KEY, transition_digest VARCHAR(64) NOT NULL, event_id VARCHAR(128) NOT NULL,
    task_id VARCHAR(64) NOT NULL, fencing_token INTEGER NOT NULL, created_at VARCHAR(40) NOT NULL
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
