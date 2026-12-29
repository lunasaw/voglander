package io.github.lunasaw.voglander.common.monitoring;

import java.util.Arrays;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** First-version system monitoring metric definitions. */
public enum MonitoringMetric {
    DEVICE_ONLINE_RATE("device.online_rate", "设备在线率", "PERCENT", "%", "device"),
    DEVICE_ONLINE_COUNT("device.online_count", "在线设备数", "COUNT", "台", "device"),
    CHANNEL_ONLINE_RATE("channel.online_rate", "通道在线率", "PERCENT", "%", "channel"),
    MEDIA_SESSION_COUNT("media.session_count", "媒体会话数", "COUNT", "个", "zlm"),
    ZLM_NODE_HEALTH_RATE("zlm.node_health_rate", "ZLM 节点健康率", "PERCENT", "%", "zlm"),
    ALARM_OPEN_COUNT("alarm.open_count", "未确认告警数", "COUNT", "条", "alarm"),
    ALARM_CRITICAL_COUNT("alarm.critical_count", "严重告警数", "COUNT", "条", "alarm"),
    EVENT_RECENT_COUNT("event.recent_count", "近期设备事件数", "COUNT", "条", "event");

    public static final long SAMPLE_PERIOD_MS = 15_000L;
    public static final long FRESHNESS_SLA_MS = 45_000L;
    public static final long RETENTION_MS = 7 * 24 * 60 * 60 * 1000L;
    public static final long AGGREGATE_CACHE_TTL_MS = 15_000L;
    public static final long SNAPSHOT_CACHE_TTL_MS = 30_000L;

    private static final Map<String, MonitoringMetric> BY_KEY = Arrays.stream(values())
        .collect(Collectors.toUnmodifiableMap(MonitoringMetric::getKey, Function.identity()));

    private final String key;
    private final String displayName;
    private final String valueType;
    private final String unit;
    private final String source;

    MonitoringMetric(String key, String displayName, String valueType, String unit, String source) {
        this.key = key;
        this.displayName = displayName;
        this.valueType = valueType;
        this.unit = unit;
        this.source = source;
    }

    public String getKey() { return key; }
    public String getDisplayName() { return displayName; }
    public String getValueType() { return valueType; }
    public String getUnit() { return unit; }
    public String getSource() { return source; }

    public static MonitoringMetric fromKey(String key) {
        return BY_KEY.get(key);
    }
}
