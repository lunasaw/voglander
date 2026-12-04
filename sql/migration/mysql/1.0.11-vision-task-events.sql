-- Additive domain schema. Existing task/recording history is not changed.
CREATE TABLE IF NOT EXISTS tb_vision_task_batch (
    task_id VARCHAR(64) NOT NULL,
    execution_id VARCHAR(64) NOT NULL,
    result_json TEXT NOT NULL,
    PRIMARY KEY (task_id, execution_id)
);

CREATE TABLE IF NOT EXISTS tb_vision_observation (
    task_id VARCHAR(64) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    execution_id VARCHAR(64) NOT NULL,
    occurred_ms BIGINT NOT NULL,
    event_json TEXT NOT NULL,
    PRIMARY KEY (task_id, event_id),
    INDEX idx_vision_observation_timeline (task_id, occurred_ms, event_id)
);
