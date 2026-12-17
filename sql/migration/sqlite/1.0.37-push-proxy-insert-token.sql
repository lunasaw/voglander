-- Startup applies these statements transactionally with statement separator @@.
-- The empty string only exists between INSERT and its AFTER INSERT trigger.
ALTER TABLE tb_push_proxy ADD COLUMN insert_token TEXT NOT NULL DEFAULT '';
@@
UPDATE tb_push_proxy SET insert_token = lower(hex(randomblob(16)));
@@
CREATE UNIQUE INDEX uk_push_proxy_insert_token ON tb_push_proxy (insert_token);
@@
CREATE TRIGGER trg_push_proxy_insert_token_guard_insert
BEFORE INSERT ON tb_push_proxy
WHEN NEW.insert_token IS NOT ''
BEGIN
    SELECT RAISE(ABORT, 'tb_push_proxy.insert_token is assigned on insert');
END;
@@
CREATE TRIGGER trg_push_proxy_insert_token_guard_update
BEFORE UPDATE OF insert_token ON tb_push_proxy
WHEN OLD.insert_token IS NOT NEW.insert_token
BEGIN
    SELECT CASE
        WHEN OLD.insert_token <> ''
            THEN RAISE(ABORT, 'tb_push_proxy.insert_token is immutable')
        WHEN length(NEW.insert_token) IS NOT 32
            OR length(CAST(NEW.insert_token AS BLOB)) IS NOT 32
            OR NEW.insert_token GLOB '*[^a-f0-9]*'
            THEN RAISE(ABORT, 'tb_push_proxy.insert_token is invalid')
        WHEN EXISTS (SELECT 1 FROM tb_push_proxy WHERE insert_token = NEW.insert_token)
            THEN RAISE(ABORT, 'tb_push_proxy.insert_token collision')
    END;
END;
@@
CREATE TRIGGER trg_push_proxy_insert_token_assign
AFTER INSERT ON tb_push_proxy
BEGIN
    UPDATE tb_push_proxy SET insert_token = lower(hex(randomblob(16))) WHERE id = NEW.id;
END;
@@
