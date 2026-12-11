CREATE TABLE IF NOT EXISTS tb_vision_plugin_event_sequence (
    counter_id INTEGER NOT NULL PRIMARY KEY,
    event_cursor BIGINT NOT NULL
);
INSERT INTO tb_vision_plugin_event_sequence(counter_id, event_cursor) VALUES (1, 0) ON CONFLICT (counter_id) DO NOTHING;
CREATE TABLE IF NOT EXISTS tb_vision_plugin_event_execution (
    site_key VARCHAR(128) NOT NULL,
    execution_id VARCHAR(128) NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    detector VARCHAR(100) NOT NULL,
    attempt BIGINT NOT NULL,
    lease_expires_at_ms BIGINT NOT NULL,
    active INTEGER NOT NULL,
    PRIMARY KEY (site_key, execution_id)
);
CREATE TABLE IF NOT EXISTS tb_vision_plugin_event (
    event_cursor BIGINT NOT NULL PRIMARY KEY,
    site_key VARCHAR(128) NOT NULL,
    execution_id VARCHAR(128) NOT NULL,
    task_id VARCHAR(128) NOT NULL,
    detector VARCHAR(100) NOT NULL,
    event_id VARCHAR(128) NOT NULL,
    accepted_attempt BIGINT NOT NULL,
    accepted_at_ms BIGINT NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    canonical_payload TEXT NOT NULL,
    UNIQUE (site_key, execution_id, event_id)
);
CREATE TABLE IF NOT EXISTS tb_vision_plugin_event_outbox (
    event_cursor BIGINT NOT NULL PRIMARY KEY,
    site_key VARCHAR(128) NOT NULL,
    FOREIGN KEY (event_cursor) REFERENCES tb_vision_plugin_event(event_cursor)
);
CREATE INDEX IF NOT EXISTS idx_vision_plugin_outbox_site_cursor ON tb_vision_plugin_event_outbox (site_key, event_cursor);
