-- MySQL 8.0.29+. Stop all tb_push_proxy writers until final verification succeeds.
-- DDL commits implicitly. Use the mysql client without --force so the first error stops execution.
SET @v25_table_valid = EXISTS (SELECT 1 FROM information_schema.tables
    WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND engine='InnoDB')
    AND (SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND column_name IN
            ('id','create_time','update_time','app','stream','dst_url','schema','status','online_status',
             'proxy_key','server_id','enabled','description','extend'))=14;
-- Preserve the full legacy ID and business keys. Prefix, partial-column and nonunique keys do not qualify.
SET @v25_legacy_primary_valid = EXISTS (
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND index_name='PRIMARY'
    GROUP BY index_name
    HAVING COUNT(*)=1 AND SUM(seq_in_index=1 AND column_name='id'
        AND non_unique=0 AND sub_part IS NULL AND index_type='BTREE')=1);
SET @v25_legacy_business_valid = EXISTS (
    SELECT 1 FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND index_name<>'PRIMARY'
    GROUP BY index_name
    HAVING COUNT(*)=2 AND SUM(non_unique=0 AND sub_part IS NULL AND index_type='BTREE' AND is_visible='YES'
        AND ((seq_in_index=1 AND column_name='app') OR (seq_in_index=2 AND column_name='stream')))=2)
    AND (SELECT COUNT(*) FROM information_schema.columns
        WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND column_name IN ('app','stream')
          AND is_nullable='NO' AND collation_name='utf8mb4_bin')=2;
SET @v25_column_count = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND column_name='insert_token');
SET @v25_pending = @v25_column_count=0 OR EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='tb_push_proxy'
      AND column_name='insert_token' AND is_nullable='YES');
SET @v25_column_valid = @v25_column_count=0 OR EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='tb_push_proxy'
      AND column_name='insert_token' AND column_type='char(32)' AND collation_name='ascii_bin' AND extra=''
      AND ((is_nullable='YES' AND column_default IS NULL) OR (is_nullable='NO' AND column_default='')));

SET @v25_index_count = (SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND index_name='uk_push_proxy_insert_token');
SET @v25_index_valid = EXISTS (SELECT 1 FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='tb_push_proxy' AND index_name='uk_push_proxy_insert_token'
      AND seq_in_index=1 AND column_name='insert_token' AND non_unique=0 AND sub_part IS NULL);

SET @v25_trigger_count = (SELECT COUNT(*) FROM information_schema.triggers
    WHERE trigger_schema=DATABASE() AND (
        (event_object_table='tb_push_proxy' AND action_timing='BEFORE' AND event_manipulation IN ('INSERT','UPDATE'))
        OR trigger_name IN ('trg_push_proxy_insert_token_insert','trg_push_proxy_insert_token_update')));
SET @v25_trigger_valid = (SELECT COUNT(*) FROM information_schema.triggers
    WHERE trigger_schema=DATABASE() AND event_object_table='tb_push_proxy' AND action_timing='BEFORE'
      AND ((trigger_name='trg_push_proxy_insert_token_insert' AND event_manipulation='INSERT'
        AND REGEXP_REPLACE(LOWER(action_statement), '[[:space:]]+', '') =
            'beginsetnew.insert_token=lower(hex(random_bytes(16)));end')
      OR (trigger_name='trg_push_proxy_insert_token_update' AND event_manipulation='UPDATE'
        AND REGEXP_REPLACE(LOWER(action_statement), '[[:space:]]+', '') =
            'beginifnot(old.insert_token<=>new.insert_token)thensignalsqlstate''45000''setmessage_text=''tb_push_proxy.insert_tokenisimmutable'';endif;end')));

SET @v25_shape_valid = @v25_table_valid AND @v25_legacy_primary_valid AND @v25_legacy_business_valid
    AND @v25_column_valid AND @v25_trigger_count=@v25_trigger_valid
    AND ((@v25_pending AND @v25_index_count=0 AND (@v25_column_count=1 OR @v25_trigger_count=0))
      OR (NOT @v25_pending AND @v25_index_count=1 AND @v25_index_valid AND @v25_trigger_valid=2));
SELECT IF(@v25_shape_valid, 'V25 structure recognized', 'V25 unexpected legacy key, column, index or trigger; stop and inspect') AS v25_preflight;
DO IF(@v25_shape_valid, 0, JSON_EXTRACT('invalid V25 schema', '$'));

SET @v25_ddl = IF(@v25_column_count=0,
    'ALTER TABLE tb_push_proxy ADD COLUMN insert_token CHAR(32) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL',
    'DO 0');
PREPARE v25_ddl FROM @v25_ddl;
EXECUTE v25_ddl;
DEALLOCATE PREPARE v25_ddl;

DELIMITER $$
CREATE TRIGGER IF NOT EXISTS trg_push_proxy_insert_token_insert
BEFORE INSERT ON tb_push_proxy FOR EACH ROW
BEGIN
    SET NEW.insert_token = LOWER(HEX(RANDOM_BYTES(16)));
END$$
DELIMITER ;

-- Explicitly retain the legacy ON UPDATE timestamp during backfill.
UPDATE tb_push_proxy SET insert_token=LOWER(HEX(RANDOM_BYTES(16))), update_time=update_time
WHERE insert_token IS NULL;

SET @v25_rows_valid = NOT EXISTS (
    SELECT 1 FROM tb_push_proxy WHERE insert_token IS NULL OR CHAR_LENGTH(insert_token) <> 32
      OR NOT REGEXP_LIKE(insert_token, '^[a-f0-9]{32}$', 'c'))
    AND NOT EXISTS (SELECT 1 FROM tb_push_proxy GROUP BY insert_token HAVING COUNT(*) > 1);
SELECT IF(@v25_rows_valid, 'V25 tokens verified', 'V25 invalid or duplicate tokens; stop and inspect') AS v25_backfill;
DO IF(@v25_rows_valid, 0, JSON_EXTRACT('invalid V25 tokens', '$'));

DELIMITER $$
CREATE TRIGGER IF NOT EXISTS trg_push_proxy_insert_token_update
BEFORE UPDATE ON tb_push_proxy FOR EACH ROW
BEGIN
    IF NOT (OLD.insert_token <=> NEW.insert_token) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'tb_push_proxy.insert_token is immutable';
    END IF;
END$$
DELIMITER ;

SET @v25_ddl = IF(@v25_pending,
    'ALTER TABLE tb_push_proxy MODIFY COLUMN insert_token CHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT '''',
     ADD UNIQUE KEY uk_push_proxy_insert_token (insert_token)',
    'DO 0');
PREPARE v25_ddl FROM @v25_ddl;
EXECUTE v25_ddl;
DEALLOCATE PREPARE v25_ddl;
