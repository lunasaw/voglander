-- IPTV metadata only. Apply as an additive migration after the base application schema.

-- Run with psql -X -1 -v ON_ERROR_STOP=1 in the application schema.
DO $iptv$
BEGIN
    IF (SELECT count(*) FROM information_schema.tables WHERE table_schema=current_schema()
        AND table_name IN ('tb_biz_task','tb_biz_task_execution') AND table_type='BASE TABLE') <> 2 OR
        (SELECT count(*) FROM information_schema.tables WHERE table_schema=current_schema() AND table_name IN (
        'tb_iptv_channel',
        'tb_iptv_category',
        'tb_iptv_country',
        'tb_iptv_language',
        'tb_iptv_channel_category',
        'tb_iptv_channel_language',
        'tb_iptv_sync_log')) NOT IN (0,7) THEN
        RAISE EXCEPTION 'missing task schema or incomplete IPTV migration';
    END IF;
END
$iptv$;

-- Never repair or rewrite existing objects during a repeated migration.
DO $create_iptv$
BEGIN
    IF to_regclass('tb_iptv_channel') IS NULL THEN
        CREATE TABLE tb_iptv_channel (
            id BIGSERIAL PRIMARY KEY,
            channel_id VARCHAR(191) NOT NULL,
            name VARCHAR(512) NOT NULL,
            logo VARCHAR(2048),
            country_code VARCHAR(16) NOT NULL,
            create_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
            update_time TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
            CHECK (length(channel_id)>0 AND length(name)>0 AND length(country_code)>0)
        );
        CREATE UNIQUE INDEX uk_iptv_channel ON tb_iptv_channel (channel_id);
        CREATE INDEX idx_iptv_country_channel ON tb_iptv_channel (country_code, channel_id);
        CREATE INDEX idx_iptv_channel_page ON tb_iptv_channel (create_time, id);

        CREATE TABLE tb_iptv_category (
            id BIGSERIAL PRIMARY KEY,
            category_id VARCHAR(96) NOT NULL,
            name VARCHAR(512) NOT NULL,
            CHECK (length(category_id)>0 AND length(name)>0)
        );
        CREATE UNIQUE INDEX uk_iptv_category ON tb_iptv_category (category_id);

        CREATE TABLE tb_iptv_language (
            id BIGSERIAL PRIMARY KEY,
            language_code VARCHAR(16) NOT NULL,
            name VARCHAR(512) NOT NULL,
            CHECK (length(language_code)>0 AND length(name)>0)
        );
        CREATE UNIQUE INDEX uk_iptv_language ON tb_iptv_language (language_code);

        CREATE TABLE tb_iptv_country (
            id BIGSERIAL PRIMARY KEY,
            country_code VARCHAR(16) NOT NULL,
            name VARCHAR(512) NOT NULL,
            CHECK (length(country_code)>0 AND length(name)>0)
        );
        CREATE UNIQUE INDEX uk_iptv_country ON tb_iptv_country (country_code);

        -- Keep upstream codes that are not yet present in the independent dictionaries.

        CREATE TABLE tb_iptv_channel_category (
            channel_id VARCHAR(191) NOT NULL,
            category_id VARCHAR(96) NOT NULL,
            PRIMARY KEY (channel_id, category_id)
        );
        CREATE INDEX idx_iptv_category_channel ON tb_iptv_channel_category (category_id, channel_id);

        CREATE TABLE tb_iptv_channel_language (
            channel_id VARCHAR(191) NOT NULL,
            language_code VARCHAR(16) NOT NULL,
            PRIMARY KEY (channel_id, language_code)
        );
        CREATE INDEX idx_iptv_language_channel ON tb_iptv_channel_language (language_code, channel_id);

        -- A unique non-null active_slot serializes acceptance even after the Redis token expires.

        CREATE TABLE tb_iptv_sync_log (
            id BIGSERIAL PRIMARY KEY,
            task_id VARCHAR(80) NOT NULL,
            execution_id VARCHAR(80) NOT NULL,
            sync_type VARCHAR(16) NOT NULL,
            trigger_type VARCHAR(16) NOT NULL,
            status VARCHAR(16) NOT NULL,
            start_time TIMESTAMP(3) NOT NULL,
            end_time TIMESTAMP(3),
            scheduled_for TIMESTAMP(3),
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
                OR (status IN ('SUCCESS','FAILED') AND active_slot IS NULL AND end_time IS NOT NULL))
        );
        CREATE UNIQUE INDEX uk_iptv_active ON tb_iptv_sync_log (active_slot);
        CREATE UNIQUE INDEX uk_iptv_task ON tb_iptv_sync_log (task_id);
        CREATE UNIQUE INDEX uk_iptv_execution ON tb_iptv_sync_log (execution_id);
        CREATE UNIQUE INDEX uk_iptv_schedule ON tb_iptv_sync_log (scheduled_for);
        CREATE INDEX idx_iptv_sync_page ON tb_iptv_sync_log (start_time, id);
    END IF;
