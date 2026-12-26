-- 1.0.54. Apply after 1.0.53 with collection stopped. Keep each trusted counter across scope changes.
CREATE TABLE IF NOT EXISTS tb_event_subscription_sequence (
    source_id           VARCHAR(32) NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    sequence_scope      VARCHAR(128) NOT NULL CHECK (
        CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128
        AND REGEXP_LIKE(sequence_scope, '[^[:space:]]', 'c') AND INSTR(sequence_scope, CHAR(0)) = 0
    ),
    last_sequence       VARCHAR(64) NOT NULL,
    CONSTRAINT pk_subscription_sequence PRIMARY KEY (source_id, sequence_scope),
    CONSTRAINT fk_subscription_sequence_source FOREIGN KEY (source_id)
        REFERENCES tb_event_source_state (source_id),
    CONSTRAINT ck_subscription_sequence_decimal CHECK (
        CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64
        AND NOT REGEXP_LIKE(last_sequence, '[^0-9]', 'c')
        AND (last_sequence = '0' OR last_sequence NOT LIKE '0%')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- Restore only still provable order. A historical completion may have left another active movement untouched.
-- Rank canonical decimal strings without narrowing them. Replays never overwrite an existing pair.
INSERT INTO tb_event_subscription_sequence (source_id, sequence_scope, last_sequence)
SELECT ranked.source_id, ranked.sequence_scope, ranked.last_sequence
FROM (
    SELECT source_id, sequence_scope, last_sequence,
           ROW_NUMBER() OVER (
               PARTITION BY source_id, sequence_scope
               ORDER BY CHAR_LENGTH(last_sequence) DESC, last_sequence COLLATE utf8mb4_0900_bin DESC
           ) AS ordinal
    FROM (
        SELECT source_id, sequence_scope, last_sequence
        FROM tb_event_source_state
        WHERE protocol = 'ONVIF' AND last_sequence IS NOT NULL
        UNION ALL
        SELECT source_id, sequence_scope, last_sequence
        FROM tb_event
        WHERE protocol = 'ONVIF' AND status IN ('ACTIVE', 'UNKNOWN') AND last_sequence IS NOT NULL
        UNION ALL
        SELECT d.source_id, d.sequence_scope, d.last_sequence
        FROM tb_event_subscription_deletion d
        JOIN tb_event_source_state s ON s.source_id = d.source_id
        WHERE s.protocol = 'ONVIF' AND d.last_sequence IS NOT NULL
    ) candidates
    WHERE CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128
      AND REGEXP_LIKE(sequence_scope, '[^[:space:]]', 'c') AND INSTR(sequence_scope, CHAR(0)) = 0
      AND CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64
      AND NOT REGEXP_LIKE(last_sequence, '[^0-9]', 'c')
      AND (last_sequence = '0' OR last_sequence NOT LIKE '0%')
) ranked
LEFT JOIN tb_event_subscription_sequence present
    ON present.source_id = ranked.source_id AND present.sequence_scope = ranked.sequence_scope
WHERE ranked.ordinal = 1 AND present.source_id IS NULL;
