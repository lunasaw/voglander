-- Apply in the target application's schema with psql -X -v ON_ERROR_STOP=1.
BEGIN;
LOCK TABLE tb_push_proxy IN ACCESS EXCLUSIVE MODE;

DO $migration$
DECLARE
    token_column record;
    proxy_schema name;
    trigger_body constant text := $body$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.insert_token := md5(pg_backend_pid()::text || clock_timestamp()::text || random()::text || random()::text);
    ELSIF OLD.insert_token COLLATE "C" IS DISTINCT FROM NEW.insert_token THEN
        RAISE EXCEPTION 'tb_push_proxy.insert_token is immutable' USING ERRCODE = '23000';
    END IF;
    RETURN NEW;
END;
$body$;
BEGIN
    SELECT n.nspname INTO proxy_schema
    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
    WHERE c.oid='tb_push_proxy'::regclass;
    IF proxy_schema IS DISTINCT FROM current_schema() OR (
        SELECT count(*) FROM pg_attribute
        WHERE attrelid='tb_push_proxy'::regclass AND NOT attisdropped AND attname IN
            ('id','create_time','update_time','app','stream','dst_url','schema','status','online_status',
             'proxy_key','server_id','enabled','description','extend')) <> 14 THEN
        RAISE EXCEPTION 'V25 current schema or legacy tb_push_proxy columns differ; stop and inspect';
    END IF;

    -- Verify legacy keys before any token DDL or backfill. Names can differ across restored schemas.
    IF NOT EXISTS (
        SELECT 1 FROM pg_index i
        JOIN pg_attribute a ON a.attrelid=i.indrelid AND a.attname='id' AND NOT a.attisdropped
        WHERE i.indrelid='tb_push_proxy'::regclass AND i.indisprimary AND i.indisunique
            AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
            AND i.indnkeyatts=1 AND i.indkey[0]=a.attnum AND a.attnotnull
            AND i.indpred IS NULL AND i.indexprs IS NULL
    ) OR NOT EXISTS (
        SELECT 1 FROM pg_index i
        JOIN pg_class ix ON ix.oid=i.indexrelid
        JOIN pg_am method ON method.oid=ix.relam AND method.amname='btree'
        JOIN pg_attribute a ON a.attrelid=i.indrelid AND a.attname='app' AND NOT a.attisdropped
        JOIN pg_attribute s ON s.attrelid=i.indrelid AND s.attname='stream' AND NOT s.attisdropped
        JOIN pg_opclass app_ops ON app_ops.oid=i.indclass[0] AND app_ops.opcdefault
        JOIN pg_opclass stream_ops ON stream_ops.oid=i.indclass[1] AND stream_ops.opcdefault
        WHERE i.indrelid='tb_push_proxy'::regclass AND i.indisunique
            AND i.indisvalid AND i.indisready AND i.indislive AND i.indimmediate
            AND i.indnkeyatts=2 AND i.indkey[0]=a.attnum AND i.indkey[1]=s.attnum
            AND a.attnotnull AND s.attnotnull AND i.indpred IS NULL AND i.indexprs IS NULL
            AND i.indcollation[0]=a.attcollation AND i.indcollation[1]=s.attcollation
    ) THEN
        RAISE EXCEPTION 'V25 legacy tb_push_proxy primary or business key differs; stop and inspect';
    END IF;

    SELECT attnum, atttypid, attnotnull, atthasdef, attgenerated, attidentity INTO token_column
    FROM pg_attribute
    WHERE attrelid='tb_push_proxy'::regclass AND attname='insert_token' AND NOT attisdropped;
    IF NOT FOUND THEN
        IF EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='tb_push_proxy'::regclass AND NOT tgisinternal
            AND (tgname='trg_push_proxy_insert_token' OR ((tgtype & 2) <> 0 AND (tgtype & 20) <> 0))) THEN
            RAISE EXCEPTION 'V25 unexpected tb_push_proxy trigger; stop and inspect';
        END IF;
        ALTER TABLE tb_push_proxy ADD COLUMN insert_token TEXT;
        UPDATE tb_push_proxy
        SET insert_token=md5(pg_backend_pid()::text || clock_timestamp()::text || random()::text || random()::text);
        ALTER TABLE tb_push_proxy
            ALTER COLUMN insert_token SET NOT NULL,
            ADD CONSTRAINT ck_push_proxy_insert_token CHECK (insert_token COLLATE "C" ~ '^[a-f0-9]{32}$'),
            ADD CONSTRAINT uk_push_proxy_insert_token UNIQUE (insert_token);
        EXECUTE format('CREATE FUNCTION %I.maintain_push_proxy_insert_token() RETURNS trigger
            LANGUAGE plpgsql SET search_path = pg_catalog AS %L', proxy_schema, trigger_body);
        CREATE TRIGGER trg_push_proxy_insert_token BEFORE INSERT OR UPDATE ON tb_push_proxy
        FOR EACH ROW EXECUTE FUNCTION maintain_push_proxy_insert_token();
    ELSIF token_column.atttypid <> 'text'::regtype OR NOT token_column.attnotnull OR token_column.atthasdef
        OR token_column.attgenerated <> '' OR token_column.attidentity <> ''
        OR NOT EXISTS (
            SELECT 1 FROM pg_constraint u JOIN pg_index i ON i.indexrelid=u.conindid
            WHERE u.conrelid='tb_push_proxy'::regclass AND u.conname='uk_push_proxy_insert_token'
              AND u.contype='u' AND NOT u.condeferrable AND i.indisvalid AND i.indisunique
              AND i.indnatts=1 AND i.indkey[0]=token_column.attnum)
        OR NOT EXISTS (
            SELECT 1 FROM pg_constraint WHERE conrelid='tb_push_proxy'::regclass
              AND conname='ck_push_proxy_insert_token' AND contype='c' AND convalidated
              AND pg_get_expr(conbin, conrelid) = $check$((insert_token COLLATE "C") ~ '^[a-f0-9]{32}$'::text)$check$)
        OR NOT EXISTS (
            SELECT 1 FROM pg_trigger t JOIN pg_proc f ON f.oid=t.tgfoid
            JOIN pg_namespace n ON n.oid=f.pronamespace JOIN pg_language l ON l.oid=f.prolang
            WHERE t.tgrelid='tb_push_proxy'::regclass AND t.tgname='trg_push_proxy_insert_token'
              AND t.tgtype=23 AND t.tgenabled='O' AND t.tgqual IS NULL AND t.tgattr=''::int2vector AND t.tgnargs=0
              AND f.proname='maintain_push_proxy_insert_token' AND n.nspname=proxy_schema AND l.lanname='plpgsql'
              AND NOT f.prosecdef AND f.proconfig=ARRAY['search_path=pg_catalog'] AND f.prosrc=trigger_body)
        OR EXISTS (
            SELECT 1 FROM pg_trigger WHERE tgrelid='tb_push_proxy'::regclass AND NOT tgisinternal
              AND tgname<>'trg_push_proxy_insert_token' AND (tgtype & 2) <> 0 AND (tgtype & 20) <> 0)
        OR EXISTS (SELECT 1 FROM tb_push_proxy WHERE insert_token IS NULL OR insert_token COLLATE "C" !~ '^[a-f0-9]{32}$')
    THEN
        RAISE EXCEPTION 'V25 unexpected token column, constraint, trigger or data; stop and inspect';
    END IF;
END;
$migration$;

COMMIT;
