-- 1.0.52. Apply after 1.0.51, before enabling system PullPoint collection.
-- Only the newest removal per property and sequence scope is retained. Empty scope is time-only.
CREATE TABLE IF NOT EXISTS tb_event_subscription_deletion (
    source_id           VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    sequence_scope      VARCHAR(128) NOT NULL CHECK (CHAR_LENGTH(sequence_scope) <= 128),
    last_sequence       VARCHAR(64),
    last_order_at       VARCHAR(30) CHECK (last_order_at IS NULL OR CHAR_LENGTH(last_order_at) = 30),
    source_version      BIGINT NOT NULL CHECK (source_version >= 2),
    CONSTRAINT pk_subscription_deletion PRIMARY KEY (source_id, sequence_scope),
    CONSTRAINT uq_subscription_deletion_version UNIQUE (source_id, source_version),
    CONSTRAINT fk_subscription_deletion_source FOREIGN KEY (source_id)
        REFERENCES tb_event_source_state (source_id),
    CONSTRAINT ck_subscription_deletion_order CHECK (
        (sequence_scope = '' AND last_sequence IS NULL AND last_order_at IS NOT NULL)
        OR (sequence_scope <> '' AND last_sequence IS NOT NULL AND CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64
            AND REGEXP_LIKE(last_sequence, '^[0-9]+$', 'c')
            AND (last_sequence = '0' OR last_sequence NOT LIKE '0%'))
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
