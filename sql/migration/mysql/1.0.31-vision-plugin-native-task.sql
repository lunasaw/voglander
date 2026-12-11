CREATE TABLE IF NOT EXISTS tb_vision_plugin_task_binding (
    site_key VARCHAR(128) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    owner_id BIGINT NOT NULL,
    plugin_id VARCHAR(100) NOT NULL,
    plugin_version VARCHAR(100) NOT NULL,
    bundle_sha256 VARCHAR(64) NOT NULL,
    profile_id VARCHAR(64) NOT NULL,
    detector VARCHAR(100) NOT NULL,
    PRIMARY KEY (site_key, task_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
