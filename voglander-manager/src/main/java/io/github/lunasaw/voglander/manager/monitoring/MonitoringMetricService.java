package io.github.lunasaw.voglander.manager.monitoring;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.github.lunasaw.voglander.common.monitoring.MonitoringMetric;
import io.github.lunasaw.voglander.common.monitoring.MonitoringState;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.service.AlarmService;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.manager.service.MediaSessionService;
import io.github.lunasaw.voglander.manager.service.MonitoringMetricSnapshotService;
import io.github.lunasaw.voglander.repository.entity.AlarmDO;
import io.github.lunasaw.voglander.repository.entity.DeviceChannelDO;
import io.github.lunasaw.voglander.repository.entity.DeviceDO;
import io.github.lunasaw.voglander.repository.entity.MediaNodeDO;
import io.github.lunasaw.voglander.repository.entity.MediaSessionDO;
import io.github.lunasaw.voglander.repository.entity.MonitoringMetricSnapshotDO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Collects and reads monitoring snapshots. The sampler is deliberately process-local for V1.
 * A failed source is represented in its own observations and cannot discard successful sources.
 */
@Slf4j
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class MonitoringMetricService {
    private static final String SYSTEM_SCOPE = "SYSTEM";
    private static final long RECENT_EVENT_WINDOW_MS = 24 * 60 * 60 * 1000L;
    private static final DateTimeFormatter EVENT_TIME_FORMATTER = DateTimeFormatter
        .ofPattern("uuuu-MM-dd'T'HH:mm:ss.nnnnnnnnn'Z'")
        .withZone(ZoneOffset.UTC);

    private final MonitoringMetricSnapshotService snapshots;
    private final DeviceService devices;
    private final DeviceChannelService channels;
    private final MediaSessionService mediaSessions;
    private final MediaNodeService mediaNodes;
    private final AlarmService alarms;
    private final ObjectProvider<JdbcTemplate> jdbc;
    private final ObjectProvider<StringRedisTemplate> redis;
    private final AtomicBoolean sampling = new AtomicBoolean();
    private volatile boolean databaseReady;
    private volatile String databaseFailure;
    private final Map<String, TimedValue<DashboardView>> dashboardCache = new ConcurrentHashMap<>();
    private final Map<String, TimedValue<SnapshotPage>> snapshotCache = new ConcurrentHashMap<>();

    public MonitoringMetricService(MonitoringMetricSnapshotService snapshots,
                                   DeviceService devices,
                                   DeviceChannelService channels,
                                   MediaSessionService mediaSessions,
                                   MediaNodeService mediaNodes,
                                   AlarmService alarms,
                                   ObjectProvider<JdbcTemplate> jdbc,
                                   ObjectProvider<StringRedisTemplate> redis) {
        this.snapshots = snapshots;
        this.devices = devices;
        this.channels = channels;
        this.mediaSessions = mediaSessions;
        this.mediaNodes = mediaNodes;
        this.alarms = alarms;
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @Scheduled(fixedDelay = MonitoringMetric.SAMPLE_PERIOD_MS)
    public void scheduledSample() {
        sampleNow();
    }

    @Scheduled(cron = "0 0 * * * *")
    public void scheduledCleanup() {
        cleanupExpired();
    }

    /** Run one sample batch. A second in-process invocation is ignored while the first is active. */
    @Transactional
    public void sampleNow() {
        if (!sampling.compareAndSet(false, true)) return;
        try {
            long observedAt = System.currentTimeMillis();
            List<Observation> output = new ArrayList<>();
            SourceCapture database = capture("database", () -> {
                // Device and channel queries below are independently guarded. This probe only
                // confirms that the application data source is usable.
                devices.count();
                return null;
            });
            databaseReady = database.reason == null;
            databaseFailure = database.reason;
            SourceCapture device = capture("device", () -> {
                long total = devices.count();
                long online = devices.count(new LambdaQueryWrapper<DeviceDO>().eq(DeviceDO::getStatus, 1));
                return List.of(
                    value(MonitoringMetric.DEVICE_ONLINE_RATE, total == 0 ? null : online * 100D / total, null),
                    value(MonitoringMetric.DEVICE_ONLINE_COUNT, (double) online, null));
            });
            SourceCapture channel = capture("channel", () -> {
                long total = channels.count();
                long online = channels.count(new LambdaQueryWrapper<DeviceChannelDO>().eq(DeviceChannelDO::getStatus, 1));
                return List.of(value(MonitoringMetric.CHANNEL_ONLINE_RATE, total == 0 ? null : online * 100D / total, null));
            });
            SourceCapture zlm = capture("zlm", () -> {
                long sessions = mediaSessions.count(new LambdaQueryWrapper<MediaSessionDO>().eq(MediaSessionDO::getStatus, 1));
                List<MediaNodeDO> enabled = mediaNodes.list(new LambdaQueryWrapper<MediaNodeDO>().eq(MediaNodeDO::getEnabled, true));
                long healthy = enabled.stream().filter(this::healthyNode).count();
                Double rate = enabled.isEmpty() ? null : healthy * 100D / enabled.size();
                return List.of(value(MonitoringMetric.MEDIA_SESSION_COUNT, (double) sessions, null),
                    value(MonitoringMetric.ZLM_NODE_HEALTH_RATE, rate, null));
            });
            SourceCapture alarm = capture("alarm", () -> {
                long open = alarms.count(new LambdaQueryWrapper<AlarmDO>().eq(AlarmDO::getAckStatus, 0));
                long critical = alarms.count(new LambdaQueryWrapper<AlarmDO>().eq(AlarmDO::getAckStatus, 0).eq(AlarmDO::getAlarmLevel, 4));
                return List.of(value(MonitoringMetric.ALARM_OPEN_COUNT, (double) open, null),
                    value(MonitoringMetric.ALARM_CRITICAL_COUNT, (double) critical, null));
            });
            SourceCapture event = capture("event", this::recentEventCount);
            for (SourceCapture capture : List.of(device, channel, zlm, alarm, event)) {
                if (capture.values != null) output.addAll(capture.values);
                else for (MonitoringMetric metric : metricsFor(capture.source))
                    output.add(value(metric, null, capture.reason));
            }
            // Persist all eight definitions, including null values and source failure reasons.
            for (Observation item : output) persist(item, observedAt);
            dashboardCache.clear();
            snapshotCache.clear();
            // A database failure is surfaced as a source status through the synthetic observation.
            if (database.reason != null) {
                log.warn("Monitoring database source failed: {}", database.reason);
            }
        } finally {
            sampling.set(false);
        }
    }

    public DashboardView dashboard(Query query) {
        String key = query.cacheKey();
        TimedValue<DashboardView> cached = dashboardCache.get(key);
        if (cached != null && !cached.expired()) return cached.value;
        long now = System.currentTimeMillis();
        long from = query.from(now);
        long to = query.to(now);
        List<MonitoringMetricSnapshotDO> rows = snapshots.list(new LambdaQueryWrapper<MonitoringMetricSnapshotDO>()
            .ge(MonitoringMetricSnapshotDO::getObservedAt, from)
            .lt(MonitoringMetricSnapshotDO::getObservedAt, to)
            .orderByAsc(MonitoringMetricSnapshotDO::getObservedAt));
        Map<String, List<MonitoringMetricSnapshotDO>> grouped = group(rows, query.metricKeys());
        List<MetricView> metrics = new ArrayList<>();
        List<TrendView> trends = new ArrayList<>();
        for (MonitoringMetric metric : selectedMetrics(query.metricKeys())) {
            List<MonitoringMetricSnapshotDO> values = grouped.getOrDefault(metric.getKey(), List.of());
            MonitoringMetricSnapshotDO latest = values.stream().max(Comparator.comparing(MonitoringMetricSnapshotDO::getObservedAt)).orElse(null);
            metrics.add(toMetric(metric, latest, now));
            trends.add(new TrendView(metric.getKey(), values.stream().map(row -> toPoint(row, now)).toList()));
        }
        Freshness freshness = freshness(grouped.values().stream().flatMap(List::stream).toList(), now);
        DashboardView result = new DashboardView("1", now, freshness, sourceStatuses(grouped, now), metrics, trends);
        dashboardCache.put(key, new TimedValue<>(result, System.currentTimeMillis() + MonitoringMetric.AGGREGATE_CACHE_TTL_MS));
        return result;
    }

    public SnapshotPage snapshots(String metricKey, Query query) {
        MonitoringMetric metric = MonitoringMetric.fromKey(metricKey);
        if (metric == null) throw new MonitoringNotFoundException("指标不存在");
        String key = metricKey + ":" + query.cacheKey();
        TimedValue<SnapshotPage> cached = snapshotCache.get(key);
        if (cached != null && !cached.expired()) return cached.value;
        long now = System.currentTimeMillis();
        long from = query.from(now);
        long to = query.to(now);
        List<MonitoringMetricSnapshotDO> rows = snapshots.list(new LambdaQueryWrapper<MonitoringMetricSnapshotDO>()
            .eq(MonitoringMetricSnapshotDO::getMetricKey, metricKey)
            .ge(MonitoringMetricSnapshotDO::getObservedAt, from)
            .lt(MonitoringMetricSnapshotDO::getObservedAt, to)
            .orderByAsc(MonitoringMetricSnapshotDO::getObservedAt));
        int page = query.page();
        int size = query.size();
        int start = Math.min(rows.size(), (page - 1) * size);
        int end = Math.min(rows.size(), start + size);
        List<MonitoringMetricSnapshotDO> selected = rows.subList(start, end);
        SnapshotPage result = new SnapshotPage(new MetricDefinitionView(metric.getKey(), metric.getDisplayName(), metric.getValueType(), metric.getUnit()),
            selected.stream().map(row -> toPoint(row, now)).toList(), page, size, rows.size(), now, freshness(rows, now));
        snapshotCache.put(key, new TimedValue<>(result, System.currentTimeMillis() + MonitoringMetric.SNAPSHOT_CACHE_TTL_MS));
        return result;
    }

    public void cleanupExpired() {
        long cutoff = System.currentTimeMillis() - MonitoringMetric.RETENTION_MS;
        snapshots.remove(new LambdaQueryWrapper<MonitoringMetricSnapshotDO>().lt(MonitoringMetricSnapshotDO::getObservedAt, cutoff));
        dashboardCache.clear();
        snapshotCache.clear();
    }

    private void persist(Observation item, long observedAt) {
        MonitoringMetricSnapshotDO row = new MonitoringMetricSnapshotDO();
        row.setMetricKey(item.metric.getKey());
        row.setValue(item.value);
        row.setState(item.state.name());
        row.setObservedAt(observedAt);
        row.setDelayMs(item.value == null ? null : 0L);
        row.setSource(item.metric.getSource());
        row.setDimensions(JSON.toJSONString(Map.of("scope", SYSTEM_SCOPE)));
        row.setReason(item.reason);
        row.setCreatedAt(LocalDateTime.now());
        snapshots.save(row);
    }

    private Observation value(MonitoringMetric metric, Double value, String reason) {
        return new Observation(metric, value, value == null ? MonitoringState.UNKNOWN : MonitoringState.FRESH, reason);
    }

    private SourceCapture capture(String source, Supplier<List<Observation>> supplier) {
        try {
            return new SourceCapture(source, supplier.get(), null);
        } catch (Exception ex) {
            String reason = safeReason(ex);
            log.warn("Monitoring source {} failed: {}", source, reason);
            return new SourceCapture(source, null, reason);
        }
    }

    private List<Observation> recentEventCount() {
        JdbcTemplate template = jdbc.getIfAvailable();
        if (template == null) throw new IllegalStateException("事件数据源未配置");
        long cutoff = System.currentTimeMillis() - RECENT_EVENT_WINDOW_MS;
        String cutoffUtc30 = EVENT_TIME_FORMATTER.format(Instant.ofEpochMilli(cutoff));
        Long count = template.queryForObject("SELECT COUNT(*) FROM tb_event WHERE received_at >= ?", Long.class, cutoffUtc30);
        return List.of(value(MonitoringMetric.EVENT_RECENT_COUNT, count == null ? 0D : count.doubleValue(), null));
    }

    private boolean healthyNode(MediaNodeDO node) {
        if (!Boolean.TRUE.equals(node.getEnabled()) || !Integer.valueOf(1).equals(node.getStatus()) || node.getKeepalive() == null) return false;
        long stamp = node.getKeepalive() < 10_000_000_000L ? node.getKeepalive() * 1000L : node.getKeepalive();
        return stamp >= System.currentTimeMillis() - MonitoringMetric.FRESHNESS_SLA_MS && stamp <= System.currentTimeMillis() + 5_000L;
    }

    private List<MonitoringMetric> metricsFor(String source) {
        return Arrays.stream(MonitoringMetric.values()).filter(metric -> metric.getSource().equals(source)).toList();
    }

    private Map<String, List<MonitoringMetricSnapshotDO>> group(List<MonitoringMetricSnapshotDO> rows, List<String> keys) {
        Map<String, List<MonitoringMetricSnapshotDO>> grouped = new LinkedHashMap<>();
        for (MonitoringMetricSnapshotDO row : rows) {
            if (keys.isEmpty() || keys.contains(row.getMetricKey())) grouped.computeIfAbsent(row.getMetricKey(), ignored -> new ArrayList<>()).add(row);
        }
        return grouped;
    }

    private List<MonitoringMetric> selectedMetrics(List<String> keys) {
        if (keys.isEmpty()) return List.of(MonitoringMetric.values());
        return keys.stream().map(MonitoringMetric::fromKey).filter(Objects::nonNull).toList();
    }

    private MetricView toMetric(MonitoringMetric metric, MonitoringMetricSnapshotDO row, long now) {
        if (row == null) return new MetricView(metric.getKey(), metric.getDisplayName(), metric.getValueType(), metric.getUnit(), null,
            MonitoringState.UNKNOWN, null, null, metric.getSource(), Map.of("scope", SYSTEM_SCOPE), "没有可用快照");
        MonitoringState state = effectiveState(row, now);
        return new MetricView(metric.getKey(), metric.getDisplayName(), metric.getValueType(), metric.getUnit(), row.getValue(), state,
            row.getObservedAt(), delay(row, now), row.getSource(), dimensions(row), row.getReason());
    }

    private PointView toPoint(MonitoringMetricSnapshotDO row, long now) {
        return new PointView(row.getValue(), row.getObservedAt(), effectiveState(row, now), row.getReason());
    }

    private MonitoringState effectiveState(MonitoringMetricSnapshotDO row, long now) {
        MonitoringState state = parseState(row.getState());
        if (state == MonitoringState.FRESH && now - row.getObservedAt() > MonitoringMetric.FRESHNESS_SLA_MS) return MonitoringState.STALE;
        return state;
    }

    private Long delay(MonitoringMetricSnapshotDO row, long now) {
        return row.getObservedAt() == null ? null : Math.max(0L, now - row.getObservedAt());
    }

    private Freshness freshness(List<MonitoringMetricSnapshotDO> rows, long now) {
        if (rows.isEmpty()) return new Freshness(MonitoringState.UNKNOWN, null, null);
        MonitoringMetricSnapshotDO latest = rows.stream().max(Comparator.comparing(MonitoringMetricSnapshotDO::getObservedAt)).orElse(null);
        MonitoringState state = effectiveState(latest, now);
        if (rows.stream().anyMatch(row -> effectiveState(row, now) == MonitoringState.UNAVAILABLE)) state = MonitoringState.PARTIAL;
        if (rows.stream().anyMatch(row -> effectiveState(row, now) == MonitoringState.UNKNOWN) && state == MonitoringState.FRESH) state = MonitoringState.PARTIAL;
        return new Freshness(state, latest.getObservedAt(), delay(latest, now));
    }

    private List<SourceView> sourceStatuses(Map<String, List<MonitoringMetricSnapshotDO>> grouped, long now) {
        List<SourceView> result = new ArrayList<>();
        for (String source : List.of("database", "redis", "zlm", "device", "channel", "alarm", "event")) {
            List<MonitoringMetricSnapshotDO> rows = grouped.values().stream().flatMap(List::stream)
                .filter(row -> source.equals(row.getSource())).toList();
            // Database and Redis are infrastructure sources rather than metric owners. A
            // successful sample makes the database source fresh, and an absent Redis bean is
            // explicitly reported as unavailable so the dashboard does not imply a zero value.
            if (rows.isEmpty() && "database".equals(source)) {
                MonitoringState state = databaseReady ? MonitoringState.FRESH : MonitoringState.UNAVAILABLE;
                result.add(new SourceView(source, state, databaseReady ? now : null, databaseReady ? 0L : null,
                    databaseReady ? null : databaseFailure));
                continue;
            }
            if (rows.isEmpty() && "redis".equals(source) && redis.getIfAvailable() == null) {
                result.add(new SourceView(source, MonitoringState.UNAVAILABLE, null, null, "Redis 未配置"));
                continue;
            }
            if (rows.isEmpty() && "redis".equals(source)) {
                result.add(new SourceView(source, MonitoringState.FRESH, now, 0L, null));
                continue;
            }
            if (rows.isEmpty()) result.add(new SourceView(source, MonitoringState.UNKNOWN, null, null, "没有可用快照"));
            else {
                MonitoringMetricSnapshotDO latest = rows.stream().max(Comparator.comparing(MonitoringMetricSnapshotDO::getObservedAt)).orElseThrow();
                result.add(new SourceView(source, effectiveState(latest, now), latest.getObservedAt(), delay(latest, now), latest.getReason()));
            }
        }
        return result;
    }

    private Map<String, Object> dimensions(MonitoringMetricSnapshotDO row) {
        if (row.getDimensions() == null || row.getDimensions().isBlank()) return Map.of("scope", SYSTEM_SCOPE);
        try { return JSON.parseObject(row.getDimensions()); } catch (Exception ignored) { return Map.of("scope", SYSTEM_SCOPE); }
    }

    private MonitoringState parseState(String value) {
        try { return MonitoringState.valueOf(value); } catch (Exception ignored) { return MonitoringState.UNKNOWN; }
    }

    private static String safeReason(Exception ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? "来源读取失败" : message.replaceAll("[\\r\\n\\t]", " ");
    }

    public record Query(Long from, Long to, String range, String scope, String deviceId, String channelId, String nodeId,
                        List<String> metricKeys, int page, int size) {
        public Query {
            metricKeys = metricKeys == null ? List.of() : List.copyOf(metricKeys);
        }
        public long from(long now) { return from != null ? from : now - rangeMillis(range == null ? "24h" : range); }
        public long to(long now) { return to != null ? to : now; }
        public String cacheKey() { return new StringJoiner("|").add(String.valueOf(from)).add(String.valueOf(to)).add(String.valueOf(range)).add(String.valueOf(scope)).add(String.valueOf(deviceId)).add(String.valueOf(channelId)).add(String.valueOf(nodeId)).add(String.join(",", metricKeys)).add(String.valueOf(page)).add(String.valueOf(size)).toString(); }
        public static long rangeMillis(String value) { return switch (value) { case "15m" -> 15 * 60_000L; case "1h" -> 60 * 60_000L; case "6h" -> 6 * 60 * 60_000L; case "24h" -> 24 * 60 * 60_000L; case "7d" -> 7 * 24 * 60 * 60_000L; default -> throw new MonitoringValidationException("range", "时间范围参数无效"); }; }
    }

    public record DashboardView(String schemaVersion, long observedAt, Freshness freshness, List<SourceView> sources,
                                List<MetricView> metrics, List<TrendView> trends) {}
    public record Freshness(MonitoringState state, Long dataAt, Long delayMs) {}
    public record SourceView(String source, MonitoringState state, Long observedAt, Long delayMs, String reason) {}
    public record MetricView(String metricKey, String displayName, String valueType, String unit, Double value,
                             MonitoringState state, Long observedAt, Long delayMs, String source,
                             Map<String, Object> dimensions, String reason) {}
    public record PointView(Double value, Long observedAt, MonitoringState state, String reason) {}
    public record TrendView(String metricKey, List<PointView> points) {}
    public record MetricDefinitionView(String metricKey, String displayName, String valueType, String unit) {}
    public record SnapshotPage(MetricDefinitionView metric, List<PointView> items, int page, int size, long total,
                               long observedAt, Freshness freshness) {}

    private record Observation(MonitoringMetric metric, Double value, MonitoringState state, String reason) {}
    private record SourceCapture(String source, List<Observation> values, String reason) {}
    private record TimedValue<T>(T value, long expiresAt) { boolean expired() { return System.currentTimeMillis() >= expiresAt; } }

    public static class MonitoringValidationException extends RuntimeException {
        private final String field;

        public MonitoringValidationException(String message) {
            this("request", message);
        }

        public MonitoringValidationException(String field, String message) {
            super(message);
            this.field = field;
        }

        public String field() {
            return field;
        }
    }
    public static class MonitoringNotFoundException extends RuntimeException { public MonitoringNotFoundException(String message) { super(message); } }
}
