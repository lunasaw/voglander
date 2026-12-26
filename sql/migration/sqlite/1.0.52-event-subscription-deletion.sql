-- 1.0.52. Apply after 1.0.51, before enabling system PullPoint collection.
-- Only the newest removal per property and sequence scope is retained. Empty scope is time-only.
CREATE TABLE IF NOT EXISTS tb_event_subscription_deletion (
    source_id           TEXT NOT NULL CHECK (length(source_id) = 32),
    sequence_scope      TEXT NOT NULL CHECK (length(sequence_scope) <= 128),
    last_sequence       TEXT,
    last_order_at       TEXT CHECK (last_order_at IS NULL OR length(last_order_at) = 30),
    source_version      BIGINT NOT NULL CHECK (source_version >= 2),
    CONSTRAINT pk_subscription_deletion PRIMARY KEY (source_id, sequence_scope),
    CONSTRAINT uq_subscription_deletion_version UNIQUE (source_id, source_version),
    CONSTRAINT fk_subscription_deletion_source FOREIGN KEY (source_id)
        REFERENCES tb_event_source_state (source_id),
    CONSTRAINT ck_subscription_deletion_order CHECK (
        (sequence_scope = '' AND last_sequence IS NULL AND last_order_at IS NOT NULL)
        OR (sequence_scope <> '' AND last_sequence IS NOT NULL AND length(last_sequence) BETWEEN 1 AND 64
            AND last_sequence NOT GLOB '*[^0-9]*'
            AND (last_sequence = '0' OR last_sequence NOT LIKE '0%'))
    )
);
