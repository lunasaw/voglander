-- Use the mysql client with proxy writers stopped for the entire migration.
CREATE TABLE IF NOT EXISTS tb_stream_proxy_lifecycle (
    proxy_id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
    generation VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_id VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin
) ENGINE=InnoDB;

-- MySQL 8.0.29+ can skip triggers already verified during preflight.
DELIMITER $$
CREATE TRIGGER /*!80029 IF NOT EXISTS */ trg_stream_proxy_lifecycle_insert
AFTER INSERT ON tb_stream_proxy
FOR EACH ROW
BEGIN
    DECLARE next_generation VARCHAR(80);
    SET next_generation = LOWER(HEX(RANDOM_BYTES(16)));
    INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation)
    VALUES (NEW.id, next_generation)
    ON DUPLICATE KEY UPDATE generation = next_generation;
END$$

CREATE TRIGGER /*!80029 IF NOT EXISTS */ trg_stream_proxy_lifecycle_delete
AFTER DELETE ON tb_stream_proxy
FOR EACH ROW
BEGIN
    DELETE FROM tb_stream_proxy_lifecycle WHERE proxy_id = OLD.id;
END$$

CREATE TRIGGER /*!80029 IF NOT EXISTS */ trg_stream_proxy_lifecycle_update
AFTER UPDATE ON tb_stream_proxy
FOR EACH ROW
BEGIN
    DECLARE next_generation VARCHAR(80);
    IF (NOT (OLD.online_status <=> 1) AND NEW.online_status = 1)
        OR OLD.id <> NEW.id
        OR NOT (CAST(OLD.proxy_key AS BINARY) <=> CAST(NEW.proxy_key AS BINARY))
        OR NOT (CAST(OLD.server_id AS BINARY) <=> CAST(NEW.server_id AS BINARY))
        OR NOT (CAST(OLD.app AS BINARY) <=> CAST(NEW.app AS BINARY))
        OR NOT (CAST(OLD.stream AS BINARY) <=> CAST(NEW.stream AS BINARY))
        OR NOT (CAST(OLD.url AS BINARY) <=> CAST(NEW.url AS BINARY))
        OR NOT (OLD.status <=> NEW.status) THEN
        IF OLD.id <> NEW.id THEN
            UPDATE tb_stream_proxy_lifecycle SET proxy_id = NEW.id WHERE proxy_id = OLD.id;
        END IF;
        SET next_generation = LOWER(HEX(RANDOM_BYTES(16)));
        INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation)
        VALUES (NEW.id, next_generation)
        ON DUPLICATE KEY UPDATE generation = next_generation;
    END IF;
END$$
DELIMITER ;

INSERT INTO tb_stream_proxy_lifecycle (proxy_id, generation, operation_id)
SELECT p.id, LOWER(HEX(RANDOM_BYTES(16))), NULL FROM tb_stream_proxy p
WHERE NOT EXISTS (SELECT 1 FROM tb_stream_proxy_lifecycle l WHERE l.proxy_id = p.id);
