-- No cleanup/terminal permission is represented by this table.
CREATE TABLE IF NOT EXISTS tb_cascade_media_lifecycle (
    attempt_id VARCHAR(36) NOT NULL,
    leg VARCHAR(5) NOT NULL,
    owner_epoch VARCHAR(36) NOT NULL,
    phase VARCHAR(24) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (attempt_id, leg),
    FOREIGN KEY (attempt_id, leg) REFERENCES tb_cascade_attempt_fence (attempt_id, leg),
    CHECK (phase IN ('RESERVED', 'MUTATION_POSSIBLE', 'EVIDENCE_PENDING')),
    CHECK (revision >= 0)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
