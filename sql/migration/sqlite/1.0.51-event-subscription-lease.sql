-- 1.0.51. Apply after the 1.0.48 identity and 1.0.49 source migrations.
-- One row per registered device. Retain the row on release so epochs cannot be reused.
CREATE TABLE IF NOT EXISTS tb_event_subscription_lease (
    site_id             TEXT NOT NULL CHECK (length(site_id) BETWEEN 1 AND 128),
    registration_id     TEXT NOT NULL CHECK (length(registration_id) = 32),
    protocol            TEXT NOT NULL CHECK (protocol = 'ONVIF'),
    device_id           TEXT NOT NULL CHECK (length(device_id) BETWEEN 1 AND 64),
    holder_node_id      TEXT NOT NULL CHECK (length(holder_node_id) BETWEEN 1 AND 128),
    subscription_epoch  BIGINT NOT NULL CHECK (subscription_epoch >= 1),
    lease_version       BIGINT NOT NULL CHECK (lease_version >= 1),
    auth_version        BIGINT NOT NULL CHECK (auth_version >= 1),
    lease_until         TEXT NOT NULL CHECK (length(lease_until) = 30),
    lease_state         TEXT NOT NULL,
    topic_mask          SMALLINT NOT NULL,
    policy_digest       TEXT NOT NULL CHECK (length(policy_digest) = 64),
    gap_reason          TEXT,
    updated_at          TEXT NOT NULL CHECK (length(updated_at) = 30),
    CONSTRAINT pk_subscription_lease PRIMARY KEY (site_id, registration_id),
    CONSTRAINT fk_subscription_device FOREIGN KEY (site_id, registration_id, protocol, device_id)
        REFERENCES tb_device_registration_identity (site_id, registration_id, protocol, device_id),
    CONSTRAINT ck_subscription_state CHECK (
        (lease_state = 'ACTIVE' AND topic_mask IN (1, 2, 3) AND gap_reason IS NULL)
        OR (lease_state IN ('STARTING', 'RELEASED') AND topic_mask = 0 AND gap_reason IS NULL)
        OR (lease_state = 'GAPPING' AND topic_mask = 0 AND gap_reason IS NOT NULL
            AND gap_reason IN ('OFFLINE', 'SUBSCRIPTION_LOST', 'OBSERVATION_GAP'))
    )
);

CREATE INDEX IF NOT EXISTS ix_subscription_recovery ON tb_event_subscription_lease (site_id, lease_until, registration_id);
