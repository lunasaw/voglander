CREATE TABLE IF NOT EXISTS tb_image_collection_region_scope (
    task_id VARCHAR(64) NOT NULL,
    region_version VARCHAR(32) NOT NULL,
    region_code VARCHAR(6) NOT NULL,
    PRIMARY KEY (region_version, region_code, task_id)
);
