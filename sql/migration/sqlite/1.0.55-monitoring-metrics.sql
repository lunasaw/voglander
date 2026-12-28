CREATE TABLE IF NOT EXISTS tb_monitor_metric_definition (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    metric_key TEXT NOT NULL UNIQUE,
    display_name TEXT NOT NULL,
    value_type TEXT NOT NULL,
    unit TEXT,
    source TEXT NOT NULL,
    sampling_interval_seconds INTEGER NOT NULL,
    freshness_sla_seconds INTEGER NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    create_time TEXT,
    update_time TEXT
);
CREATE TABLE IF NOT EXISTS tb_monitor_metric_snapshot (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id TEXT NOT NULL,
    metric_key TEXT NOT NULL,
    value NUMERIC,
    state TEXT NOT NULL,
    observed_at INTEGER NOT NULL,
    written_at TEXT NOT NULL,
    source TEXT NOT NULL,
    scope TEXT NOT NULL DEFAULT 'SYSTEM',
    device_id TEXT,
    channel_id TEXT,
    node_id TEXT,
    dimensions TEXT,
    reason TEXT,
    UNIQUE(batch_id, metric_key, scope, device_id, channel_id, node_id)
);
CREATE INDEX IF NOT EXISTS idx_monitor_snapshot_metric_time ON tb_monitor_metric_snapshot(metric_key, observed_at);
CREATE INDEX IF NOT EXISTS idx_monitor_snapshot_scope_time ON tb_monitor_metric_snapshot(scope, observed_at);
INSERT OR IGNORE INTO tb_monitor_metric_definition(metric_key, display_name, value_type, unit, source, sampling_interval_seconds, freshness_sla_seconds, enabled)
VALUES
('device.online_rate', '设备在线率', 'PERCENT', '%', 'device', 15, 45, 1),
('device.online_count', '在线设备数', 'COUNT', '台', 'device', 15, 45, 1),
('channel.online_rate', '通道在线率', 'PERCENT', '%', 'channel', 15, 45, 1),
('media.session_count', '媒体会话数', 'COUNT', '个', 'zlm', 15, 45, 1),
('zlm.node_health_rate', 'ZLM 节点健康率', 'PERCENT', '%', 'zlm', 15, 45, 1),
('alarm.open_count', '未确认告警数', 'COUNT', '条', 'alarm', 15, 45, 1),
('alarm.critical_count', '严重告警数', 'COUNT', '条', 'alarm', 15, 45, 1),
('event.recent_count', '近期设备事件数', 'COUNT', '条', 'event', 15, 45, 1);
