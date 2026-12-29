CREATE TABLE IF NOT EXISTS tb_vision_pipeline_outbox_delivery (
    event_cursor BIGINT PRIMARY KEY,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP NULL,
    last_error VARCHAR(512),
    update_time TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_vision_pipeline_outbox_delivery_retry
    ON tb_vision_pipeline_outbox_delivery(status, next_retry_at, event_cursor);
