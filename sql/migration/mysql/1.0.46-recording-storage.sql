-- Policy follows the exact registered node and archive mount generation.
CREATE TABLE IF NOT EXISTS tb_recording_storage (
    binding_key VARCHAR(64) PRIMARY KEY NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    revision BIGINT NOT NULL,
    retention_days INTEGER NOT NULL,
    enabled INTEGER NOT NULL,
    next_due BIGINT NOT NULL DEFAULT 0,
    scan_after VARCHAR(64) NOT NULL DEFAULT '',
    last_slot BIGINT NOT NULL DEFAULT 0,
    owner_token VARCHAR(32),
    lease_until BIGINT NOT NULL DEFAULT 0,
    pending_key VARCHAR(64),
    run_revision BIGINT NOT NULL DEFAULT 0,
    run_state VARCHAR(16) NOT NULL DEFAULT 'IDLE',
    deleted_count BIGINT NOT NULL DEFAULT 0,
    deleted_bytes BIGINT NOT NULL DEFAULT 0,
    failed_count BIGINT NOT NULL DEFAULT 0,
    INDEX idx_recording_storage_due(enabled, next_due, binding_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
