-- System monitoring metric snapshots. Values remain nullable to preserve source failures.
CREATE TABLE IF NOT EXISTS tb_monitoring_metric_snapshot (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    metric_key VARCHAR(64) NOT NULL,
    value REAL,
    state VARCHAR(16) NOT NULL,
    observed_at BIGINT NOT NULL,
    delay_ms BIGINT,
    source VARCHAR(32) NOT NULL,
    dimensions TEXT NOT NULL,
    reason VARCHAR(512),
    created_at DATETIME NOT NULL,
    CHECK (state IN ('FRESH', 'PARTIAL', 'STALE', 'UNKNOWN', 'UNAVAILABLE'))
);
CREATE INDEX IF NOT EXISTS idx_monitoring_snapshot_metric_time
    ON tb_monitoring_metric_snapshot (metric_key, observed_at);
CREATE INDEX IF NOT EXISTS idx_monitoring_snapshot_created_at
    ON tb_monitoring_metric_snapshot (created_at);
