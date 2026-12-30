-- Separate editing versions from immutable release numbers. Concurrent upgrades may target
-- the same revision. Only publication claims the (orchestration_id, revision_no) unique key.
CREATE TABLE IF NOT EXISTS tb_vision_template_draft (
    draft_id VARCHAR(64) NOT NULL PRIMARY KEY,
    owner_id BIGINT NOT NULL,
    request_digest CHAR(64) NOT NULL,
    source_release_id VARCHAR(64) NOT NULL,
    template_id VARCHAR(96) NOT NULL,
    draft_mode VARCHAR(16) NOT NULL CHECK (draft_mode IN ('COPY', 'UPGRADE')),
    revision INTEGER NOT NULL CHECK (revision > 0),
    version INTEGER NOT NULL CHECK (version > 0),
    state VARCHAR(16) NOT NULL CHECK (state IN ('DRAFT', 'VALIDATED', 'TESTED', 'TRIAL_FAILED', 'PUBLISHED')),
    graph_json TEXT NOT NULL,
    validation_digest CHAR(64),
    trial_json TEXT,
    trial_digest CHAR(64),
    published_release_id VARCHAR(64) UNIQUE,
    update_time VARCHAR(40) NOT NULL,
    UNIQUE (owner_id, request_digest),
    CHECK ((state = 'PUBLISHED') = (published_release_id IS NOT NULL)),
    CHECK ((state = 'DRAFT') = (validation_digest IS NULL)),
    CHECK ((state IN ('DRAFT', 'VALIDATED')) = (trial_digest IS NULL)),
    CHECK ((trial_digest IS NULL) = (trial_json IS NULL))
);
CREATE INDEX IF NOT EXISTS idx_vision_draft_page ON tb_vision_template_draft(owner_id, published_release_id, update_time, draft_id);
