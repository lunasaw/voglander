-- 1.0.65. Keep layout outside the execution digest and label versions outside task state.
CREATE TABLE IF NOT EXISTS tb_vision_template_canvas (
    draft_id VARCHAR(64) NOT NULL PRIMARY KEY,
    layout_json LONGTEXT NOT NULL
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task_label (
    task_id VARCHAR(64) NOT NULL PRIMARY KEY,
    group_name VARCHAR(32) NOT NULL DEFAULT '',
    label_version BIGINT NOT NULL CHECK (label_version >= 1),
    INDEX idx_vision_task_label_group (group_name, task_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

CREATE TABLE IF NOT EXISTS tb_vision_pipeline_task_tag (
    task_id VARCHAR(64) NOT NULL,
    tag_order INTEGER NOT NULL CHECK (tag_order BETWEEN 0 AND 7),
    tag VARCHAR(20) NOT NULL,
    PRIMARY KEY (task_id, tag_order),
    UNIQUE (tag, task_id)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
