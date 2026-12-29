package io.github.lunasaw.voglander.service.monitoring;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.github.lunasaw.voglander.common.enums.monitoring.MonitoringDataState;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.repository.entity.MonitoringMetricSnapshotDO;
import io.github.lunasaw.voglander.repository.mapper.MonitoringMetricSnapshotMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class MonitoringServiceImpl implements MonitoringService {
    private static final long MAX_RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    private static final long DASHBOARD_CACHE_TTL_MS = 15_000L;
    private static final long SNAPSHOT_CACHE_TTL_MS = 30_000L;
    private static final DateTimeFormatter EVENT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSSSS'Z'")
        .withZone(ZoneOffset.UTC);

    private final MonitoringMetricSnapshotMapper snapshots;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final MediaSessionManager sessions;
    private final MediaNodeManager nodes;
    private final AlarmManager alarms;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final AtomicBoolean sampling = new AtomicBoolean();
    private final ConcurrentMap<String, Cached<Dashboard>> dashboardCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Cached<SnapshotPage>> snapshotCache = new ConcurrentHashMap<>();

    private record Cached<T>(long expiresAt, T value) {}

    @Autowired
    public MonitoringServiceImpl(MonitoringMetricSnapshotMapper snapshots, DeviceManager devices,
                                 DeviceChannelManager channels, MediaSessionManager sessions,
                                 MediaNodeManager nodes, AlarmManager alarms, DataSource dataSource) {
        this(snapshots, devices, channels, sessions, nodes, alarms, new JdbcTemplate(dataSource), Clock.systemUTC());
    }

    MonitoringServiceImpl(MonitoringMetricSnapshotMapper snapshots, DeviceManager devices,
                          DeviceChannelManager channels, MediaSessionManager sessions, MediaNodeManager nodes,
                          AlarmManager alarms, JdbcTemplate jdbc, Clock clock) {
        this.snapshots = snapshots;
        this.devices = devices;
        this.channels = channels;
        this.sessions = sessions;
        this.nodes = nodes;
        this.alarms = alarms;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Override
    @Scheduled(fixedDelayString = "${voglander.monitoring.sampling-interval-ms:15000}", initialDelayString = "${voglander.monitoring.sampling-initial-delay-ms:5000}")
    @Transactional(rollbackFor = Exception.class)
    public void sample() {
        if (!sampling.compareAndSet(false, true)) return;
        try {
            long now = clock.millis();
            String batch = UUID.randomUUID().toString();
            List<MonitoringMetricSnapshotDO> rows = collect(batch, now);
            if (!rows.isEmpty()) {
                rows.forEach(snapshots::insert);
                dashboardCache.clear();
                snapshotCache.clear();
            }
        } catch (RuntimeException failure) {
            log.warn("monitoring metric sample failed", failure);
        } finally {
            sampling.set(false);
        }
    }

    private List<MonitoringMetricSnapshotDO> collect(String batch, long now) {
        List<MonitoringMetricSnapshotDO> rows = new ArrayList<>();
        long deviceTotal = 0;
        long deviceOnline = 0;
        long channelTotal = 0;
        long channelOnline = 0;
        boolean deviceRead = true;
        try { deviceTotal = devices.count(); deviceOnline = devices.countByStatus(1); } catch (RuntimeException e) {
            deviceRead = false;
            appendUnavailable(rows, batch, "device.online_rate", "device", now, "设备来源读取失败");
            appendUnavailable(rows, batch, "device.online_count", "device", now, "设备来源读取失败");
        }
        if (deviceRead) {
            if (deviceTotal > 0) {
                append(rows, batch, "device.online_rate", BigDecimal.valueOf(deviceOnline * 100d / deviceTotal).setScale(2, RoundingMode.HALF_UP), MonitoringDataState.FRESH, "device", now, null);
                append(rows, batch, "device.online_count", BigDecimal.valueOf(deviceOnline), MonitoringDataState.FRESH, "device", now, null);
            } else {
                appendUnavailable(rows, batch, "device.online_rate", "device", now, "没有设备数据");
                append(rows, batch, "device.online_count", BigDecimal.ZERO, MonitoringDataState.FRESH, "device", now, null);
            }
        }
        boolean channelRead = true;
        try { channelTotal = channels.countByStatus(null); channelOnline = channels.countByStatus(1); } catch (RuntimeException e) {
            channelRead = false;
            appendUnavailable(rows, batch, "channel.online_rate", "channel", now, "通道来源读取失败");
        }
        if (channelRead) {
            if (channelTotal > 0) append(rows, batch, "channel.online_rate", BigDecimal.valueOf(channelOnline * 100d / channelTotal).setScale(2, RoundingMode.HALF_UP), MonitoringDataState.FRESH, "channel", now, null);
            else appendUnavailable(rows, batch, "channel.online_rate", "channel", now, "没有通道数据");
        }

        try { append(rows, batch, "media.session_count", BigDecimal.valueOf(sessions.countActiveSessions()), MonitoringDataState.FRESH, "zlm", now, null); }
        catch (RuntimeException e) { appendUnavailable(rows, batch, "media.session_count", "zlm", now, "媒体会话来源读取失败"); }
        try {
            var enabled = nodes.getEnabledNodes();
            var online = nodes.getEnabledAndOnlineNodes();
            if (enabled.isEmpty()) appendUnavailable(rows, batch, "zlm.node_health_rate", "zlm", now, "没有启用的 ZLM 节点");
            else append(rows, batch, "zlm.node_health_rate", BigDecimal.valueOf(online.size() * 100d / enabled.size()).setScale(2, RoundingMode.HALF_UP), MonitoringDataState.FRESH, "zlm", now, null);
        } catch (RuntimeException e) { appendUnavailable(rows, batch, "zlm.node_health_rate", "zlm", now, "ZLM 节点来源读取失败"); }
        try { append(rows, batch, "alarm.open_count", BigDecimal.valueOf(alarms.countOpen()), MonitoringDataState.FRESH, "alarm", now, null); append(rows, batch, "alarm.critical_count", BigDecimal.valueOf(alarms.countCriticalOpen()), MonitoringDataState.FRESH, "alarm", now, null); }
        catch (RuntimeException e) { appendUnavailable(rows, batch, "alarm.open_count", "alarm", now, "告警来源读取失败"); appendUnavailable(rows, batch, "alarm.critical_count", "alarm", now, "告警来源读取失败"); }
        try {
            long from = now - 15 * 60 * 1000L;
            String start = EVENT_TIME.format(Instant.ofEpochMilli(from));
            String end = EVENT_TIME.format(Instant.ofEpochMilli(now));
            Long count = jdbc.queryForObject("SELECT COUNT(*) FROM tb_event WHERE search_at >= ? AND search_at < ?", Long.class, start, end);
            append(rows, batch, "event.recent_count", BigDecimal.valueOf(count == null ? 0 : count), MonitoringDataState.FRESH, "event", now, null);
        } catch (RuntimeException e) { appendUnavailable(rows, batch, "event.recent_count", "event", now, "事件来源读取失败"); }
        return rows;
    }

    private void append(List<MonitoringMetricSnapshotDO> rows, String batch, String key, BigDecimal value,
                        MonitoringDataState state, String source, long observedAt, String reason) {
        MonitoringMetricSnapshotDO row = new MonitoringMetricSnapshotDO();
        row.setBatchId(batch); row.setMetricKey(key); row.setValue(value); row.setState(state.name()); row.setObservedAt(observedAt);
        row.setWrittenAt(LocalDateTime.now(clock)); row.setSource(source); row.setScope("SYSTEM"); row.setDimensions(JSON.toJSONString(Map.of("scope", "SYSTEM"))); row.setReason(reason);
        rows.add(row);
    }

    private void appendUnavailable(List<MonitoringMetricSnapshotDO> rows, String batch, String key, String source, long now, String reason) {
        append(rows, batch, key, null, MonitoringDataState.UNAVAILABLE, source, now, reason);
    }

    @Override
    public Dashboard dashboard(Query query) {
        String cacheKey = cacheKey(query);
        long now = clock.millis();
        Cached<Dashboard> cached = dashboardCache.get(cacheKey);
        if (cached != null && cached.expiresAt() > now) return cached.value();
        Dashboard result = loadDashboard(query);
        dashboardCache.put(cacheKey, new Cached<>(now + DASHBOARD_CACHE_TTL_MS, result));
        return result;
    }

    private Dashboard loadDashboard(Query query) {
        List<MonitoringMetricCatalog.Definition> definitions = selectedDefinitions(query.metricKeys());
        List<MonitoringMetricSnapshotDO> rows = selectRows(query, definitions.stream().map(MonitoringMetricCatalog.Definition::key).toList());
        Map<String, MonitoringMetricSnapshotDO> latest = rows.stream().collect(Collectors.toMap(MonitoringMetricSnapshotDO::getMetricKey, r -> r,
            (a, b) -> a.getObservedAt() >= b.getObservedAt() ? a : b, LinkedHashMap::new));
        List<Metric> metrics = definitions.stream().map(d -> toMetric(d, latest.get(d.key()), query.scope(), query.deviceId(), query.channelId(), query.nodeId())).toList();
        List<Trend> trends = definitions.stream().map(d -> new Trend(d.key(), rows.stream().filter(r -> d.key().equals(r.getMetricKey())).sorted(Comparator.comparing(MonitoringMetricSnapshotDO::getObservedAt)).map(this::toPoint).toList())).toList();
        Freshness freshness = aggregateFreshness(metrics);
        List<Source> sources = sources(rows);
        return new Dashboard("1", clock.millis(), freshness, sources, metrics, trends);
    }

    @Override
    public SnapshotPage snapshots(SnapshotQuery query) {
        String cacheKey = cacheKey(query);
        long now = clock.millis();
        Cached<SnapshotPage> cached = snapshotCache.get(cacheKey);
        if (cached != null && cached.expiresAt() > now) return cached.value();
        SnapshotPage result = loadSnapshots(query);
        snapshotCache.put(cacheKey, new Cached<>(now + SNAPSHOT_CACHE_TTL_MS, result));
        return result;
    }

    private SnapshotPage loadSnapshots(SnapshotQuery query) {
        MonitoringMetricCatalog.Definition definition = MonitoringMetricCatalog.get(query.metricKey());
        if (definition == null) throw new MonitoringMetricNotFoundException(query.metricKey());
        List<MonitoringMetricSnapshotDO> rows = selectRows(query.query(), List.of(query.metricKey()));
        long total = rows.size();
        int offset = (query.page() - 1) * query.size();
        List<Metric> items = offset >= rows.size() ? List.of() : rows.subList(offset, Math.min(rows.size(), offset + query.size())).stream()
            .map(r -> toMetric(definition, r, query.query().scope(), query.query().deviceId(), query.query().channelId(), query.query().nodeId())).toList();
        Freshness freshness = aggregateFreshness(items);
        return new SnapshotPage(new MetricInfo(definition.key(), definition.displayName(), definition.valueType().name(), definition.unit()), items, query.page(), query.size(), total, clock.millis(), freshness);
    }

    private List<MonitoringMetricSnapshotDO> selectRows(Query query, Collection<String> keys) {
        LambdaQueryWrapper<MonitoringMetricSnapshotDO> wrapper = new LambdaQueryWrapper<MonitoringMetricSnapshotDO>()
            .in(MonitoringMetricSnapshotDO::getMetricKey, keys).ge(MonitoringMetricSnapshotDO::getObservedAt, query.from()).lt(MonitoringMetricSnapshotDO::getObservedAt, query.to())
            .orderByAsc(MonitoringMetricSnapshotDO::getObservedAt);
        if (query.scope() != null) wrapper.eq(MonitoringMetricSnapshotDO::getScope, query.scope());
        if (query.deviceId() != null) wrapper.eq(MonitoringMetricSnapshotDO::getDeviceId, query.deviceId());
        if (query.channelId() != null) wrapper.eq(MonitoringMetricSnapshotDO::getChannelId, query.channelId());
        if (query.nodeId() != null) wrapper.eq(MonitoringMetricSnapshotDO::getNodeId, query.nodeId());
        return snapshots.selectList(wrapper);
    }

    private List<MonitoringMetricCatalog.Definition> selectedDefinitions(List<String> keys) {
        if (keys == null || keys.isEmpty()) return MonitoringMetricCatalog.definitions();
        return keys.stream().map(MonitoringMetricCatalog::get).filter(Objects::nonNull).toList();
    }

    private Metric toMetric(MonitoringMetricCatalog.Definition definition, MonitoringMetricSnapshotDO row, String scope,
                            String deviceId, String channelId, String nodeId) {
        if (row == null) return new Metric(definition.key(), definition.displayName(), definition.valueType().name(), definition.unit(), null, MonitoringDataState.UNKNOWN.name(), null, null, definition.source(), dimensions(scope, deviceId, channelId, nodeId), "没有可用快照");
        Long delay = row.getObservedAt() == null ? null : Math.max(0, clock.millis() - row.getObservedAt());
        String state = row.getState();
        if (MonitoringDataState.FRESH.name().equals(state) && delay != null && delay > definition.freshnessSlaSeconds() * 1000L) state = MonitoringDataState.STALE.name();
        return new Metric(definition.key(), definition.displayName(), definition.valueType().name(), definition.unit(), row.getValue(), state, row.getValue() == null ? null : row.getObservedAt(), delay, row.getSource(), dimensions(row.getScope(), row.getDeviceId(), row.getChannelId(), row.getNodeId()), row.getReason());
    }

    private Map<String, Object> dimensions(String scope, String deviceId, String channelId, String nodeId) {
        Map<String, Object> result = new LinkedHashMap<>(); result.put("scope", scope == null ? "SYSTEM" : scope);
        if (deviceId != null) result.put("deviceId", deviceId); if (channelId != null) result.put("channelId", channelId); if (nodeId != null) result.put("nodeId", nodeId); return result;
    }

    private TrendPoint toPoint(MonitoringMetricSnapshotDO row) { return new TrendPoint(row.getValue(), row.getObservedAt(), row.getState(), row.getReason()); }

    private Freshness aggregateFreshness(List<Metric> metrics) {
        if (metrics.isEmpty()) return new Freshness(MonitoringDataState.UNKNOWN.name(), null, null);
        boolean unavailable = metrics.stream().allMatch(m -> m.value() == null);
        String state = unavailable
            ? (metrics.stream().anyMatch(m -> MonitoringDataState.UNAVAILABLE.name().equals(m.state()))
                ? MonitoringDataState.UNAVAILABLE.name() : MonitoringDataState.UNKNOWN.name())
            : metrics.stream().anyMatch(m -> MonitoringDataState.UNAVAILABLE.name().equals(m.state()))
                ? MonitoringDataState.PARTIAL.name()
                : metrics.stream().anyMatch(m -> MonitoringDataState.STALE.name().equals(m.state()))
                    ? MonitoringDataState.STALE.name() : MonitoringDataState.FRESH.name();
        Long dataAt = metrics.stream().map(Metric::observedAt).filter(Objects::nonNull).max(Long::compareTo).orElse(null);
        return new Freshness(state, dataAt, dataAt == null ? null : Math.max(0, clock.millis() - dataAt));
    }

    private List<Source> sources(List<MonitoringMetricSnapshotDO> rows) {
        Map<String, MonitoringMetricSnapshotDO> latest = rows.stream().collect(Collectors.toMap(MonitoringMetricSnapshotDO::getSource, r -> r, (a, b) -> a.getObservedAt() >= b.getObservedAt() ? a : b, LinkedHashMap::new));
        return List.of("database", "redis", "zlm", "device", "channel", "alarm", "event").stream().map(source -> {
            MonitoringMetricSnapshotDO row = latest.get(source);
            if (row == null) {
                if ("database".equals(source) && !rows.isEmpty()) {
                    Long observedAt = rows.stream().map(MonitoringMetricSnapshotDO::getObservedAt).filter(Objects::nonNull)
                        .max(Long::compareTo).orElse(null);
                    Long delay = observedAt == null ? null : Math.max(0, clock.millis() - observedAt);
                    return new Source(source, MonitoringDataState.FRESH.name(), observedAt, delay, null);
                }
                String reason = "redis".equals(source) ? "首版未启用 Redis 指标来源" : "没有可用快照";
                return new Source(source, MonitoringDataState.UNKNOWN.name(), null, null, reason);
            }
            long delay = Math.max(0, clock.millis() - row.getObservedAt());
            String state = MonitoringDataState.FRESH.name();
            if (MonitoringDataState.UNAVAILABLE.name().equals(row.getState())) state = row.getState();
            else if (delay > 45_000L) state = MonitoringDataState.STALE.name();
            return new Source(source, state, row.getObservedAt(), delay, row.getReason());
        }).toList();
    }

    @Scheduled(fixedDelayString = "${voglander.monitoring.cleanup-interval-ms:3600000}", initialDelayString = "${voglander.monitoring.cleanup-initial-delay-ms:3600000}")
    public void cleanup() {
        snapshots.delete(new LambdaQueryWrapper<MonitoringMetricSnapshotDO>().lt(MonitoringMetricSnapshotDO::getObservedAt, clock.millis() - MAX_RETENTION_MS));
        dashboardCache.clear();
        snapshotCache.clear();
    }

    private String cacheKey(Query query) {
        return JSON.toJSONString(query);
    }

    private String cacheKey(SnapshotQuery query) {
        return JSON.toJSONString(query);
    }

}
