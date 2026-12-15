BEGIN;
LOCK TABLE tb_stream_proxy IN SHARE ROW EXCLUSIVE MODE;

CREATE TABLE IF NOT EXISTS tb_stream_proxy_lifecycle (
    proxy_id BIGINT NOT NULL PRIMARY KEY,
    generation VARCHAR(80) NOT NULL,
    operation_id VARCHAR(80)
);

-- Use built-ins also available on PostgreSQL 12, without installing an extension.
CREATE OR REPLACE FUNCTION new_stream_proxy_generation() RETURNS VARCHAR
LANGUAGE sql VOLATILE AS $$
    SELECT md5(pg_backend_pid()::text || clock_timestamp()::text || random()::text || random()::text);
$$;

CREATE OR REPLACE FUNCTION maintain_stream_proxy_lifecycle() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        DELETE FROM tb_stream_proxy_lifecycle WHERE proxy_id = OLD.id;
        RETURN NULL;
    ELSIF TG_OP = 'UPDATE' THEN
        IF OLD.id IS DISTINCT FROM NEW.id THEN
            UPDATE tb_stream_proxy_lifecycle SET proxy_id = NEW.id WHERE proxy_id = OLD.id;
        ELSIF NOT ((OLD.online_status IS DISTINCT FROM 1 AND NEW.online_status IS NOT DISTINCT FROM 1)
            OR OLD.proxy_key COLLATE "C" IS DISTINCT FROM NEW.proxy_key
            OR OLD.server_id COLLATE "C" IS DISTINCT FROM NEW.server_id
            OR OLD.app COLLATE "C" IS DISTINCT FROM NEW.app
            OR OLD.stream COLLATE "C" IS DISTINCT FROM NEW.stream
            OR OLD.url COLLATE "C" IS DISTINCT FROM NEW.url
            OR OLD.status IS DISTINCT FROM NEW.status) THEN
            RETURN NULL;
        END IF;
    END IF;

    INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation)
    VALUES (NEW.id, new_stream_proxy_generation())
    ON CONFLICT (proxy_id) DO UPDATE SET generation = EXCLUDED.generation;
    RETURN NULL;
END;
$$;

DO $$
DECLARE
    lifecycle_trigger text;
    lifecycle_event text;
BEGIN
    FOR lifecycle_trigger, lifecycle_event IN VALUES
        ('trg_stream_proxy_lifecycle_insert', 'INSERT'),
        ('trg_stream_proxy_lifecycle_delete', 'DELETE'),
        ('trg_stream_proxy_lifecycle_update', 'UPDATE')
    LOOP
        IF NOT EXISTS (
            SELECT 1 FROM pg_trigger WHERE tgrelid = 'tb_stream_proxy'::regclass AND tgname = lifecycle_trigger
        ) THEN
            EXECUTE format('CREATE TRIGGER %I AFTER %s ON tb_stream_proxy FOR EACH ROW EXECUTE FUNCTION maintain_stream_proxy_lifecycle()',
                lifecycle_trigger, lifecycle_event);
        END IF;
    END LOOP;
END;
$$;

INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation, operation_id)
SELECT p.id, new_stream_proxy_generation(), NULL FROM tb_stream_proxy p
ON CONFLICT (proxy_id) DO NOTHING;

COMMIT;
