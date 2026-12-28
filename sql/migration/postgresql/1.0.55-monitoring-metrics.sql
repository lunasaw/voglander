CREATE TABLE IF NOT EXISTS tb_monitor_metric_definition (
    id BIGSERIAL PRIMARY KEY,
    metric_key VARCHAR(128) NOT NULL UNIQUE,
    display_name VARCHAR(255) NOT NULL,
    value_type VARCHAR(16) NOT NULL,
    unit VARCHAR(32),
    source VARCHAR(64) NOT NULL,
    sampling_interval_seconds INTEGER NOT NULL,
    freshness_sla_seconds INTEGER NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    create_time TIMESTAMP,
    update_time TIMESTAMP
);
CREATE TABLE IF NOT EXISTS tb_monitor_metric_snapshot (
    id BIGSERIAL PRIMARY KEY,
    batch_id VARCHAR(64) NOT NULL,
    metric_key VARCHAR(128) NOT NULL,
    value NUMERIC(20,6),
    state VARCHAR(16) NOT NULL,
    observed_at BIGINT NOT NULL,
    written_at TIMESTAMP NOT NULL,
    source VARCHAR(64) NOT NULL,
    scope VARCHAR(16) NOT NULL DEFAULT 'SYSTEM',
    device_id VARCHAR(128),
    channel_id VARCHAR(128),
    node_id VARCHAR(128),
    dimensions TEXT,
    reason VARCHAR(512),
    CONSTRAINT uk_monitor_snapshot_batch UNIQUE(batch_id, metric_key, scope, device_id, channel_id, node_id)
);
CREATE INDEX IF NOT EXISTS idx_monitor_snapshot_metric_time ON tb_monitor_metric_snapshot(metric_key, observed_at);
CREATE INDEX IF NOT EXISTS idx_monitor_snapshot_scope_time ON tb_monitor_metric_snapshot(scope, observed_at);
INSERT INTO tb_monitor_metric_definition(metric_key, display_name, value_type, unit, source, sampling_interval_seconds, freshness_sla_seconds, enabled)
VALUES
('device.online_rate', '设备在线率', 'PERCENT', '%', 'device', 15, 45, 1),
('device.online_count', '在线设备数', 'COUNT', '台', 'device', 15, 45, 1),
('channel.online_rate', '通道在线率', 'PERCENT', '%', 'channel', 15, 45, 1),
('media.session_count', '媒体会话数', 'COUNT', '个', 'zlm', 15, 45, 1),
('zlm.node_health_rate', 'ZLM 节点健康率', 'PERCENT', '%', 'zlm', 15, 45, 1),
('alarm.open_count', '未确认告警数', 'COUNT', '条', 'alarm', 15, 45, 1),
('alarm.critical_count', '严重告警数', 'COUNT', '条', 'alarm', 15, 45, 1),
('event.recent_count', '近期设备事件数', 'COUNT', '条', 'event', 15, 45, 1)
ON CONFLICT (metric_key) DO NOTHING;
