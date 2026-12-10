-- A single settings row uses an explicit revision so empty overrides and stale writes are distinguishable.
CREATE TABLE IF NOT EXISTS tb_image_collection_region_setting (
    id INTEGER PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 0,
    region_version VARCHAR(32),
    contents MEDIUMTEXT,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
INSERT INTO tb_image_collection_region_setting (id, revision)
SELECT 1, 0 WHERE NOT EXISTS (SELECT 1 FROM tb_image_collection_region_setting WHERE id = 1);
