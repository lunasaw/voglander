-- Loaded and verified by the additive migration chain, after the seven 1.0.39 tables.
CREATE TABLE IF NOT EXISTS tb_device_export (
    result_id VARCHAR(32) NOT NULL PRIMARY KEY,
    task_id VARCHAR(80) NOT NULL,
    execution_id VARCHAR(80) NOT NULL,
    attempt INTEGER NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    state VARCHAR(8) NOT NULL,
    row_count INTEGER NOT NULL,
    byte_count INTEGER NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    created_ms INTEGER NOT NULL,
    expires_ms INTEGER NOT NULL,
    content BLOB NOT NULL,
    CHECK (state IN ('STAGED', 'READY')),
    CHECK (attempt > 0 AND row_count >= 0 AND row_count <= 100000 AND expires_ms > created_ms),
    CHECK (byte_count >= 1 AND byte_count <= 8388608 AND length(content) = byte_count AND length(sha256) = 64)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_device_export_attempt ON tb_device_export (task_id, execution_id, attempt);
CREATE INDEX IF NOT EXISTS idx_device_export_expiry ON tb_device_export (expires_ms, result_id);
