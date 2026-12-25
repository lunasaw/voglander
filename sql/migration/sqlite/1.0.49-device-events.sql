-- Voglander 设备感知事件契约 V1.0  |  SQLite 3.49 增量迁移 (1.0.49)
-- 权威来源：docs/contracts/device-event/v1/sqlite.sql (SHA-256: 8e225bdc2a58c8ec37cca7a03f750b968aefed1dbdbd3fdb440eac8e19ddd9db)
-- 顺序为来源、事件、通知。遇同名对象停止，不删除、替换或迁移数据。
-- 时间均为 UTC 定宽文本 YYYY-MM-DDTHH:mm:ss.fffffffffZ。生成列不由应用赋值。
-- DDL 以外的输入规范、状态迁移和明细清理规则见配套契约第 09–17 节。
--
-- 说明：刻意省略源空库脚本顶部的 `PRAGMA foreign_keys = ON;`。
-- 原因：`SqliteSchemaInitializer` 在单事务内执行增量迁移，SQLite 对事务内的 `PRAGMA foreign_keys = ON;`
-- 会静默忽略；运行时外键强制由应用连接初始化层及 `DeviceEventStore` 在事务外执行 `PRAGMA foreign_keys = ON`
-- 并回读确认 `= 1`（否则 fail-closed 拒绝写入）。

