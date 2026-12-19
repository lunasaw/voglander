-- IPTV metadata only. Apply as an additive migration after the base application schema.

CREATE TABLE IF NOT EXISTS tb_iptv_channel (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    channel_id VARCHAR(191) NOT NULL,
    name VARCHAR(512) NOT NULL,
    logo VARCHAR(2048),
    country_code VARCHAR(16) NOT NULL,
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (length(channel_id)>0 AND length(name)>0 AND length(country_code)>0)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_channel ON tb_iptv_channel (channel_id);
CREATE INDEX IF NOT EXISTS idx_iptv_country_channel ON tb_iptv_channel (country_code, channel_id);
CREATE INDEX IF NOT EXISTS idx_iptv_channel_page ON tb_iptv_channel (create_time, id);

CREATE TABLE IF NOT EXISTS tb_iptv_category (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    category_id VARCHAR(96) NOT NULL,
    name VARCHAR(512) NOT NULL,
    CHECK (length(category_id)>0 AND length(name)>0)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_category ON tb_iptv_category (category_id);

CREATE TABLE IF NOT EXISTS tb_iptv_language (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    language_code VARCHAR(16) NOT NULL,
    name VARCHAR(512) NOT NULL,
    CHECK (length(language_code)>0 AND length(name)>0)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_language ON tb_iptv_language (language_code);

CREATE TABLE IF NOT EXISTS tb_iptv_country (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    country_code VARCHAR(16) NOT NULL,
    name VARCHAR(512) NOT NULL,
    CHECK (length(country_code)>0 AND length(name)>0)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_country ON tb_iptv_country (country_code);

-- Keep upstream codes that are not yet present in the independent dictionaries.

CREATE TABLE IF NOT EXISTS tb_iptv_channel_category (
    channel_id VARCHAR(191) NOT NULL,
    category_id VARCHAR(96) NOT NULL,
    PRIMARY KEY (channel_id, category_id)
);
CREATE INDEX IF NOT EXISTS idx_iptv_category_channel ON tb_iptv_channel_category (category_id, channel_id);

CREATE TABLE IF NOT EXISTS tb_iptv_channel_language (
    channel_id VARCHAR(191) NOT NULL,
    language_code VARCHAR(16) NOT NULL,
    PRIMARY KEY (channel_id, language_code)
);
CREATE INDEX IF NOT EXISTS idx_iptv_language_channel ON tb_iptv_channel_language (language_code, channel_id);

-- A unique non-null active_slot serializes acceptance even after the Redis token expires.

CREATE TABLE IF NOT EXISTS tb_iptv_sync_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    task_id VARCHAR(80) NOT NULL,
    execution_id VARCHAR(80) NOT NULL,
    sync_type VARCHAR(16) NOT NULL,
    trigger_type VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    start_time DATETIME NOT NULL,
    end_time DATETIME,
    scheduled_for DATETIME,
    active_slot INTEGER,
    added_count INTEGER NOT NULL DEFAULT 0,
    updated_count INTEGER NOT NULL DEFAULT 0,
    skipped_count INTEGER NOT NULL DEFAULT 0,
    error_message VARCHAR(256),
    sync_details TEXT,
    revision INTEGER NOT NULL DEFAULT 0,
    CHECK (sync_type IN ('FULL','INCREMENTAL')),
    CHECK (trigger_type IN ('MANUAL','SCHEDULED')),
    CHECK ((status='RUNNING' AND active_slot IS NOT NULL AND active_slot=1 AND end_time IS NULL)
        OR (status IN ('SUCCESS','FAILED') AND active_slot IS NULL AND end_time IS NOT NULL))
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_active ON tb_iptv_sync_log (active_slot);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_task ON tb_iptv_sync_log (task_id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_execution ON tb_iptv_sync_log (execution_id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_iptv_schedule ON tb_iptv_sync_log (scheduled_for);
CREATE INDEX IF NOT EXISTS idx_iptv_sync_page ON tb_iptv_sync_log (start_time, id);
