-- 1.0.48 Event Platform Prerequisites (Device Perception Events V1.0) | PostgreSQL 17
-- Purely additive migration: generational device/channel registration identity, frozen device timezone,
-- and historical registration resource ACL.

CREATE TABLE IF NOT EXISTS tb_device_registration_identity (
    registration_id       VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(registration_id) = 32),
    site_id               VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    protocol              VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    device_id             VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    endpoint_fingerprint  VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(endpoint_fingerprint) = 64),
    time_zone             VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(time_zone) BETWEEN 1 AND 64),
    status                VARCHAR(12) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(status) BETWEEN 1 AND 12),
    active_slot           SMALLINT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END) STORED,
    auth_version          BIGINT NOT NULL DEFAULT 1,
    created_at            VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(created_at) = 30),
    updated_at            VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    retired_at            VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(retired_at) = 30),
    CONSTRAINT pk_dri PRIMARY KEY (registration_id),
    CONSTRAINT uq_dri_active UNIQUE (site_id, protocol, device_id, active_slot),
    CONSTRAINT uq_dri_binding UNIQUE (site_id, registration_id, protocol, device_id),
    CONSTRAINT ck_dri_protocol CHECK (protocol IN ('GB28181', 'ONVIF')),
    CONSTRAINT ck_dri_status CHECK (
        (status = 'ACTIVE' AND retired_at IS NULL)
        OR (status IN ('RETIRED', 'DELETED') AND retired_at IS NOT NULL)
    ),
    CONSTRAINT ck_dri_version CHECK (auth_version >= 1)
);
CREATE INDEX IF NOT EXISTS ix_dri_lookup ON tb_device_registration_identity (site_id, protocol, device_id, status);

CREATE TABLE IF NOT EXISTS tb_channel_registration_identity (
    channel_registration_id  VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(channel_registration_id) = 32),
    site_id                  VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    registration_id          VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(registration_id) = 32),
    protocol                 VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    device_id                VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    channel_id               VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(channel_id) BETWEEN 1 AND 64),
    channel_fingerprint      VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(channel_fingerprint) = 64),
    status                   VARCHAR(12) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(status) BETWEEN 1 AND 12),
    active_slot              SMALLINT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END) STORED,
    auth_version             BIGINT NOT NULL DEFAULT 1,
    created_at               VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(created_at) = 30),
    updated_at               VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    retired_at               VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(retired_at) = 30),
    CONSTRAINT pk_cri PRIMARY KEY (channel_registration_id),
    CONSTRAINT uq_cri_active UNIQUE (site_id, registration_id, channel_id, active_slot),
    CONSTRAINT fk_cri_device FOREIGN KEY (site_id, registration_id, protocol, device_id)
        REFERENCES tb_device_registration_identity (site_id, registration_id, protocol, device_id),
    CONSTRAINT ck_cri_protocol CHECK (protocol IN ('GB28181', 'ONVIF')),
    CONSTRAINT ck_cri_status CHECK (
        (status = 'ACTIVE' AND retired_at IS NULL)
        OR (status IN ('RETIRED', 'DELETED') AND retired_at IS NOT NULL)
    ),
    CONSTRAINT ck_cri_version CHECK (auth_version >= 1)
);
CREATE INDEX IF NOT EXISTS ix_cri_lookup ON tb_channel_registration_identity (site_id, registration_id, channel_id, status);
CREATE INDEX IF NOT EXISTS ix_cri_device ON tb_channel_registration_identity (site_id, protocol, device_id, channel_id, status);

CREATE TABLE IF NOT EXISTS tb_event_resource_acl (
    acl_id                    VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(acl_id) = 32),
    principal_type            VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(principal_type) BETWEEN 1 AND 8),
    principal_id              BIGINT NOT NULL,
    site_id                   VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    scope_type                VARCHAR(12) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(scope_type) BETWEEN 1 AND 12),
    registration_id           VARCHAR(32) COLLATE "C" CHECK (CHAR_LENGTH(registration_id) = 32),
    channel_registration_id   VARCHAR(32) COLLATE "C" CHECK (CHAR_LENGTH(channel_registration_id) = 32),
    registration_ref          VARCHAR(32) COLLATE "C" GENERATED ALWAYS AS (COALESCE(registration_id, '')) STORED,
    channel_registration_ref  VARCHAR(32) COLLATE "C" GENERATED ALWAYS AS (COALESCE(channel_registration_id, '')) STORED,
    effect                    VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(effect) BETWEEN 1 AND 8),
    created_at                VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(created_at) = 30),
    updated_at                VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    CONSTRAINT pk_era PRIMARY KEY (acl_id),
    CONSTRAINT uq_era_rule UNIQUE (principal_type, principal_id, site_id, scope_type, registration_ref, channel_registration_ref),
    CONSTRAINT ck_era_principal CHECK (principal_type IN ('USER', 'ROLE') AND principal_id >= 1),
    CONSTRAINT ck_era_effect CHECK (effect IN ('ALLOW', 'DENY')),
    CONSTRAINT ck_era_scope CHECK (
        (scope_type = 'SITE' AND registration_id IS NULL AND channel_registration_id IS NULL)
        OR (scope_type = 'DEVICE' AND registration_id IS NOT NULL AND channel_registration_id IS NULL)
        OR (scope_type = 'CHANNEL' AND registration_id IS NOT NULL AND channel_registration_id IS NOT NULL)
    )
);
CREATE INDEX IF NOT EXISTS ix_era_principal ON tb_event_resource_acl (site_id, principal_type, principal_id, scope_type);
CREATE INDEX IF NOT EXISTS ix_era_registration ON tb_event_resource_acl (site_id, registration_id, channel_registration_id);
