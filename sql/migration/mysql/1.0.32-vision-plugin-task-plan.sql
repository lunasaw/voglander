-- Private held plans only. Do not expose or dispatch through the legacy global business-task inventory.
CREATE TABLE IF NOT EXISTS tb_vision_plugin_task_plan (
    site_key VARCHAR(96) NOT NULL,
    owner_id BIGINT NOT NULL,
    plan_id VARCHAR(64) NOT NULL,
    request_key_sha256 VARCHAR(64) NOT NULL,
    request_sha256 VARCHAR(64) NOT NULL,
    title VARCHAR(80) NOT NULL,
    plugin_id VARCHAR(96) NOT NULL,
    plugin_version VARCHAR(32) NOT NULL,
    zip_sha256 VARCHAR(64) NOT NULL,
    manifest_sha256 VARCHAR(64) NOT NULL,
    worker_report_sha256 VARCHAR(64) NOT NULL,
    image_sha256 VARCHAR(64) NOT NULL,
    profile_id VARCHAR(48) NOT NULL,
    detector VARCHAR(100) NOT NULL,
    region_code VARCHAR(6),
    region_version VARCHAR(96),
    region_label VARCHAR(255),
    created_at_ms BIGINT NOT NULL,
    PRIMARY KEY (site_key, plan_id),
    UNIQUE (site_key, owner_id, request_key_sha256),
    INDEX idx_vision_plan_owner_created (site_key, owner_id, created_at_ms, plan_id),
    CHECK (owner_id > 0),
    CHECK ((region_code IS NULL AND region_version IS NULL AND region_label IS NULL)
        OR (region_code IS NOT NULL AND region_version IS NOT NULL AND region_label IS NOT NULL))
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
