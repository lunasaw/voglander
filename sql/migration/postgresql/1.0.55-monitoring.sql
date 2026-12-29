CREATE TABLE IF NOT EXISTS tb_monitoring_metric_snapshot (
    id BIGSERIAL PRIMARY KEY,
    metric_key VARCHAR(64) NOT NULL,
    value DOUBLE PRECISION NULL,
    state VARCHAR(16) NOT NULL CHECK (state IN ('FRESH','PARTIAL','STALE','UNKNOWN','UNAVAILABLE')),
    observed_at BIGINT NOT NULL,
    delay_ms BIGINT NULL,
    source VARCHAR(32) NOT NULL,
    dimensions JSONB NOT NULL,
    reason VARCHAR(512) NULL,
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_monitoring_snapshot_metric_time ON tb_monitoring_metric_snapshot (metric_key, observed_at);
CREATE INDEX IF NOT EXISTS idx_monitoring_snapshot_created_at ON tb_monitoring_metric_snapshot (created_at);