-- 1. 来源身份与最新有效顺序。无业务事件时也可存在。
CREATE TABLE tb_event_source_state (
    source_id                 TEXT NOT NULL CHECK (length(source_id) = 32),
    site_id                   TEXT NOT NULL CHECK (length(site_id) BETWEEN 1 AND 128),
    protocol                  TEXT NOT NULL CHECK (length(protocol) BETWEEN 1 AND 8),
    event_type                TEXT NOT NULL DEFAULT 'motion.detected' CHECK (length(event_type) BETWEEN 1 AND 32),
    device_id                 TEXT NOT NULL CHECK (length(device_id) BETWEEN 1 AND 64),
    channel_id                TEXT CHECK (length(channel_id) BETWEEN 1 AND 64),
    channel_ref               TEXT GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    registration_id           TEXT NOT NULL CHECK (length(registration_id) BETWEEN 1 AND 128),
    channel_registration_id   TEXT CHECK (length(channel_registration_id) BETWEEN 1 AND 128),
    source_fingerprint        TEXT NOT NULL CHECK (length(source_fingerprint) = 64),
    source_identity           TEXT NOT NULL CHECK (length(source_identity) BETWEEN 1 AND 16384),
    dedup_strategy            TEXT NOT NULL CHECK (length(dedup_strategy) BETWEEN 1 AND 12),
    continuity                TEXT NOT NULL CHECK (length(continuity) BETWEEN 1 AND 8),
    baseline_active           INTEGER,
    capture_epoch             INTEGER NOT NULL DEFAULT 1,
    last_sequence             TEXT CHECK (length(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            TEXT CHECK (length(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             TEXT CHECK (length(last_order_at) = 30),
    gap_reason                TEXT CHECK (length(gap_reason) BETWEEN 1 AND 24),
    gap_at                    TEXT CHECK (length(gap_at) = 30),
    state_version             INTEGER NOT NULL DEFAULT 1,
    updated_at                TEXT NOT NULL CHECK (length(updated_at) = 30),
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
) STRICT;
CREATE INDEX ix_es_asset ON tb_event_source_state (site_id, registration_id, protocol, continuity);

-- 2. 业务事件当前版本。active_slot 只在 ACTIVE 时为 1。
CREATE TABLE tb_event (
    event_id                  TEXT NOT NULL CHECK (length(event_id) = 32),
    source_id                 TEXT NOT NULL CHECK (length(source_id) = 32),
    site_id                   TEXT NOT NULL CHECK (length(site_id) BETWEEN 1 AND 128),
    protocol                  TEXT NOT NULL CHECK (length(protocol) BETWEEN 1 AND 8),
    event_type                TEXT NOT NULL DEFAULT 'motion.detected' CHECK (length(event_type) BETWEEN 1 AND 32),
    device_id                 TEXT NOT NULL CHECK (length(device_id) BETWEEN 1 AND 64),
    channel_id                TEXT CHECK (length(channel_id) BETWEEN 1 AND 64),
    channel_ref               TEXT GENERATED ALWAYS AS (COALESCE(channel_id, '')) STORED,
    device_name               TEXT CHECK (length(device_name) BETWEEN 1 AND 255),
    channel_name              TEXT CHECK (length(channel_name) BETWEEN 1 AND 255),
    source_key                TEXT CHECK (length(source_key) BETWEEN 1 AND 128),
    original_type             TEXT NOT NULL CHECK (length(original_type) BETWEEN 1 AND 1024),
    event_mode                TEXT NOT NULL CHECK (length(event_mode) BETWEEN 1 AND 8),
    status                    TEXT NOT NULL CHECK (length(status) BETWEEN 1 AND 8),
    revision                  INTEGER NOT NULL DEFAULT 1,
    active_slot               INTEGER GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END) STORED,
    occurred_at               TEXT CHECK (length(occurred_at) = 30),
    received_at               TEXT NOT NULL CHECK (length(received_at) = 30),
    updated_at                TEXT NOT NULL CHECK (length(updated_at) = 30),
    last_observed_at          TEXT CHECK (length(last_observed_at) = 30),
    ended_at                  TEXT CHECK (length(ended_at) = 30),
    search_at                 TEXT GENERATED ALWAYS AS (COALESCE(occurred_at, received_at)) STORED,
    description               TEXT CHECK (length(description) BETWEEN 1 AND 1024),
    source_level              TEXT CHECK (length(source_level) BETWEEN 1 AND 64),
    correlation_key           TEXT CHECK (length(correlation_key) = 64),
    last_sequence             TEXT CHECK (length(last_sequence) BETWEEN 1 AND 64),
    sequence_scope            TEXT CHECK (length(sequence_scope) BETWEEN 1 AND 128),
    last_order_at             TEXT CHECK (length(last_order_at) = 30),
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
) STRICT;
CREATE INDEX ix_ev_time ON tb_event (site_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_device ON tb_event (site_id, device_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_channel ON tb_event (site_id, device_id, channel_id, search_at DESC, event_id DESC);
CREATE INDEX ix_ev_resume ON tb_event (source_id, correlation_key, status);

-- 3. 长期去重凭据与可裁剪明细。清理时只置空 signal_type 至 attributes_text。
CREATE TABLE tb_event_signal (
    signal_id                 TEXT NOT NULL CHECK (length(signal_id) = 32),
    source_id                 TEXT NOT NULL CHECK (length(source_id) = 32),
    dedup_key                 TEXT NOT NULL CHECK (length(dedup_key) = 64),
    received_at               TEXT NOT NULL CHECK (length(received_at) = 30),
    outcome                   TEXT NOT NULL CHECK (length(outcome) BETWEEN 1 AND 12),
    event_id                  TEXT CHECK (length(event_id) = 32),
    event_revision            INTEGER,
    detail_cleared_at         TEXT CHECK (length(detail_cleared_at) = 30),
    signal_type               TEXT CHECK (length(signal_type) BETWEEN 1 AND 10),
    active                    INTEGER,
    original_type             TEXT CHECK (length(original_type) BETWEEN 1 AND 1024),
    occurred_at               TEXT CHECK (length(occurred_at) = 30),
    subscription_epoch        TEXT CHECK (length(subscription_epoch) BETWEEN 1 AND 128),
    source_notification_id    TEXT CHECK (length(source_notification_id) BETWEEN 1 AND 256),
    source_event_id           TEXT CHECK (length(source_event_id) BETWEEN 1 AND 256),
    source_sequence           TEXT CHECK (length(source_sequence) BETWEEN 1 AND 64),
    sequence_scope            TEXT CHECK (length(sequence_scope) BETWEEN 1 AND 128),
    attributes_text           TEXT CHECK (length(attributes_text) BETWEEN 1 AND 16384),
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
) STRICT;
CREATE INDEX ix_sg_event ON tb_event_signal (source_id, event_id, event_revision);
CREATE INDEX ix_sg_retention ON tb_event_signal (detail_cleared_at, received_at, signal_id);
