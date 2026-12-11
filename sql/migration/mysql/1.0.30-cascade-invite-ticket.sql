-- Exact one-use permission for the initial managed INVITE only.
CREATE TABLE IF NOT EXISTS tb_cascade_invite_ticket (
    attempt_id VARCHAR(36) NOT NULL,
    local_site VARCHAR(128) NOT NULL,
    peer_site VARCHAR(128) NOT NULL,
    peer_owner_epoch VARCHAR(36) NOT NULL,
    invite_digest VARCHAR(64) NOT NULL,
    expires_ms BIGINT NOT NULL,
    used_ms BIGINT,
    PRIMARY KEY (attempt_id, local_site, peer_site),
    UNIQUE (local_site, peer_site, invite_digest),
    CHECK (expires_ms > 0)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
