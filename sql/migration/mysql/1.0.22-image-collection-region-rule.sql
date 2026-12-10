-- Durable region rule definitions only. No media jobs, permissions, or example rules are seeded.
CREATE TABLE IF NOT EXISTS tb_image_collection_region_rule (
    rule_id VARCHAR(36) NOT NULL PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    idempotency_hash CHAR(64) NOT NULL,
    task_name VARCHAR(160) NOT NULL,
    region_code CHAR(6) NOT NULL,
    region_version VARCHAR(32) NOT NULL,
    region_path TEXT NOT NULL,
    interval_seconds INTEGER NOT NULL,
    enabled SMALLINT NOT NULL,
    revision BIGINT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    UNIQUE (owner_id, idempotency_hash)
);
