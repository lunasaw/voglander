-- Private immutable evidence metadata. No direct file/download API and no auto-registration.
CREATE TABLE IF NOT EXISTS tb_vision_clip_archive (
    event_cursor BIGINT NOT NULL PRIMARY KEY,
    site_key VARCHAR(128) NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    execution_id VARCHAR(128) NOT NULL,
    event_id VARCHAR(128) NOT NULL,
    object_id VARCHAR(64) NOT NULL UNIQUE,
    storage_key VARCHAR(200) NOT NULL UNIQUE,
    object_sha256 VARCHAR(64) NOT NULL,
    media_type VARCHAR(32) NOT NULL,
    byte_length INTEGER NOT NULL,
    recording_start_ms BIGINT NOT NULL,
    offset_ms BIGINT NOT NULL,
    duration_ms BIGINT NOT NULL,
    retain_until_ms BIGINT NOT NULL,
    grant_until_ms BIGINT NOT NULL DEFAULT 0,
    revision BIGINT NOT NULL DEFAULT 1,
    revoked_at_ms BIGINT,
    CHECK (byte_length BETWEEN 12 AND 33554432),
    CHECK (offset_ms >= 0 AND duration_ms > offset_ms AND duration_ms <= 120000),
    CHECK (media_type IN ('video/mp4','video/webm')),
    CHECK (revision >= 1)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
