CREATE TABLE IF NOT EXISTS tb_onvif_credential_rule (
    id VARCHAR(32) PRIMARY KEY,
    label VARCHAR(80) NOT NULL,
    node_id VARCHAR(96) NOT NULL,
    cidr VARCHAR(32) NOT NULL,
    vendor VARCHAR(128) NOT NULL,
    sealed_account VARCHAR(4096) NOT NULL,
    sealed_password VARCHAR(4096) NOT NULL,
    CONSTRAINT uq_onvif_credential_scope UNIQUE (node_id, cidr, vendor)
);
CREATE TABLE IF NOT EXISTS tb_onvif_credential_trust (
    camera_id VARCHAR(36) PRIMARY KEY,
    node_id VARCHAR(96) NOT NULL,
    endpoint VARCHAR(512) NOT NULL,
    vendor VARCHAR(128) NOT NULL,
    serial_number VARCHAR(256) NOT NULL
);
