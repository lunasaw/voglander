package io.github.lunasaw.voglander.service.monitoring;

import io.github.lunasaw.voglander.common.enums.monitoring.MonitoringValueType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Frozen first-version metric definitions. */
public final class MonitoringMetricCatalog {
    public record Definition(String key, String displayName, MonitoringValueType valueType, String unit, String source,
                             int samplingIntervalSeconds, int freshnessSlaSeconds) {}

    private static final List<Definition> DEFINITIONS = List.of(
        new Definition("device.online_rate", "设备在线率", MonitoringValueType.PERCENT, "%", "device", 15, 45),
        new Definition("device.online_count", "在线设备数", MonitoringValueType.COUNT, "台", "device", 15, 45),
        new Definition("channel.online_rate", "通道在线率", MonitoringValueType.PERCENT, "%", "channel", 15, 45),
        new Definition("media.session_count", "媒体会话数", MonitoringValueType.COUNT, "个", "zlm", 15, 45),
        new Definition("zlm.node_health_rate", "ZLM 节点健康率", MonitoringValueType.PERCENT, "%", "zlm", 15, 45),
        new Definition("alarm.open_count", "未确认告警数", MonitoringValueType.COUNT, "条", "alarm", 15, 45),
        new Definition("alarm.critical_count", "严重告警数", MonitoringValueType.COUNT, "条", "alarm", 15, 45),
        new Definition("event.recent_count", "近期设备事件数", MonitoringValueType.COUNT, "条", "event", 15, 45)
    );

    private static final Map<String, Definition> BY_KEY = definitionsByKey();

    private MonitoringMetricCatalog() {}

    public static List<Definition> definitions() { return DEFINITIONS; }

    public static Definition get(String key) { return BY_KEY.get(key); }

    private static Map<String, Definition> definitionsByKey() {
        Map<String, Definition> result = new LinkedHashMap<>();
        for (Definition definition : DEFINITIONS) result.put(definition.key(), definition);
        return Map.copyOf(result);
    }
}
