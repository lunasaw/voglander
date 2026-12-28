package io.github.lunasaw.voglander.service.monitoring;

import java.util.List;
import java.util.Map;

public interface MonitoringService {
    record Query(long from, long to, String scope, String deviceId, String channelId, String nodeId,
                 List<String> metricKeys) {}
    record SnapshotQuery(String metricKey, Query query, int page, int size) {}

    record Freshness(String state, Long dataAt, Long delayMs) {}
    record Source(String source, String state, Long observedAt, Long delayMs, String reason) {}
    record Metric(String metricKey, String displayName, String valueType, String unit, Number value, String state,
                  Long observedAt, Long delayMs, String source, Map<String, Object> dimensions, String reason) {}
    record Trend(String metricKey, List<TrendPoint> points) {}
    record TrendPoint(Number value, long observedAt, String state, String reason) {}
    record Dashboard(String schemaVersion, long observedAt, Freshness freshness, List<Source> sources,
                     List<Metric> metrics, List<Trend> trends) {}
    record MetricInfo(String metricKey, String displayName, String valueType, String unit) {}
    record SnapshotPage(MetricInfo metric, List<Metric> items, int page, int size, long total,
                        long observedAt, Freshness freshness) {}

    Dashboard dashboard(Query query);
    SnapshotPage snapshots(SnapshotQuery query);
    void sample();
}