END
$create_iptv$;

DO $iptv$
BEGIN
    IF (SELECT count(*) FROM (
        SELECT table_name, string_agg(column_name || ':' ||
            CASE data_type
                WHEN 'character varying' THEN 'varchar(' || character_maximum_length || ')'
                WHEN 'timestamp without time zone' THEN 'timestamp(' || datetime_precision || ')'
                ELSE data_type
            END || CASE WHEN is_nullable='YES' THEN '?' ELSE '!' END, ',' ORDER BY ordinal_position) AS cols
        FROM information_schema.columns WHERE table_schema=current_schema() AND table_name LIKE 'tb\_iptv\_%'
        GROUP BY table_name
    ) c WHERE (table_name='tb_iptv_channel' AND cols='id:bigint!,channel_id:varchar(191)!,name:varchar(512)!,logo:varchar(2048)?,country_code:varchar(16)!,create_time:timestamp(3)!,update_time:timestamp(3)!') OR
            (table_name='tb_iptv_category' AND cols='id:bigint!,category_id:varchar(96)!,name:varchar(512)!') OR
            (table_name='tb_iptv_language' AND cols='id:bigint!,language_code:varchar(16)!,name:varchar(512)!') OR
            (table_name='tb_iptv_country' AND cols='id:bigint!,country_code:varchar(16)!,name:varchar(512)!') OR
            (table_name='tb_iptv_channel_category' AND cols='channel_id:varchar(191)!,category_id:varchar(96)!') OR
            (table_name='tb_iptv_channel_language' AND cols='channel_id:varchar(191)!,language_code:varchar(16)!') OR
            (table_name='tb_iptv_sync_log' AND cols='id:bigint!,task_id:varchar(80)!,execution_id:varchar(80)!,sync_type:varchar(16)!,trigger_type:varchar(16)!,status:varchar(16)!,start_time:timestamp(3)!,end_time:timestamp(3)?,scheduled_for:timestamp(3)?,active_slot:integer?,added_count:integer!,updated_count:integer!,skipped_count:integer!,error_message:varchar(256)?,sync_details:text?,revision:integer!')) <> 7 OR
    (SELECT count(*) FROM information_schema.columns WHERE table_schema=current_schema()
         AND table_name IN ('tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country','tb_iptv_channel_category','tb_iptv_channel_language','tb_iptv_sync_log') AND column_name='id' AND column_default LIKE 'nextval(%') <> 5 OR
    (SELECT count(*) FROM information_schema.columns WHERE table_schema=current_schema()
         AND table_name='tb_iptv_sync_log' AND column_name IN ('added_count','updated_count','skipped_count','revision')
         AND column_default='0') <> 4 OR
    -- Compare each validated CHECK by table and canonical expression, independent of generated names.
    (SELECT count(*) <> 7 OR count(DISTINCT CASE
         WHEN tbl='tb_iptv_category' AND expr=$expr$((length((category_id)::text) > 0) AND (length((name)::text) > 0))$expr$ THEN 1
         WHEN tbl='tb_iptv_channel' AND expr=$expr$((length((channel_id)::text) > 0) AND (length((name)::text) > 0) AND (length((country_code)::text) > 0))$expr$ THEN 2
         WHEN tbl='tb_iptv_country' AND expr=$expr$((length((country_code)::text) > 0) AND (length((name)::text) > 0))$expr$ THEN 3
         WHEN tbl='tb_iptv_language' AND expr=$expr$((length((language_code)::text) > 0) AND (length((name)::text) > 0))$expr$ THEN 4
         WHEN tbl='tb_iptv_sync_log' AND expr=$expr$((((status)::text = 'RUNNING'::text) AND (active_slot IS NOT NULL) AND (active_slot = 1) AND (end_time IS NULL)) OR (((status)::text = ANY ((ARRAY['SUCCESS'::character varying, 'FAILED'::character varying])::text[])) AND (active_slot IS NULL) AND (end_time IS NOT NULL)))$expr$ THEN 5
         WHEN tbl='tb_iptv_sync_log' AND expr=$expr$((sync_type)::text = ANY ((ARRAY['FULL'::character varying, 'INCREMENTAL'::character varying])::text[]))$expr$ THEN 6
         WHEN tbl='tb_iptv_sync_log' AND expr=$expr$((trigger_type)::text = ANY ((ARRAY['MANUAL'::character varying, 'SCHEDULED'::character varying])::text[]))$expr$ THEN 7
         END) <> 7
     FROM (
         SELECT r.relname AS tbl, pg_get_expr(c.conbin,c.conrelid) AS expr
         FROM pg_constraint c JOIN pg_class r ON r.oid=c.conrelid
         JOIN pg_namespace n ON n.oid=r.relnamespace
         WHERE n.nspname=current_schema() AND r.relname IN ('tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country','tb_iptv_channel_category','tb_iptv_channel_language','tb_iptv_sync_log')
           AND c.contype='c' AND c.convalidated
     ) checks) OR
    (SELECT count(*) FROM (
        SELECT t.relname AS tbl, ix.relname AS idx, i.indisunique AS uniq, i.indisprimary AS pk,
               string_agg(a.attname, ',' ORDER BY k.ord) AS cols
        FROM pg_index i JOIN pg_class t ON t.oid=i.indrelid JOIN pg_class ix ON ix.oid=i.indexrelid
        JOIN pg_namespace n ON n.oid=t.relnamespace
        CROSS JOIN LATERAL unnest(i.indkey) WITH ORDINALITY k(attnum,ord)
        JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum=k.attnum
        WHERE n.nspname=current_schema() AND t.relname LIKE 'tb\_iptv\_%' AND i.indisvalid AND i.indisready
          AND i.indpred IS NULL AND i.indexprs IS NULL
        GROUP BY t.relname,ix.relname,i.indisunique,i.indisprimary
    ) q WHERE (tbl IN ('tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country','tb_iptv_sync_log')
                AND pk AND cols='id') OR
            (tbl='tb_iptv_channel' AND idx='uk_iptv_channel' AND cols='channel_id' AND uniq=true) OR
            (tbl='tb_iptv_channel' AND idx='idx_iptv_country_channel' AND cols='country_code,channel_id' AND uniq=false) OR
            (tbl='tb_iptv_channel' AND idx='idx_iptv_channel_page' AND cols='create_time,id' AND uniq=false) OR
            (tbl='tb_iptv_category' AND idx='uk_iptv_category' AND cols='category_id' AND uniq=true) OR
            (tbl='tb_iptv_language' AND idx='uk_iptv_language' AND cols='language_code' AND uniq=true) OR
            (tbl='tb_iptv_country' AND idx='uk_iptv_country' AND cols='country_code' AND uniq=true) OR
            (tbl='tb_iptv_channel_category' AND idx='idx_iptv_category_channel' AND cols='category_id,channel_id' AND uniq=false) OR
            (tbl='tb_iptv_channel_category' AND pk AND cols='channel_id,category_id' AND uniq=true) OR
            (tbl='tb_iptv_channel_language' AND idx='idx_iptv_language_channel' AND cols='language_code,channel_id' AND uniq=false) OR
            (tbl='tb_iptv_channel_language' AND pk AND cols='channel_id,language_code' AND uniq=true) OR
            (tbl='tb_iptv_sync_log' AND idx='uk_iptv_active' AND cols='active_slot' AND uniq=true) OR
            (tbl='tb_iptv_sync_log' AND idx='uk_iptv_task' AND cols='task_id' AND uniq=true) OR
            (tbl='tb_iptv_sync_log' AND idx='uk_iptv_execution' AND cols='execution_id' AND uniq=true) OR
            (tbl='tb_iptv_sync_log' AND idx='uk_iptv_schedule' AND cols='scheduled_for' AND uniq=true) OR
            (tbl='tb_iptv_sync_log' AND idx='idx_iptv_sync_page' AND cols='start_time,id' AND uniq=false)) <> 20 THEN
        RAISE EXCEPTION 'unexpected IPTV column, default, check constraint or index shape';
    END IF;
END
$iptv$;
