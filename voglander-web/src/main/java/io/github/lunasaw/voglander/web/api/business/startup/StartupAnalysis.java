package io.github.lunasaw.voglander.web.api.business.startup;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.web.api.device.map.AmapBusinessSettings;
import io.github.lunasaw.voglander.web.config.ProtocolLabRuntimeSettings;
import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Bounded passive/first-party startup probes. The HTTP endpoint never dials a destination. */
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class StartupAnalysis {
    private static final Duration HEARTBEAT_FRESH = Duration.ofSeconds(35);
    private static final Duration STARTUP_GRACE = Duration.ofSeconds(45);
    private static final Duration OBSERVATION_TTL = Duration.ofSeconds(15);

    enum Id {
        DATABASE("database"), REDIS("redis"), ZLM("zlm"), PROTOCOL_LAB("protocolLab"),
        AMAP_BASEMAP("amapBasemap"), AMAP_ROUTING("amapRouting");
        final String json;
        Id(String json) { this.json = json; }
    }

    public enum State { UP, STARTING, DOWN, NOT_CONFIGURED, DISABLED, CONFIGURED }
    public record Item(String id, State status, String reason, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant observedAt, Integer configuredCount, Integer healthyCount) {}
    public record Snapshot(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant observedAt, List<Item> items) {}

    // At most six jobs regardless of admin refresh rate, with no repeated admission while an individual probe is blocked.
    private final ThreadPoolExecutor probes = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(Id.values().length), runnable -> {
            Thread thread = new Thread(runnable, "startup-analysis");
            thread.setDaemon(true);
            return thread;
        });
    private final Set<Id> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<Id, Item> latest = new ConcurrentHashMap<>();
    private final Instant booted = Instant.now();
    private final ObjectProvider<DataSource> db;
    private final ObjectProvider<StringRedisTemplate> redis;
    private final MediaNodeManager nodes;
    private final ProtocolLabRuntimeSettings protocol;
    private final AmapBusinessSettings amap;
    private final boolean amapEnabled;

    public StartupAnalysis(ObjectProvider<DataSource> db, @Qualifier("stringRedisTemplate") ObjectProvider<StringRedisTemplate> redis,
        MediaNodeManager nodes, ProtocolLabRuntimeSettings protocol, AmapBusinessSettings amap,
        @Value("${voglander.device-map.enabled:false}") boolean amapEnabled) {
        this.db = db;
        this.redis = redis;
        this.nodes = nodes;
        this.protocol = protocol;
        this.amap = amap;
        this.amapEnabled = amapEnabled;
    }

    @Scheduled(fixedDelay = 5_000)
    public void refresh() {
        for (Id id : Id.values()) {
            if (!inFlight.add(id)) continue;
            try {
                probes.execute(() -> {
                    try { latest.put(id, observe(id)); }
                    catch (Exception ex) { latest.put(id, simple(id, State.DOWN, "PROBE_FAILED")); }
                    finally { inFlight.remove(id); }
                });
            } catch (java.util.concurrent.RejectedExecutionException shutdown) {
                inFlight.remove(id);
            }
        }
    }

    public Snapshot snapshot() {
        Instant now = Instant.now();
        return new Snapshot(now, Arrays.stream(Id.values()).map(id -> {
            Item item = latest.get(id);
            if (item == null && now.isBefore(booted.plus(STARTUP_GRACE))) {
                return new Item(id.json, State.STARTING, "CHECK_PENDING", null, null, null);
            }
            if (item == null || now.isAfter(item.observedAt().plus(OBSERVATION_TTL))) {
                return new Item(id.json, State.DOWN, "DEADLINE_EXCEEDED", item == null ? null : item.observedAt(),
                    item == null ? null : item.configuredCount(), null);
            }
            return item;
        }).toList());
    }

    private Item observe(Id id) throws Exception {
        return switch (id) {
            case DATABASE -> {
                DataSource source = db.getIfAvailable();
                if (source == null) yield simple(id, State.NOT_CONFIGURED, "NOT_CONFIGURED");
                try (Connection conn = source.getConnection()) {
                    yield observation(id, conn.isValid(1));
                }
            }
            case REDIS -> {
                StringRedisTemplate template = redis.getIfAvailable();
                if (template == null || template.getConnectionFactory() == null) {
                    yield simple(id, State.NOT_CONFIGURED, "NOT_CONFIGURED");
                }
                try (RedisConnection connection = template.getConnectionFactory().getConnection()) {
                    yield observation(id, "PONG".equalsIgnoreCase(connection.ping()));
                }
            }
            case ZLM -> mediaState(nodes.getEnabledNodes(), booted, Instant.now());
            case PROTOCOL_LAB -> !protocol.available()
                ? simple(id, State.NOT_CONFIGURED, "NOT_CONFIGURED")
                : protocol.active() ? simple(id, State.CONFIGURED, "RUNTIME_ENABLED")
                : simple(id, State.DISABLED, "OPERATOR_DISABLED");
            case AMAP_BASEMAP -> !amapEnabled ? simple(id, State.DISABLED, "FEATURE_DISABLED")
                : credentials(id, amap.browserCredentialsConfigured());
            case AMAP_ROUTING -> credentials(id, !amap.routeServiceKey().isBlank());
        };
    }

    static Item mediaState(List<MediaNodeDTO> nodes, Instant booted, Instant now) {
        if (nodes.isEmpty()) return new Item(Id.ZLM.json, State.NOT_CONFIGURED, "NOT_CONFIGURED", now, 0, 0);
        int count = nodes.size();
        int healthy = (int) nodes.stream().filter(n -> fresh(n, now)).count();
        if (healthy == count) return new Item(Id.ZLM.json, State.UP, "HEARTBEAT_FRESH", now, count, healthy);
        if (now.isBefore(booted.plus(STARTUP_GRACE))) {
            return new Item(Id.ZLM.json, State.STARTING, "HEARTBEAT_PENDING", now, count, healthy);
        }
        return new Item(Id.ZLM.json, State.DOWN, healthy == 0 ? "HEARTBEAT_STALE" : "HEARTBEAT_PARTIAL", now, count, healthy);
    }

    private static boolean fresh(MediaNodeDTO node, Instant now) {
        Long stamp = node.getKeepalive();
        if (!Integer.valueOf(1).equals(node.getStatus()) || stamp == null || stamp <= 0) return false;
        // Legacy rows use seconds; current callbacks may use milliseconds. Reject implausible future stamps.
        Instant heartbeat = stamp < 10_000_000_000L ? Instant.ofEpochSecond(stamp) : Instant.ofEpochMilli(stamp);
        return !heartbeat.isBefore(now.minus(HEARTBEAT_FRESH)) && !heartbeat.isAfter(now.plusSeconds(5));
    }

    private static Item observation(Id id, boolean healthy) {
        return simple(id, healthy ? State.UP : State.DOWN, healthy ? "PROBE_OK" : "PROBE_FAILED");
    }
    private static Item credentials(Id id, boolean configured) {
        return simple(id, configured ? State.CONFIGURED : State.NOT_CONFIGURED,
            configured ? "CREDENTIALS_PRESENT" : "CREDENTIALS_MISSING");
    }
    private static Item simple(Id id, State state, String reason) {
        return new Item(id.json, state, reason, Instant.now(), null, null);
    }

    @PreDestroy
    void stop() { probes.shutdownNow(); }
}
