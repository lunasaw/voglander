-- Additive Tianyan V11 synthetic-only database. Does not modify existing product tables.

CREATE TABLE IF NOT EXISTS ty_actor (
    owner_id VARCHAR(64) PRIMARY KEY,
    cursor_secret VARCHAR(64) NOT NULL,
    feed_head BIGINT NOT NULL,
    seeded BIGINT NOT NULL,
    created_ms BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS ty_event (
    owner_id VARCHAR(64) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    region_code VARCHAR(12) NOT NULL,
    camera_id VARCHAR(24) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    title VARCHAR(160) NOT NULL,
    occurred_ms BIGINT NOT NULL,
    received_ms BIGINT NOT NULL,
    evidence_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    PRIMARY KEY (owner_id,event_id)
);
CREATE TABLE IF NOT EXISTS ty_track_task (
    owner_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    request_digest VARCHAR(64) NOT NULL,
    target_type VARCHAR(32) NOT NULL,
    target_ref VARCHAR(24) NOT NULL,
    region_code VARCHAR(12) NOT NULL,
    region_version VARCHAR(32) NOT NULL,
    camera_ids VARCHAR(240) NOT NULL,
    state VARCHAR(24) NOT NULL,
    cleanup_state VARCHAR(24) NOT NULL,
    fence BIGINT NOT NULL,
    revision BIGINT NOT NULL,
    next_step BIGINT NOT NULL,
    window_num BIGINT NOT NULL,
    window_id VARCHAR(64),
    created_ms BIGINT NOT NULL,
    updated_ms BIGINT NOT NULL,
    PRIMARY KEY (owner_id,task_id)
);
CREATE TABLE IF NOT EXISTS ty_observation (
    owner_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    observation_id VARCHAR(64) NOT NULL,
    step_no BIGINT NOT NULL,
    kind VARCHAR(32) NOT NULL,
    camera_id VARCHAR(24),
    observed_ms BIGINT NOT NULL,
    received_ms BIGINT NOT NULL,
    evidence_id VARCHAR(64),
    revision BIGINT NOT NULL,
    PRIMARY KEY (owner_id,task_id,observation_id),
    UNIQUE (owner_id,task_id,step_no)
);
CREATE TABLE IF NOT EXISTS ty_evidence (
    owner_id VARCHAR(64) NOT NULL,
    evidence_id VARCHAR(64) NOT NULL,
    camera_id VARCHAR(24) NOT NULL,
    capture_ms BIGINT NOT NULL,
    expire_ms BIGINT NOT NULL,
    PRIMARY KEY (owner_id,evidence_id)
);
CREATE TABLE IF NOT EXISTS ty_feed (
    owner_id VARCHAR(64) NOT NULL,
    seq BIGINT NOT NULL,
    task_id VARCHAR(64),
    event_type VARCHAR(32) NOT NULL,
    payload TEXT NOT NULL,
    published_ms BIGINT NOT NULL,
    PRIMARY KEY (owner_id,seq)
);
CREATE TABLE IF NOT EXISTS ty_media_grant (
    ticket VARCHAR(64) PRIMARY KEY,
    owner_id VARCHAR(64) NOT NULL,
    evidence_id VARCHAR(64) NOT NULL,
    media_kind VARCHAR(16) NOT NULL,
    expire_ms BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS ty_event_timeline ON ty_event(owner_id,region_code,occurred_ms,event_id);
CREATE INDEX IF NOT EXISTS ty_task_owner_time ON ty_track_task(owner_id,updated_ms,task_id);
CREATE INDEX IF NOT EXISTS ty_task_active ON ty_track_task(state,updated_ms,owner_id,task_id);
CREATE INDEX IF NOT EXISTS ty_obs_timeline ON ty_observation(owner_id,task_id,observed_ms,observation_id);
CREATE INDEX IF NOT EXISTS ty_feed_task ON ty_feed(owner_id,task_id,seq);
CREATE INDEX IF NOT EXISTS ty_feed_retention ON ty_feed(published_ms,owner_id,seq);
CREATE INDEX IF NOT EXISTS ty_grant_expiry ON ty_media_grant(expire_ms);
