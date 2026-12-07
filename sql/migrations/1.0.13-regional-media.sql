-- PostgreSQL or SQLite. On MySQL use 1.0.13-regional-media.mysql.sql.
CREATE TABLE IF NOT EXISTS tb_regional_media_policy (
  id INTEGER PRIMARY KEY, revision BIGINT NOT NULL, epoch BIGINT NOT NULL, body TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS tb_regional_media_audit (
  revision BIGINT PRIMARY KEY, operator_id VARCHAR(80) NOT NULL, changed_at BIGINT NOT NULL, summary VARCHAR(240) NOT NULL
);
CREATE TABLE IF NOT EXISTS tb_regional_media_lease (
  lease_id VARCHAR(180) PRIMARY KEY, device_id VARCHAR(80) NOT NULL, node_id VARCHAR(80) NOT NULL,
  region VARCHAR(80) NOT NULL, operation VARCHAR(64) NOT NULL, reason VARCHAR(32) NOT NULL,
  created_at BIGINT NOT NULL, releasable_before BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_regional_media_lease_node ON tb_regional_media_lease(node_id);
INSERT INTO tb_regional_media_policy(id, revision, epoch, body)
SELECT 1, 0, 0, '' WHERE NOT EXISTS (SELECT 1 FROM tb_regional_media_policy WHERE id = 1);
