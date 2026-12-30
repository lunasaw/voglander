-- Explicit per-release camera assignments. Removing access never deletes task history.
CREATE TABLE IF NOT EXISTS tb_vision_template_grant (
    release_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT NOT NULL,
    device_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    channel_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    grant_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    can_use INTEGER NOT NULL CHECK (can_use IN (0, 1)),
    can_review INTEGER NOT NULL CHECK (can_review IN (0, 1)),
    PRIMARY KEY (release_id, user_id, device_id, channel_id)
);

-- Retries with different keys can legitimately reference the same active task.
CREATE TABLE IF NOT EXISTS tb_vision_template_request (
    user_id BIGINT NOT NULL,
    request_digest CHAR(64) NOT NULL,
    task_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    PRIMARY KEY (user_id, request_digest)
);
