-- MySQL 8.4. Run in batch mode without --force. Do not replace a conflicting table.
SET @device_export_ready = (SELECT COUNT(*) FROM information_schema.tables
    WHERE table_schema=DATABASE() AND engine='InnoDB' AND table_name IN (
        'tb_device','tb_biz_task','tb_biz_task_execution','tb_biz_task_event',
        'tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country',
        'tb_iptv_channel_category','tb_iptv_channel_language','tb_iptv_sync_log'))=11;
DO IF(@device_export_ready, 0, JSON_EXTRACT('missing device, task or 1.0.39 schema', '$'));

CREATE TABLE IF NOT EXISTS tb_device_export (
    result_id VARCHAR(32) NOT NULL PRIMARY KEY,
    task_id VARCHAR(80) NOT NULL,
    execution_id VARCHAR(80) NOT NULL,
    attempt INT NOT NULL,
    owner_id VARCHAR(64) NOT NULL,
    state VARCHAR(8) NOT NULL,
    row_count INT NOT NULL,
    byte_count INT NOT NULL,
    sha256 VARCHAR(64) NOT NULL,
    created_ms BIGINT NOT NULL,
    expires_ms BIGINT NOT NULL,
    content LONGBLOB NOT NULL,
    CONSTRAINT ck_device_export_state CHECK (state IN ('STAGED', 'READY')),
    CONSTRAINT ck_device_export_generation CHECK (attempt > 0 AND row_count >= 0 AND row_count <= 100000 AND expires_ms > created_ms),
    CONSTRAINT ck_device_export_content CHECK (byte_count >= 1 AND byte_count <= 8388608 AND length(content) = byte_count AND length(sha256) = 64),
    UNIQUE INDEX uk_device_export_attempt (task_id, execution_id, attempt),
    INDEX idx_device_export_expiry (expires_ms, result_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

SET @device_export_valid =
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='tb_device_export'
        AND engine='InnoDB' AND table_collation='utf8mb4_bin')=1
    AND (SELECT COUNT(*)=12 AND SUM(is_nullable <> 'NO' OR extra <> '' OR column_default IS NOT NULL
        OR (collation_name IS NOT NULL AND collation_name <> 'utf8mb4_bin'))=0
        AND GROUP_CONCAT(CONCAT(column_name, ':', column_type) ORDER BY ordinal_position)=
        'result_id:varchar(32),task_id:varchar(80),execution_id:varchar(80),attempt:int,owner_id:varchar(64),state:varchar(8),row_count:int,byte_count:int,sha256:varchar(64),created_ms:bigint,expires_ms:bigint,content:longblob'
        FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='tb_device_export')
    AND (SELECT COUNT(*)=6 AND SUM(sub_part IS NOT NULL OR is_visible <> 'YES' OR index_type <> 'BTREE')=0
        AND GROUP_CONCAT(IF(index_name='PRIMARY' AND non_unique=0,column_name,NULL) ORDER BY seq_in_index)='result_id'
        AND GROUP_CONCAT(IF(index_name='uk_device_export_attempt' AND non_unique=0,column_name,NULL) ORDER BY seq_in_index)='task_id,execution_id,attempt'
        AND GROUP_CONCAT(IF(index_name='idx_device_export_expiry' AND non_unique=1,column_name,NULL) ORDER BY seq_in_index)='expires_ms,result_id'
        FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name='tb_device_export')
    AND (SELECT COUNT(*)=3 AND COUNT(DISTINCT CASE
            WHEN expr='(`state` in (''STAGED'',''READY''))' THEN 1
            WHEN expr='((`attempt` > 0) and (`row_count` >= 0) and (`row_count` <= 100000) and (`expires_ms` > `created_ms`))' THEN 2
            WHEN expr='((`byte_count` >= 1) and (`byte_count` <= 8388608) and (length(`content`) = `byte_count`) and (length(`sha256`) = 64))' THEN 3
            END)=3
        FROM (
            SELECT CAST(REGEXP_REPLACE(
                    REPLACE(c.check_clause, CONCAT(CHAR(92),CHAR(39)), CHAR(39)),
                    '(?<=[(, ])_(utf8mb[34]|latin1|ascii)(?='')', ''
                ) AS BINARY) AS expr
            FROM information_schema.table_constraints t
            JOIN information_schema.check_constraints c
              ON c.constraint_schema=t.constraint_schema AND c.constraint_name=t.constraint_name
            WHERE t.table_schema=DATABASE() AND t.table_name='tb_device_export'
                AND t.constraint_type='CHECK' AND t.enforced='YES'
        ) checks);
DO IF(@device_export_valid, 0, JSON_EXTRACT('incompatible device export schema', '$'));
