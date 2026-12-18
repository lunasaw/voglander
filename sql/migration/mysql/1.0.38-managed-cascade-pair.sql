-- A prepared lower pair is metadata only. Admission also requires the exact one-use ticket.
-- Retain closed pairs so a prior INVITE, stream or lease can never be assigned a second time.
CREATE TABLE IF NOT EXISTS tb_cascade_media_pair (
    attempt_id VARCHAR(36) NOT NULL,
    leg VARCHAR(5) NOT NULL,
    upper_site VARCHAR(128) NOT NULL,
    lower_site VARCHAR(128) NOT NULL,
    upper_owner VARCHAR(36) NOT NULL,
    lower_owner VARCHAR(36) NOT NULL,
    upper_node VARCHAR(128) NOT NULL,
    lower_node VARCHAR(128) NOT NULL,
    upper_epoch VARCHAR(128) NOT NULL,
    lower_epoch VARCHAR(128) NOT NULL,
    upper_stream VARCHAR(128) NOT NULL,
    lower_stream VARCHAR(128) NOT NULL,
    lease_id VARCHAR(160) NOT NULL,
    call_id VARCHAR(192) NOT NULL,
    from_tag VARCHAR(128) NOT NULL,
    platform_id VARCHAR(20) NOT NULL,
    mapped_channel VARCHAR(20) NOT NULL,
    destination_ip VARCHAR(64) NOT NULL,
    destination_port INTEGER NOT NULL,
    ssrc VARCHAR(10) NOT NULL,
    sdp_sha256 VARCHAR(64) NOT NULL,
    invite_digest VARCHAR(64) NOT NULL,
    device_id VARCHAR(80),
    lease_created_at BIGINT,
    released INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (attempt_id, leg),
    UNIQUE (leg, upper_stream),
    UNIQUE (leg, lower_stream),
    UNIQUE (leg, lease_id),
    UNIQUE (leg, call_id),
    UNIQUE (leg, invite_digest),
    CHECK (leg IN ('UPPER', 'LOWER')),
    CHECK (upper_site <> lower_site),
    CHECK (destination_port BETWEEN 1024 AND 65535),
    CHECK ((device_id IS NULL AND lease_created_at IS NULL AND released=0)
        OR (leg='LOWER' AND device_id IS NOT NULL AND lease_created_at IS NOT NULL AND released IN (0,1)))
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;

-- An upper receiver can need a stop before a port or INVITE is available.
-- Confirmation ends local retries only. It does not authorize releasing any lease.
CREATE TABLE IF NOT EXISTS tb_cascade_receiver (
    attempt_id VARCHAR(36) NOT NULL PRIMARY KEY,
    stream_id VARCHAR(128) NOT NULL UNIQUE,
    stop_confirmed INTEGER NOT NULL DEFAULT 0,
    UNIQUE (stop_confirmed, attempt_id),
    CHECK (stop_confirmed IN (0,1))
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
