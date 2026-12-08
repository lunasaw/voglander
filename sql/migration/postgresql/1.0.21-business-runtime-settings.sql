-- Runtime business preferences only; no credentials, seed rows, drops, or implicit data changes.
CREATE TABLE IF NOT EXISTS tb_business_setting_kv (
    setting_key VARCHAR(64) PRIMARY KEY,
    boolean_value SMALLINT NOT NULL CHECK (boolean_value IN (0, 1)),
    revision BIGINT NOT NULL CHECK (revision > 0),
    updated_epoch_ms BIGINT NOT NULL
);
