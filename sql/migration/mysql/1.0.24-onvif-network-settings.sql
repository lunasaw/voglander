-- ONVIF network policy only. Empty policy denies all; existing deployments have no new row.
CREATE TABLE IF NOT EXISTS tb_onvif_network_setting (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    allowed_subnets VARCHAR(1024) NOT NULL,
    discovery_enabled SMALLINT NOT NULL CHECK (discovery_enabled IN (0, 1)),
    revision BIGINT NOT NULL CHECK (revision > 0),
    updated_epoch_ms BIGINT NOT NULL
);
