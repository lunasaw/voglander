-- Run with psql -X -1 -v ON_ERROR_STOP=1. Check the current schema before applying.
DO $device_export$
BEGIN
    IF (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=current_schema()
        AND table_type='BASE TABLE' AND table_name IN (
            'tb_device','tb_biz_task','tb_biz_task_execution','tb_biz_task_event',
            'tb_iptv_channel','tb_iptv_category','tb_iptv_language','tb_iptv_country',
            'tb_iptv_channel_category','tb_iptv_channel_language','tb_iptv_sync_log')) <> 11 THEN
        RAISE EXCEPTION 'missing device, task or 1.0.39 schema';
    END IF;
    IF to_regclass('tb_device_export') IS NULL THEN
        CREATE TABLE tb_device_export (
            result_id VARCHAR(32) NOT NULL PRIMARY KEY,
            task_id VARCHAR(80) NOT NULL,
            execution_id VARCHAR(80) NOT NULL,
            attempt INTEGER NOT NULL,
            owner_id VARCHAR(64) NOT NULL,
            state VARCHAR(8) NOT NULL,
            row_count INTEGER NOT NULL,
            byte_count INTEGER NOT NULL,
            sha256 VARCHAR(64) NOT NULL,
            created_ms BIGINT NOT NULL,
            expires_ms BIGINT NOT NULL,
            content BYTEA NOT NULL,
            CONSTRAINT ck_device_export_state CHECK (state IN ('STAGED', 'READY')),
            CONSTRAINT ck_device_export_generation CHECK (attempt > 0 AND row_count >= 0 AND row_count <= 100000 AND expires_ms > created_ms),
            CONSTRAINT ck_device_export_content CHECK (byte_count >= 1 AND byte_count <= 8388608 AND length(content) = byte_count AND length(sha256) = 64)
        );
        CREATE UNIQUE INDEX uk_device_export_attempt ON tb_device_export (task_id, execution_id, attempt);
        CREATE INDEX idx_device_export_expiry ON tb_device_export (expires_ms, result_id);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=current_schema()
            AND table_name='tb_device_export' AND table_type='BASE TABLE')
        OR (SELECT string_agg(attname || ':' || format_type(atttypid,atttypmod), ',' ORDER BY attnum)
            FROM pg_attribute WHERE attrelid='tb_device_export'::regclass AND attnum>0 AND NOT attisdropped)
            IS DISTINCT FROM 'result_id:character varying(32),task_id:character varying(80),execution_id:character varying(80),attempt:integer,owner_id:character varying(64),state:character varying(8),row_count:integer,byte_count:integer,sha256:character varying(64),created_ms:bigint,expires_ms:bigint,content:bytea'
        OR EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid='tb_device_export'::regclass AND attnum>0
            AND NOT attisdropped AND (NOT attnotnull OR atthasdef OR attidentity <> ''))
        OR (SELECT COUNT(DISTINCT CASE
                WHEN i.indisprimary AND i.indkey::text='1' THEN 1
                WHEN ix.relname='uk_device_export_attempt' AND i.indisunique AND i.indkey::text='2 3 4' THEN 2
                WHEN ix.relname='idx_device_export_expiry' AND NOT i.indisunique AND i.indkey::text='11 1' THEN 3
                END)
            FROM pg_index i JOIN pg_class ix ON ix.oid=i.indexrelid
            WHERE i.indrelid='tb_device_export'::regclass AND i.indisvalid AND i.indisready
                AND i.indpred IS NULL AND i.indexprs IS NULL AND i.indnkeyatts=i.indnatts) <> 3
        OR (SELECT COUNT(*) <> 3 OR COUNT(DISTINCT CASE
                WHEN expr=$expr$((state)::text = ANY ((ARRAY['STAGED'::character varying, 'READY'::character varying])::text[]))$expr$ THEN 1
                WHEN expr=$expr$((attempt > 0) AND (row_count >= 0) AND (row_count <= 100000) AND (expires_ms > created_ms))$expr$ THEN 2
                WHEN expr=$expr$((byte_count >= 1) AND (byte_count <= 8388608) AND (length(content) = byte_count) AND (length((sha256)::text) = 64))$expr$ THEN 3
                END) <> 3
            FROM (SELECT pg_get_expr(conbin, conrelid) AS expr FROM pg_constraint
                WHERE conrelid='tb_device_export'::regclass AND contype='c' AND convalidated) checks) THEN
        RAISE EXCEPTION 'incompatible device export schema';
    END IF;
END
$device_export$;
