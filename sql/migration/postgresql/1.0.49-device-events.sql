-- Voglander 设备感知事件契约 V1.0  |  PostgreSQL 17 增量迁移 (1.0.49)
-- 权威来源：docs/contracts/device-event/v1/postgresql.sql (SHA-256: 753788c4131edaa0f84ae780d2885926cd7484e5530741be97585aa0bbfe83fe)
-- 顺序为来源、事件、通知。遇同名对象停止，不删除、替换或迁移数据。
-- 时间均为 UTC 定宽文本 YYYY-MM-DDTHH:mm:ss.fffffffffZ。生成列不由应用赋值。
-- DDL 以外的输入规范、状态迁移和明细清理规则见配套契约第 09–17 节。

-- 1. 来源身份与最新有效顺序。无业务事件时也可存在。
CREATE TABLE tb_event_source_state (
    source_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    site_id                   VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    protocol                  VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    event_type                VARCHAR(32) COLLATE "C" NOT NULL DEFAULT 'motion.detected' CHECK (CHAR_LENGTH(event_type) BETWEEN 1 AND 32),
    device_id                 VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    channel_id                VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(channel_id) BETWEEN 1 AND 64),
    channel_ref               VARCHAR(64) COLLATE "C" GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    registration_id           VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(registration_id) BETWEEN 1 AND 128),
    channel_registration_id   VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(channel_registration_id) BETWEEN 1 AND 128),
    source_fingerprint        VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_fingerprint) = 64),
    source_identity           TEXT COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_identity) BETWEEN 1 AND 16384),
    dedup_strategy            VARCHAR(12) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(dedup_strategy) BETWEEN 1 AND 12),
    continuity                VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(continuity) BETWEEN 1 AND 8),
    baseline_active           SMALLINT,
    capture_epoch             BIGINT NOT NULL DEFAULT 1,
    last_sequence             VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(last_order_at) = 30),
    gap_reason                VARCHAR(24) COLLATE "C" CHECK (CHAR_LENGTH(gap_reason) BETWEEN 1 AND 24),
    gap_at                    VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(gap_at) = 30),
    state_version             BIGINT NOT NULL DEFAULT 1,
    updated_at                VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    CONSTRAINT pk_es PRIMARY KEY (source_id),
    CONSTRAINT uq_es_identity UNIQUE (site_id, source_fingerprint),
    CONSTRAINT uq_es_binding UNIQUE (source_id, site_id, protocol, device_id, channel_ref),
    CONSTRAINT ck_es_type CHECK (
        event_type = 'motion.detected' AND state_version >= 1 AND capture_epoch >= 1
    ),
    CONSTRAINT ck_es_channel CHECK (
        (channel_id IS NULL AND channel_registration_id IS NULL)
        OR (channel_id IS NOT NULL AND channel_registration_id IS NOT NULL)
    ),
    CONSTRAINT ck_es_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_es_gap CHECK (
        (gap_reason IS NULL AND gap_at IS NULL)
        OR (gap_reason IS NOT NULL AND gap_at IS NOT NULL
            AND gap_reason IN ('OFFLINE','DELETED','SUBSCRIPTION_LOST','OBSERVATION_GAP'))
    ),
    CONSTRAINT ck_es_state CHECK (
        (protocol = 'GB28181' AND dedup_strategy IN ('gb1','id1') AND continuity = 'PULSE'
            AND baseline_active IS NULL AND last_sequence IS NULL AND last_order_at IS NULL AND gap_at IS NULL)
        OR (protocol = 'ONVIF' AND dedup_strategy IN ('id1','on1-seq','on1-time') AND (
            (continuity = 'LIVE' AND baseline_active IS NOT NULL AND baseline_active IN (0,1))
            OR (continuity = 'GAP' AND baseline_active IS NULL AND gap_at IS NOT NULL)
        ))
    )
);
CREATE INDEX ix_es_asset ON tb_event_source_state (site_id, registration_id, protocol, continuity);

