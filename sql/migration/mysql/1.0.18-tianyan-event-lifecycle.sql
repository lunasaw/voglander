-- Server-bound synthetic event identity, permanent logical invalidation, and mutation receipts.
CREATE TABLE IF NOT EXISTS ty_event_source_state (
    owner_id VARCHAR(64) NOT NULL,
    source_code VARCHAR(24) NOT NULL,
    source_ref VARCHAR(24) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    region_code VARCHAR(12) NOT NULL,
    camera_id VARCHAR(24) NOT NULL,
    revision BIGINT NOT NULL,
    removed INTEGER NOT NULL,
    PRIMARY KEY (owner_id,source_code,source_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS ty_event_command_receipt (
    owner_id VARCHAR(64) NOT NULL,
    source_code VARCHAR(24) NOT NULL,
    key_digest VARCHAR(64) NOT NULL,
    request_digest VARCHAR(64) NOT NULL,
    event_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    removed INTEGER NOT NULL,
    PRIMARY KEY (owner_id,source_code,key_digest)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
