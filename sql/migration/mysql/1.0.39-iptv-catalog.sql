-- IPTV metadata only. Apply as an additive migration after the base application schema.

-- MySQL DDL commits implicitly. Stop on the first error and inspect partial installs.
SET @iptv_existing = (SELECT COUNT(*) FROM information_schema.tables
    WHERE table_schema=DATABASE() AND table_name IN (
        'tb_iptv_channel',
        'tb_iptv_category',
        'tb_iptv_country',
        'tb_iptv_language',
        'tb_iptv_channel_category',
        'tb_iptv_channel_language',
        'tb_iptv_sync_log'));
SET @iptv_ready = @iptv_existing IN (0,7) AND
    (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()
        AND table_name IN ('tb_biz_task','tb_biz_task_execution') AND engine='InnoDB')=2;
SELECT 'missing task schema or incomplete IPTV migration' AS migration_error WHERE NOT @iptv_ready;
DO IF(@iptv_ready, 0, JSON_EXTRACT('invalid IPTV schema', '$'));

CREATE TABLE IF NOT EXISTS tb_iptv_channel (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    channel_id VARCHAR(191) NOT NULL,
    name VARCHAR(512) NOT NULL,
    logo VARCHAR(2048),
    country_code VARCHAR(16) NOT NULL,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CHECK (length(channel_id)>0 AND length(name)>0 AND length(country_code)>0),
    UNIQUE INDEX uk_iptv_channel (channel_id),
    INDEX idx_iptv_country_channel (country_code, channel_id),
    INDEX idx_iptv_channel_page (create_time, id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_iptv_category (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    category_id VARCHAR(96) NOT NULL,
    name VARCHAR(512) NOT NULL,
    CHECK (length(category_id)>0 AND length(name)>0),
    UNIQUE INDEX uk_iptv_category (category_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_iptv_language (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    language_code VARCHAR(16) NOT NULL,
    name VARCHAR(512) NOT NULL,
    CHECK (length(language_code)>0 AND length(name)>0),
    UNIQUE INDEX uk_iptv_language (language_code)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_iptv_country (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    country_code VARCHAR(16) NOT NULL,
    name VARCHAR(512) NOT NULL,
    CHECK (length(country_code)>0 AND length(name)>0),
    UNIQUE INDEX uk_iptv_country (country_code)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- Keep upstream codes that are not yet present in the independent dictionaries.

CREATE TABLE IF NOT EXISTS tb_iptv_channel_category (
    channel_id VARCHAR(191) NOT NULL,
    category_id VARCHAR(96) NOT NULL,
    PRIMARY KEY (channel_id, category_id),
    INDEX idx_iptv_category_channel (category_id, channel_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_iptv_channel_language (
    channel_id VARCHAR(191) NOT NULL,
    language_code VARCHAR(16) NOT NULL,
    PRIMARY KEY (channel_id, language_code),
    INDEX idx_iptv_language_channel (language_code, channel_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- A unique non-null active_slot serializes acceptance even after the Redis token expires.

CREATE TABLE IF NOT EXISTS tb_iptv_sync_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id VARCHAR(80) NOT NULL,
    execution_id VARCHAR(80) NOT NULL,
    sync_type VARCHAR(16) NOT NULL,
    trigger_type VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    start_time DATETIME(3) NOT NULL,
    end_time DATETIME(3),
    scheduled_for DATETIME(3),
    active_slot INTEGER,
    added_count INTEGER NOT NULL DEFAULT 0,
    updated_count INTEGER NOT NULL DEFAULT 0,
    skipped_count INTEGER NOT NULL DEFAULT 0,
    error_message VARCHAR(256),
    sync_details TEXT,
    revision INTEGER NOT NULL DEFAULT 0,
    CHECK (sync_type IN ('FULL','INCREMENTAL')),
    CHECK (trigger_type IN ('MANUAL','SCHEDULED')),
    CHECK ((status='RUNNING' AND active_slot IS NOT NULL AND active_slot=1 AND end_time IS NULL)
        OR (status IN ('SUCCESS','FAILED') AND active_slot IS NULL AND end_time IS NOT NULL)),
    UNIQUE INDEX uk_iptv_active (active_slot),
    UNIQUE INDEX uk_iptv_task (task_id),
    UNIQUE INDEX uk_iptv_execution (execution_id),
    UNIQUE INDEX uk_iptv_schedule (scheduled_for),
    INDEX idx_iptv_sync_page (start_time, id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- A re-run never repairs a malformed installation or accepts a case-insensitive ID.
SET @iptv_shape = (SELECT count(*) FROM (
        SELECT table_name, GROUP_CONCAT(CONCAT(column_name, ':', column_type, IF(is_nullable='YES', '?', '!')) ORDER BY ordinal_position) AS cols
        FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name LIKE 'tb\_iptv\_%'
        GROUP BY table_name
    ) c WHERE (table_name='tb_iptv_channel' AND cols='id:bigint!,channel_id:varchar(191)!,name:varchar(512)!,logo:varchar(2048)?,country_code:varchar(16)!,create_time:datetime(3)!,update_time:datetime(3)!') OR
            (table_name='tb_iptv_category' AND cols='id:bigint!,category_id:varchar(96)!,name:varchar(512)!') OR
            (table_name='tb_iptv_language' AND cols='id:bigint!,language_code:varchar(16)!,name:varchar(512)!') OR
            (table_name='tb_iptv_country' AND cols='id:bigint!,country_code:varchar(16)!,name:varchar(512)!') OR
            (table_name='tb_iptv_channel_category' AND cols='channel_id:varchar(191)!,category_id:varchar(96)!') OR
            (table_name='tb_iptv_channel_language' AND cols='channel_id:varchar(191)!,language_code:varchar(16)!') OR
            (table_name='tb_iptv_sync_log' AND cols='id:bigint!,task_id:varchar(80)!,execution_id:varchar(80)!,sync_type:varchar(16)!,trigger_type:varchar(16)!,status:varchar(16)!,start_time:datetime(3)!,end_time:datetime(3)?,scheduled_for:datetime(3)?,active_slot:int?,added_count:int!,updated_count:int!,skipped_count:int!,error_message:varchar(256)?,sync_details:text?,revision:int!'))=7
    AND (SELECT count(*) FROM information_schema.tables WHERE table_schema=DATABASE()
         AND table_name IN ('tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country','tb_iptv_channel_category','tb_iptv_channel_language','tb_iptv_sync_log')
         AND engine='InnoDB' AND table_collation='utf8mb4_bin')=7
    AND (SELECT count(*) FROM information_schema.columns WHERE table_schema=DATABASE()
         AND table_name IN ('tb_iptv_channel','tb_iptv_channel_category','tb_iptv_channel_language')
         AND column_name='channel_id' AND collation_name='utf8mb4_bin' AND is_nullable='NO')=3
    AND (SELECT count(*) FROM information_schema.columns WHERE table_schema=DATABASE()
         AND table_name IN ('tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country','tb_iptv_channel_category','tb_iptv_channel_language','tb_iptv_sync_log') AND column_name='id'
         AND column_key='PRI' AND extra='auto_increment')=5
    AND (SELECT count(*) FROM information_schema.columns WHERE table_schema=DATABASE()
         AND table_name='tb_iptv_sync_log' AND column_name IN ('added_count','updated_count','skipped_count','revision')
         AND column_default='0')=4
    -- Compare each enforced CHECK by table and canonical expression, independent of generated names.
    -- MySQL records the creating session's charset on ASCII enum literals and may escape quotes.
    -- Normalize introducers at literal boundaries only. Preserve text, case and every operator.
    AND (SELECT count(*)=7 AND count(DISTINCT CASE
         WHEN tbl='tb_iptv_category' AND expr='((length(`category_id`) > 0) and (length(`name`) > 0))' THEN 1
         WHEN tbl='tb_iptv_channel' AND expr='((length(`channel_id`) > 0) and (length(`name`) > 0) and (length(`country_code`) > 0))' THEN 2
         WHEN tbl='tb_iptv_country' AND expr='((length(`country_code`) > 0) and (length(`name`) > 0))' THEN 3
         WHEN tbl='tb_iptv_language' AND expr='((length(`language_code`) > 0) and (length(`name`) > 0))' THEN 4
         WHEN tbl='tb_iptv_sync_log' AND expr='(`sync_type` in (''FULL'',''INCREMENTAL''))' THEN 5
         WHEN tbl='tb_iptv_sync_log' AND expr='(`trigger_type` in (''MANUAL'',''SCHEDULED''))' THEN 6
         WHEN tbl='tb_iptv_sync_log' AND expr='(((`status` = ''RUNNING'') and (`active_slot` is not null) and (`active_slot` = 1) and (`end_time` is null)) or ((`status` in (''SUCCESS'',''FAILED'')) and (`active_slot` is null) and (`end_time` is not null)))' THEN 7
         END)=7
     FROM (
         SELECT t.table_name AS tbl,
                CAST(REGEXP_REPLACE(
                    REPLACE(c.check_clause, CONCAT(CHAR(92),CHAR(39)), CHAR(39)),
                    '(?<=[(, ])_(utf8mb[34]|latin1|ascii)(?='')', ''
                ) AS BINARY) AS expr
         FROM information_schema.table_constraints t
         JOIN information_schema.check_constraints c
           ON c.constraint_schema=t.constraint_schema AND c.constraint_name=t.constraint_name
         WHERE t.table_schema=DATABASE() AND t.table_name IN ('tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country','tb_iptv_channel_category','tb_iptv_channel_language','tb_iptv_sync_log')
           AND t.constraint_type='CHECK' AND t.enforced='YES'
     ) checks)
    AND (SELECT count(*) FROM (
        SELECT table_name, index_name, non_unique, GROUP_CONCAT(column_name ORDER BY seq_in_index) AS cols
        FROM information_schema.statistics WHERE table_schema=DATABASE() AND table_name LIKE 'tb\_iptv\_%'
          AND is_visible='YES' AND index_type='BTREE' AND sub_part IS NULL
        GROUP BY table_name, index_name, non_unique
    ) i WHERE (table_name IN ('tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country','tb_iptv_sync_log')
                AND index_name='PRIMARY' AND cols='id' AND non_unique=0) OR
            (table_name='tb_iptv_channel' AND index_name='uk_iptv_channel' AND cols='channel_id' AND non_unique=0) OR
            (table_name='tb_iptv_channel' AND index_name='idx_iptv_country_channel' AND cols='country_code,channel_id' AND non_unique=1) OR
            (table_name='tb_iptv_channel' AND index_name='idx_iptv_channel_page' AND cols='create_time,id' AND non_unique=1) OR
            (table_name='tb_iptv_category' AND index_name='uk_iptv_category' AND cols='category_id' AND non_unique=0) OR
            (table_name='tb_iptv_language' AND index_name='uk_iptv_language' AND cols='language_code' AND non_unique=0) OR
            (table_name='tb_iptv_country' AND index_name='uk_iptv_country' AND cols='country_code' AND non_unique=0) OR
            (table_name='tb_iptv_channel_category' AND index_name='idx_iptv_category_channel' AND cols='category_id,channel_id' AND non_unique=1) OR
            (table_name='tb_iptv_channel_category' AND index_name='PRIMARY' AND cols='channel_id,category_id' AND non_unique=0) OR
            (table_name='tb_iptv_channel_language' AND index_name='idx_iptv_language_channel' AND cols='language_code,channel_id' AND non_unique=1) OR
            (table_name='tb_iptv_channel_language' AND index_name='PRIMARY' AND cols='channel_id,language_code' AND non_unique=0) OR
            (table_name='tb_iptv_sync_log' AND index_name='uk_iptv_active' AND cols='active_slot' AND non_unique=0) OR
            (table_name='tb_iptv_sync_log' AND index_name='uk_iptv_task' AND cols='task_id' AND non_unique=0) OR
            (table_name='tb_iptv_sync_log' AND index_name='uk_iptv_execution' AND cols='execution_id' AND non_unique=0) OR
            (table_name='tb_iptv_sync_log' AND index_name='uk_iptv_schedule' AND cols='scheduled_for' AND non_unique=0) OR
            (table_name='tb_iptv_sync_log' AND index_name='idx_iptv_sync_page' AND cols='start_time,id' AND non_unique=1))=20;
SELECT 'unexpected IPTV column, default, check constraint or index shape' AS migration_error WHERE NOT @iptv_shape;
DO IF(@iptv_shape, 0, JSON_EXTRACT('invalid IPTV schema', '$'));