-- 2. 业务事件当前版本。active_slot 只在 ACTIVE 时为 1。
CREATE TABLE tb_event (
    event_id                  VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(event_id) = 32),
    source_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    site_id                   VARCHAR(128) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(site_id) BETWEEN 1 AND 128),
    protocol                  VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(protocol) BETWEEN 1 AND 8),
    event_type                VARCHAR(32) COLLATE "C" NOT NULL DEFAULT 'motion.detected' CHECK (CHAR_LENGTH(event_type) BETWEEN 1 AND 32),
    device_id                 VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(device_id) BETWEEN 1 AND 64),
    channel_id                VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(channel_id) BETWEEN 1 AND 64),
    channel_ref               VARCHAR(64) COLLATE "C" GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    device_name               VARCHAR(255) COLLATE "C" CHECK (CHAR_LENGTH(device_name) BETWEEN 1 AND 255),
    channel_name              VARCHAR(255) COLLATE "C" CHECK (CHAR_LENGTH(channel_name) BETWEEN 1 AND 255),
    source_key                VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(source_key) BETWEEN 1 AND 128),
    original_type             VARCHAR(1024) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(original_type) BETWEEN 1 AND 1024),
    event_mode                VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(event_mode) BETWEEN 1 AND 8),
    status                    VARCHAR(8) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(status) BETWEEN 1 AND 8),
    revision                  BIGINT NOT NULL DEFAULT 1,
    active_slot               SMALLINT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END) STORED,
    occurred_at               VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(occurred_at) = 30),
    received_at               VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(received_at) = 30),
    updated_at                VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(updated_at) = 30),
    last_observed_at          VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(last_observed_at) = 30),
    ended_at                  VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(ended_at) = 30),
    search_at                 VARCHAR(30) COLLATE "C" GENERATED ALWAYS AS (COALESCE(occurred_at, received_at)) STORED,
    description               VARCHAR(1024) COLLATE "C" CHECK (CHAR_LENGTH(description) BETWEEN 1 AND 1024),
    source_level              VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(source_level) BETWEEN 1 AND 64),
    correlation_key           VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(correlation_key) = 64),
    last_sequence             VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(last_order_at) = 30),
    CONSTRAINT pk_ev PRIMARY KEY (event_id),
    CONSTRAINT uq_ev_source_event UNIQUE (source_id, event_id),
    CONSTRAINT uq_ev_active UNIQUE (source_id, active_slot),
    CONSTRAINT fk_ev_source FOREIGN KEY (source_id, site_id, protocol, device_id, channel_ref)
        REFERENCES tb_event_source_state (source_id, site_id, protocol, device_id, channel_ref),
    CONSTRAINT ck_ev_type CHECK (
        event_type = 'motion.detected' AND revision >= 1
        AND (channel_id IS NOT NULL OR channel_name IS NULL)
    ),
    CONSTRAINT ck_ev_seq CHECK (
        (last_sequence IS NULL AND sequence_scope IS NULL)
        OR (last_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_ev_mode CHECK (
        (protocol = 'GB28181' AND event_mode = 'INSTANT' AND status = 'OCCURRED'
            AND revision = 1 AND ended_at IS NULL AND last_observed_at IS NULL
            AND correlation_key IS NULL AND last_sequence IS NULL AND last_order_at IS NULL)
        OR (protocol = 'ONVIF' AND event_mode = 'DURATION'
            AND status IN ('ACTIVE','UNKNOWN','ENDED')
            AND (status = 'ACTIVE' OR revision >= 2)
            AND (last_sequence IS NOT NULL OR last_order_at IS NOT NULL))
    ),
    CONSTRAINT ck_ev_end CHECK (
        ended_at IS NULL OR (status = 'ENDED'
            AND last_observed_at IS NOT NULL AND ended_at = last_observed_at
            AND (occurred_at IS NULL OR ended_at >= occurred_at))
    )
);
CREATE INDEX ix_ev_time ON tb_event (site_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_device ON tb_event (site_id, device_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_channel ON tb_event (site_id, device_id, channel_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_resume ON tb_event (source_id, correlation_key, status);

-- 3. 长期去重凭据与可裁剪明细。清理时只置空 signal_type 至 attributes_text。
CREATE TABLE tb_event_signal (
    signal_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(signal_id) = 32),
    source_id                 VARCHAR(32) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(source_id) = 32),
    dedup_key                 VARCHAR(64) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(dedup_key) = 64),
    received_at               VARCHAR(30) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(received_at) = 30),
    outcome                   VARCHAR(12) COLLATE "C" NOT NULL CHECK (CHAR_LENGTH(outcome) BETWEEN 1 AND 12),
    event_id                  VARCHAR(32) COLLATE "C" CHECK (CHAR_LENGTH(event_id) = 32),
    event_revision            BIGINT,
    detail_cleared_at         VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(detail_cleared_at) = 30),
    signal_type               VARCHAR(10) COLLATE "C" CHECK (CHAR_LENGTH(signal_type) BETWEEN 1 AND 10),
    active                    SMALLINT,
    original_type             VARCHAR(1024) COLLATE "C" CHECK (CHAR_LENGTH(original_type) BETWEEN 1 AND 1024),
    occurred_at               VARCHAR(30) COLLATE "C" CHECK (CHAR_LENGTH(occurred_at) = 30),
    subscription_epoch        VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(subscription_epoch) BETWEEN 1 AND 128),
    source_notification_id    VARCHAR(256) COLLATE "C" CHECK (CHAR_LENGTH(source_notification_id) BETWEEN 1 AND 256),
    source_event_id           VARCHAR(256) COLLATE "C" CHECK (CHAR_LENGTH(source_event_id) BETWEEN 1 AND 256),
    source_sequence           VARCHAR(64) COLLATE "C" CHECK (CHAR_LENGTH(source_sequence) BETWEEN 1 AND 64),
    sequence_scope            VARCHAR(128) COLLATE "C" CHECK (CHAR_LENGTH(sequence_scope) BETWEEN 1 AND 128),
    attributes_text           TEXT COLLATE "C" CHECK (CHAR_LENGTH(attributes_text) BETWEEN 1 AND 16384),
    CONSTRAINT pk_sg PRIMARY KEY (signal_id),
    CONSTRAINT uq_sg_dedup UNIQUE (source_id, dedup_key),
    CONSTRAINT fk_sg_source FOREIGN KEY (source_id) REFERENCES tb_event_source_state (source_id),
    CONSTRAINT fk_sg_event FOREIGN KEY (source_id, event_id) REFERENCES tb_event (source_id, event_id),
    CONSTRAINT ck_sg_outcome CHECK (
        (outcome = 'BASELINE' AND event_id IS NULL AND event_revision IS NULL)
        OR (event_id IS NOT NULL AND event_revision IS NOT NULL AND (
            (outcome = 'CREATED' AND event_revision = 1)
            OR (outcome = 'UPDATED' AND event_revision >= 2)
            OR (outcome = 'OBSERVED' AND event_revision >= 1)
        ))
    ),
    CONSTRAINT ck_sg_seq CHECK (
        (source_sequence IS NULL AND sequence_scope IS NULL)
        OR (source_sequence IS NOT NULL AND sequence_scope IS NOT NULL)
    ),
    CONSTRAINT ck_sg_detail CHECK (
        (detail_cleared_at IS NULL AND signal_type IS NOT NULL AND original_type IS NOT NULL
            AND (
                (signal_type = 'TRIGGER' AND active IS NULL AND outcome = 'CREATED')
                OR (signal_type = 'ACTIVE' AND active IS NOT NULL AND active = 1)
                OR (signal_type = 'INACTIVE' AND active IS NOT NULL AND active = 0
                    AND outcome IN ('UPDATED','BASELINE'))
                OR (signal_type = 'SNAPSHOT' AND active IS NOT NULL AND active IN (0,1)
                    AND outcome = 'BASELINE')
            ))
        OR (detail_cleared_at IS NOT NULL AND detail_cleared_at >= received_at
            AND signal_type IS NULL AND active IS NULL AND original_type IS NULL AND occurred_at IS NULL
            AND subscription_epoch IS NULL AND source_notification_id IS NULL AND source_event_id IS NULL
            AND source_sequence IS NULL AND sequence_scope IS NULL AND attributes_text IS NULL)
    )
);
CREATE INDEX ix_sg_event ON tb_event_signal (source_id, event_id, event_revision);
CREATE INDEX ix_sg_retention ON tb_event_signal (detail_cleared_at, received_at, signal_id);
