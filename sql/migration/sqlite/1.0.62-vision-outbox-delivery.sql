-- Delivery metadata extends the existing event_outbox without changing its cursor contract.
CREATE TABLE IF NOT EXISTS tb_vision_pipeline_outbox_delivery (
    event_cursor INTEGER PRIMARY KEY,
    status TEXT NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at TEXT,
    last_error TEXT,
    update_time TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_vision_pipeline_outbox_delivery_retry
    ON tb_vision_pipeline_outbox_delivery(status, next_retry_at, event_cursor);
