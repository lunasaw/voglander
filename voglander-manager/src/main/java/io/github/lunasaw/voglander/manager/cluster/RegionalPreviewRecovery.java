package io.github.lunasaw.voglander.manager.cluster;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore.Allocation;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reclaims verified orphans, not sources that are playing, reconnecting, or merely unobservable. */
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
public class RegionalPreviewRecovery {
    private static final long MIN_AGE_MS = Duration.ofSeconds(45).toMillis();
    private static final long MIN_GAP_MS = Duration.ofSeconds(10).toMillis();
    private static final long MAX_GAP_MS = Duration.ofSeconds(90).toMillis();
    private static final String PREFIX = "onvif:";
    private static final int PAGE_SIZE = 8;
    private final RegionalMediaStore store;
    private final MediaNodeManager nodes;
    private final RegionalMediaHealth health;
    private final LongSupplier nowMillis;
    private final Map<String, Missing> prior = new HashMap<>();
    private String cursor = "";

    private record Missing(Allocation row, String host, long time) {}

    @Autowired
    public RegionalPreviewRecovery(RegionalMediaStore store, MediaNodeManager nodes, RegionalMediaHealth health) {
        this(store, nodes, health, System::currentTimeMillis);
    }

    RegionalPreviewRecovery(RegionalMediaStore store, MediaNodeManager nodes, RegionalMediaHealth health, LongSupplier nowMillis) {
        this.store = store;
        this.nodes = nodes;
        this.health = health;
        this.nowMillis = nowMillis;
    }

    @Scheduled(fixedDelay = 12_000)
    synchronized void recover() {
        var policy = store.read().filter(RegionalMediaTopology::dispatchEnabled);
        if (policy.isEmpty()) {
            prior.clear();
            cursor = "";
            return;
        }
        long now = nowMillis.getAsLong();
        var rows = store.manualPreviewsBefore(now - MIN_AGE_MS, cursor, PAGE_SIZE);
        cursor = rows.size() < PAGE_SIZE ? "" : rows.get(rows.size() - 1).leaseId();

        // Confirm the previous page's misses independently of cursor rotation. Waiting to see the
        // same lease in a second full scan can exceed MAX_GAP_MS and leave busy nodes permanently full.
        var previouslyMissing = Map.copyOf(prior);
        prior.clear();
        var candidates = new LinkedHashMap<String, Allocation>();
        for (Allocation row : rows) candidates.put(row.leaseId(), row);
        for (Missing missing : previouslyMissing.values()) {
            if (now - missing.time() <= MAX_GAP_MS) candidates.putIfAbsent(missing.row().leaseId(), missing.row());
        }

        var inventories = new HashMap<String, Optional<Set<String>>>();
        for (Allocation row : candidates.values()) {
            if (!policy.get().nodes().containsKey(row.nodeId()) || !"ONVIF_PULL".equals(row.operation())
                || !row.leaseId().matches("onvif:[a-f0-9]{32}")) continue;
            MediaNodeDTO node = nodes.getDTOByServerId(row.nodeId());
            if (node == null || !Boolean.TRUE.equals(node.getEnabled()) || health.health(node) != Health.READY) continue;
            var present = inventories.computeIfAbsent(row.nodeId(), key -> health.previewStreams(node));
            if (present.isEmpty() || present.get().contains(row.leaseId().substring(PREFIX.length()))) continue;
            long observed = nowMillis.getAsLong();
            var previous = previouslyMissing.get(row.leaseId());
            if (previous == null || !previous.row().equals(row) || !Objects.equals(previous.host(), node.getHost())
                || observed - previous.time() < MIN_GAP_MS || observed - previous.time() > MAX_GAP_MS) {
                // Only a newly discovered page may contribute candidates for the next pass.
                if (rows.contains(row)) prior.put(row.leaseId(), new Missing(row, node.getHost(), observed));
                continue;
            }
            var stillConfigured = nodes.getDTOByServerId(row.nodeId());
            if (stillConfigured != null && Boolean.TRUE.equals(stillConfigured.getEnabled())
                && Objects.equals(stillConfigured.getHost(), node.getHost())
                && Objects.equals(stillConfigured.getSecret(), node.getSecret())
                && health.health(stillConfigured) == Health.READY) {
                store.releaseAbsentManualPreview(row);
            }
        }
    }
}
