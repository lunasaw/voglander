-- 1.0.53. Independent confirmed removal clocks. Apply after 1.0.52 while collection is stopped.
-- A time is negative evidence across scopes, never a timestamp for another sequence.
CREATE TABLE IF NOT EXISTS tb_event_subscription_clock (
    source_id           VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    sequence_scope      VARCHAR(128) NOT NULL CHECK (CHAR_LENGTH(sequence_scope) <= 128),
    confirmed_at        VARCHAR(30) NOT NULL CHECK (CHAR_LENGTH(confirmed_at) = 30),
    source_version      BIGINT NOT NULL CHECK (source_version >= 2),
    CONSTRAINT pk_subscription_clock PRIMARY KEY (source_id, sequence_scope),
    CONSTRAINT fk_subscription_clock_deletion FOREIGN KEY (source_id, sequence_scope)
        REFERENCES tb_event_subscription_deletion (source_id, sequence_scope)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- Copy only a known time from the exact version still present. Never infer an earlier lost clock.
INSERT INTO tb_event_subscription_clock (source_id, sequence_scope, confirmed_at, source_version)
SELECT d.source_id, d.sequence_scope, d.last_order_at, d.source_version
FROM tb_event_subscription_deletion d
LEFT JOIN tb_event_subscription_clock c ON c.source_id = d.source_id AND c.sequence_scope = d.sequence_scope
WHERE d.last_order_at IS NOT NULL AND c.source_id IS NULL;
