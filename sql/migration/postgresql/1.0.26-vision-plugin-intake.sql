-- Private, bounded bundle intake; the table does not store paths, bytes or worker credentials.
CREATE TABLE IF NOT EXISTS tb_vision_plugin_intake (
    site_key VARCHAR(96) NOT NULL,
    slot SMALLINT NOT NULL CHECK (slot BETWEEN 1 AND 8),
    ticket VARCHAR(32) NOT NULL,
    intake_state VARCHAR(16) NOT NULL CHECK (intake_state IN ('RECEIVING','QUARANTINED','ACCEPTED')),
    compressed_bytes BIGINT NOT NULL CHECK (compressed_bytes BETWEEN 1 AND 67108864),
    zip_sha256 VARCHAR(64),
    manifest_sha256 VARCHAR(64),
    plugin_id VARCHAR(96),
    plugin_version VARCHAR(32),
    runtime_profiles VARCHAR(600),
    receipt_until_ms BIGINT,
    created_epoch_ms BIGINT NOT NULL,
    PRIMARY KEY (site_key, slot),
    UNIQUE (site_key, ticket)
);
