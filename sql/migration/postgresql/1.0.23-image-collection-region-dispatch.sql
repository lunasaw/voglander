-- Region rule evaluation and atomic per-slot links to existing image collection tasks.
CREATE TABLE IF NOT EXISTS tb_image_collection_region_evaluation (
    rule_id VARCHAR(36) NOT NULL PRIMARY KEY,
    evaluated_at_ms BIGINT NOT NULL,
    eligible SMALLINT NOT NULL
);
CREATE TABLE IF NOT EXISTS tb_image_collection_region_dispatch (
    rule_id VARCHAR(36) NOT NULL,
    device_id VARCHAR(256) NOT NULL,
    channel_id VARCHAR(256) NOT NULL,
    slot_ms BIGINT NOT NULL,
    rule_revision BIGINT NOT NULL,
    task_id VARCHAR(64) NULL UNIQUE,
    PRIMARY KEY (rule_id, device_id, channel_id, slot_ms)
);
