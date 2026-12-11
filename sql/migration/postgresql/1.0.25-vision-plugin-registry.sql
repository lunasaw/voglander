-- Feature-gated control-plane inventory. The registry does not contain credentials, stream URLs or ZIP bytes.
CREATE TABLE IF NOT EXISTS tb_vision_plugin_version (
    site_key VARCHAR(96) NOT NULL,
    plugin_id VARCHAR(96) NOT NULL,
    plugin_version VARCHAR(32) NOT NULL,
    zip_sha256 VARCHAR(64) NOT NULL,
    manifest_sha256 VARCHAR(64) NOT NULL,
    runtime_profiles VARCHAR(600) NOT NULL,
    request_key VARCHAR(96) NOT NULL,
    upload_ref VARCHAR(96) NOT NULL,
    lifecycle_state VARCHAR(20) NOT NULL CHECK (lifecycle_state IN ('UPLOADED','VERIFIED','BUILT','SELF_TESTED','APPROVED','PUBLISHED','REVOKED')),
    revision BIGINT NOT NULL CHECK (revision >= 0),
    updated_epoch_ms BIGINT NOT NULL,
    evidence_sha256 VARCHAR(64),
    image_set VARCHAR(1380),
    PRIMARY KEY (site_key, plugin_id, plugin_version),
    UNIQUE (site_key, request_key)
);
