-- Additive only. Do not backfill unidentified legacy media attempts.
CREATE TABLE IF NOT EXISTS tb_cascade_attempt_fence (
    attempt_id VARCHAR(36) NOT NULL,
    leg VARCHAR(5) NOT NULL,
    site_id VARCHAR(128) NOT NULL,
    peer_id VARCHAR(128) NOT NULL,
    owner_epoch VARCHAR(36) NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_epoch VARCHAR(128) NOT NULL,
    media_vhost VARCHAR(128) NOT NULL,
    media_app VARCHAR(128) NOT NULL,
    stream_id VARCHAR(128) NOT NULL,
    lease_id VARCHAR(160),
    revision BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (attempt_id, leg),
    UNIQUE (site_id, node_id, node_epoch, media_vhost, media_app, stream_id),
    UNIQUE (lease_id),
    CHECK ((leg = 'UPPER' AND lease_id IS NULL) OR (leg = 'LOWER' AND lease_id IS NOT NULL)),
    CHECK (site_id <> peer_id),
    CHECK (revision >= 0)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- A remote offer is coordination metadata only, never a local lease/resource binding.
CREATE TABLE IF NOT EXISTS tb_cascade_peer_offer (
    attempt_id VARCHAR(36) NOT NULL,
    local_site VARCHAR(128) NOT NULL,
    peer_site VARCHAR(128) NOT NULL,
    peer_role VARCHAR(5) NOT NULL,
    peer_owner_epoch VARCHAR(36) NOT NULL,
    PRIMARY KEY (attempt_id, local_site, peer_site),
    CHECK (peer_role IN ('UPPER', 'LOWER')),
    CHECK (local_site <> peer_site)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
