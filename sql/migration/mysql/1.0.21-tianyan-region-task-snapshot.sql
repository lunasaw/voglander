-- Administrative labels saved independently of catalogue rotations.
CREATE TABLE IF NOT EXISTS ty_task_region_snapshot (
    owner_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(32) NOT NULL,
    region_path TEXT NOT NULL,
    PRIMARY KEY (owner_id, task_id)
);
