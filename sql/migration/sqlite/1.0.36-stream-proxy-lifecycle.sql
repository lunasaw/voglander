-- SQLite startup executes this script transactionally with statement separator @@.
CREATE TABLE IF NOT EXISTS tb_stream_proxy_lifecycle (
    proxy_id BIGINT NOT NULL PRIMARY KEY,
    generation VARCHAR(80) NOT NULL,
    operation_id VARCHAR(80)
);
@@
CREATE TRIGGER IF NOT EXISTS trg_stream_proxy_lifecycle_insert
AFTER INSERT ON tb_stream_proxy
BEGIN
    INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation)
    VALUES (NEW.id, lower(hex(randomblob(16))))
    ON CONFLICT (proxy_id) DO UPDATE SET generation = excluded.generation;
END;
@@
CREATE TRIGGER IF NOT EXISTS trg_stream_proxy_lifecycle_delete
AFTER DELETE ON tb_stream_proxy
BEGIN
    DELETE FROM tb_stream_proxy_lifecycle WHERE proxy_id = OLD.id;
END;
@@
CREATE TRIGGER IF NOT EXISTS trg_stream_proxy_lifecycle_update
AFTER UPDATE ON tb_stream_proxy
WHEN (OLD.online_status IS NOT 1 AND NEW.online_status = 1)
    OR OLD.id IS NOT NEW.id
    OR OLD.proxy_key COLLATE BINARY IS NOT NEW.proxy_key
    OR OLD.server_id COLLATE BINARY IS NOT NEW.server_id
    OR OLD.app COLLATE BINARY IS NOT NEW.app
    OR OLD.stream COLLATE BINARY IS NOT NEW.stream
    OR OLD.url COLLATE BINARY IS NOT NEW.url
    OR OLD.status IS NOT NEW.status
BEGIN
    UPDATE tb_stream_proxy_lifecycle SET proxy_id = NEW.id WHERE proxy_id = OLD.id AND OLD.id IS NOT NEW.id;
    INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation)
    VALUES (NEW.id, lower(hex(randomblob(16))))
    ON CONFLICT (proxy_id) DO UPDATE SET generation = excluded.generation;
END;
@@
INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation, operation_id)
SELECT p.id, lower(hex(randomblob(16))), NULL FROM tb_stream_proxy p
WHERE NOT EXISTS (SELECT 1 FROM tb_stream_proxy_lifecycle l WHERE l.proxy_id = p.id);
@@
