-- One durable source assignment per plan. Device tokens use exact, case-sensitive matching.
CREATE TABLE IF NOT EXISTS tb_recording_plan (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 1,
    protocol VARCHAR(12) NOT NULL,
    device_id VARCHAR(128) NOT NULL,
    channel_id VARCHAR(256) NOT NULL,
    zone_id VARCHAR(80) NOT NULL,
    weekdays VARCHAR(13) NOT NULL,
    start_at VARCHAR(5) NOT NULL,
    end_at VARCHAR(5) NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    run_state VARCHAR(16) NOT NULL DEFAULT 'STOPPED',
    run_id VARCHAR(32),
    owner_token VARCHAR(32),
    lease_until BIGINT NOT NULL DEFAULT 0,
    next_due BIGINT NOT NULL DEFAULT 0,
    INDEX idx_recording_plan_due(next_due, id),
    UNIQUE (protocol, device_id, channel_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_recording_run (
    run_id VARCHAR(32) PRIMARY KEY,
    plan_id BIGINT NOT NULL,
    started_at BIGINT NOT NULL,
    live_id VARCHAR(160),
    acquisition VARCHAR(128),
    node_id VARCHAR(128),
    node_pk BIGINT,
    stream_name VARCHAR(80) UNIQUE,
    proxy_owned INTEGER NOT NULL DEFAULT 0,
    closed_at BIGINT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
