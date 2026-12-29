CREATE TABLE IF NOT EXISTS tb_monitoring_metric_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    metric_key VARCHAR(64) NOT NULL,
    value DOUBLE NULL,
    state VARCHAR(16) NOT NULL,
    observed_at BIGINT NOT NULL,
    delay_ms BIGINT NULL,
    source VARCHAR(32) NOT NULL,
    dimensions JSON NOT NULL,
    reason VARCHAR(512) NULL,
    created_at DATETIME NOT NULL,
    CONSTRAINT ck_monitoring_snapshot_state CHECK (state IN ('FRESH','PARTIAL','STALE','UNKNOWN','UNAVAILABLE')),
    INDEX idx_monitoring_snapshot_metric_time (metric_key, observed_at),
    INDEX idx_monitoring_snapshot_created_at (created_at)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
