-- Opt-in synthetic fixture provenance; existing evidence/task schema remains unchanged.
CREATE TABLE IF NOT EXISTS ty_task_fixture_profile (
    owner_id VARCHAR(64) NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    profile VARCHAR(32) NOT NULL,
    PRIMARY KEY(owner_id,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
CREATE TABLE IF NOT EXISTS ty_evidence_fixture_asset (
    owner_id VARCHAR(64) NOT NULL,
    evidence_id VARCHAR(64) NOT NULL,
    asset_code VARCHAR(24) NOT NULL,
    PRIMARY KEY(owner_id,evidence_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
