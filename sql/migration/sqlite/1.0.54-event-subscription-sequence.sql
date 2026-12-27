-- 1.0.54. Apply after 1.0.53 with collection stopped. Keep each trusted counter across scope changes.
CREATE TABLE IF NOT EXISTS tb_event_subscription_sequence (
    source_id           TEXT NOT NULL CHECK (length(source_id) = 32),
    sequence_scope      TEXT NOT NULL CHECK (
        length(sequence_scope) BETWEEN 1 AND 128
        AND trim(sequence_scope, char(9,10,11,12,13,32)) <> '' AND instr(sequence_scope, char(0)) = 0
    ),
    last_sequence       TEXT NOT NULL,
    CONSTRAINT pk_subscription_sequence PRIMARY KEY (source_id, sequence_scope),
    CONSTRAINT fk_subscription_sequence_source FOREIGN KEY (source_id)
        REFERENCES tb_event_source_state (source_id),
    CONSTRAINT ck_subscription_sequence_decimal CHECK (
        length(last_sequence) BETWEEN 1 AND 64
        AND instr(last_sequence, char(0)) = 0 AND last_sequence NOT GLOB '*[^0-9]*'
        AND (last_sequence = '0' OR last_sequence NOT LIKE '0%')
    )
) STRICT;

-- Restore only still provable order. A historical completion may have left another active movement untouched.
-- Rank canonical decimal strings without narrowing them. Replays never overwrite an existing pair.
INSERT INTO tb_event_subscription_sequence (source_id, sequence_scope, last_sequence)
SELECT ranked.source_id, ranked.sequence_scope, ranked.last_sequence
FROM (
    SELECT source_id, sequence_scope, last_sequence,
           ROW_NUMBER() OVER (
               PARTITION BY source_id, sequence_scope
               ORDER BY length(last_sequence) DESC, last_sequence COLLATE BINARY DESC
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
    WHERE length(sequence_scope) BETWEEN 1 AND 128
      AND trim(sequence_scope, char(9,10,11,12,13,32)) <> '' AND instr(sequence_scope, char(0)) = 0
      AND length(last_sequence) BETWEEN 1 AND 64
      AND instr(last_sequence, char(0)) = 0 AND last_sequence NOT GLOB '*[^0-9]*'
      AND (last_sequence = '0' OR last_sequence NOT LIKE '0%')
) ranked
LEFT JOIN tb_event_subscription_sequence present
    ON present.source_id = ranked.source_id AND present.sequence_scope = ranked.sequence_scope
WHERE ranked.ordinal = 1 AND present.source_id IS NULL;
