CREATE TABLE IF NOT EXISTS tb_vision_pipeline_outbox_delivery (
    event_cursor BIGINT PRIMARY KEY,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    attempt_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at TIMESTAMP NULL,
    last_error VARCHAR(512),
    update_time TIMESTAMP NOT NULL,
    INDEX idx_vision_pipeline_outbox_delivery_retry (status, next_retry_at, event_cursor)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- The previous script could commit the table before the separate index statement failed.
-- Only skip an exact match. A conflicting index of the same name must stop the migration.
SET @vision_retry_ddl = (
    SELECT IF(COUNT(*) = 3 AND SUM(non_unique = 1 AND sub_part IS NULL AND is_visible = 'YES'
        AND index_type = 'BTREE' AND collation = 'A'
        AND column_name = ELT(seq_in_index, 'status', 'next_retry_at', 'event_cursor')) = 3,
        'DO 0',
        'ALTER TABLE tb_vision_pipeline_outbox_delivery ADD INDEX idx_vision_pipeline_outbox_delivery_retry (status, next_retry_at, event_cursor)')
    FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'tb_vision_pipeline_outbox_delivery'
      AND index_name = 'idx_vision_pipeline_outbox_delivery_retry'
);
PREPARE vision_retry_index FROM @vision_retry_ddl;
EXECUTE vision_retry_index;
DEALLOCATE PREPARE vision_retry_index;
