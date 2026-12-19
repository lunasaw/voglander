CREATE TABLE IF NOT EXISTS tb_recording_archive (
    segment_key VARCHAR(64) NOT NULL PRIMARY KEY,
    node_id VARCHAR(128) NOT NULL,
    node_pk BIGINT NOT NULL,
    device_id VARCHAR(128) NOT NULL,
    channel_id VARCHAR(256) NOT NULL,
    app VARCHAR(24) NOT NULL,
    stream VARCHAR(96) NOT NULL,
    day_name VARCHAR(10) NOT NULL,
    file_name VARCHAR(64) NOT NULL,
    started_at BIGINT NOT NULL,
    closed_at BIGINT NOT NULL,
    byte_count BIGINT NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    protected_until BIGINT NOT NULL DEFAULT 0,
    readers INTEGER NOT NULL DEFAULT 0,
    state VARCHAR(12) NOT NULL,
    CHECK (state IN ('ACTIVE', 'MISSING', 'DELETING', 'DELETED')),
    CHECK (closed_at > started_at AND byte_count > 0 AND readers >= 0),
    CHECK (app IN ('rtp', 'onvif-cloud', 'record-plan')),
    INDEX idx_recording_archive_source (node_id,device_id,channel_id,started_at,segment_key),
    INDEX idx_recording_archive_page (node_id,segment_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_recording_archive_scan (
    scan_key VARCHAR(64) NOT NULL PRIMARY KEY,
    completed INTEGER NOT NULL,
    CHECK (completed IN (0, 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
