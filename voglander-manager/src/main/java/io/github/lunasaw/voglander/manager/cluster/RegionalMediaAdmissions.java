package io.github.lunasaw.voglander.manager.cluster;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Decision;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Node;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Request;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.zlm.config.ZlmNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RegionalMediaAdmissions {
    private final RegionalMediaStore store;
    private final MediaNodeManager nodes;
    private final RegionalMediaHealth health;
    private final RegionalMediaPlanner planner = new RegionalMediaPlanner();

    public record Preview(List<Node> candidates, Decision decision) {}
    public record Claim(String leaseId, String nodeId, MediaNodeDTO node, Decision decision) {
        @Override public String toString() { return "Regional media lease " + leaseId + " at " + nodeId; }
    }

    public boolean governed(String deviceId) {
        return store.read().filter(p -> p.dispatchEnabled() && p.deviceRegions().containsKey(deviceId)).isPresent();
    }

    public Preview preview(RegionalMediaTopology policy, String deviceId, Set<Operation> required, Map<String,Integer> active) {
        var snapshot = snapshot(policy, active);
        var region = policy.deviceRegions().get(deviceId);
        var fallbacks = region == null ? List.<String>of() : policy.fallbacks().getOrDefault(region, List.of());
        return new Preview(List.copyOf(snapshot.metrics), planner.decide(new Request(region, fallbacks, required), snapshot.metrics));
    }

    @Transactional
    public Claim reserve(String leaseId, String deviceId, Set<Operation> required) {
        // First statement locks the shared singleton row before opening a policy snapshot.
        store.lockAdmission();
        var policy = store.read().orElseThrow();
        var region = policy.deviceRegions().get(deviceId);
        if (!policy.dispatchEnabled() || region == null) {
            throw new IllegalStateException("区域调度策略已变更，请重试");
        }
        long now = System.currentTimeMillis();
        store.clearStalePending(now);
        var snapshot = snapshot(policy, store.counts());
        var decision = planner.decide(new Request(region, policy.fallbacks().getOrDefault(region, List.of()), required), snapshot.metrics);
        if (decision.nodeId() == null) throw new IllegalStateException("区域无健康或有容量的媒体节点");
        String operation = required.stream().map(Enum::name).sorted().collect(Collectors.joining("+"));
        store.claim(new RegionalMediaStore.Allocation(leaseId, deviceId, decision.nodeId(), decision.region(), operation,
            decision.reason().name(), Instant.ofEpochMilli(now)), now + 120_000L);
        return new Claim(leaseId, decision.nodeId(), snapshot.actual.get(decision.nodeId()), decision);
    }

    public void activate(Claim claim) { if (claim != null) store.activate(claim.leaseId()); }

    public void release(Claim claim) { if (claim != null) store.release(claim.leaseId()); }

    public void releaseEstablishment(String leaseId, long ownerId, String recoveryState) {
        store.releaseEstablishment(leaseId, ownerId, recoveryState);
    }

    public void release(String leaseId) {
        // Existing non-SQLite installations may not yet have the optional regional tables.
        if (store.read().isPresent()) store.release(leaseId);
    }

    public ZlmNode registeredNode(String nodeId) {
        var node = nodes.getDTOByServerId(nodeId);
        return node == null ? null : asZlmNode(node);
    }

    public static ZlmNode asZlmNode(MediaNodeDTO dto) {
        ZlmNode value = new ZlmNode();
        value.setServerId(dto.getServerId());
        value.setHost(dto.getHost());
        value.setSecret(dto.getSecret());
        value.setEnabled(Boolean.TRUE.equals(dto.getEnabled()));
        value.setHookEnabled(Boolean.TRUE.equals(dto.getHookEnabled()));
        value.setWeight(dto.getWeight() == null ? 0 : dto.getWeight());
        return value;
    }

    private record Snapshot(List<Node> metrics, Map<String,MediaNodeDTO> actual) {}

    private Snapshot snapshot(RegionalMediaTopology policy, Map<String,Integer> active) {
        var metrics = new ArrayList<Node>();
        var actual = new java.util.HashMap<String,MediaNodeDTO>();
        new TreeMap<>(policy.nodes()).forEach((id, criteria) -> {
            var stored = nodes.getDTOByServerId(id);
            if (stored != null) actual.put(id, stored);
            Health health = stored == null || !Boolean.TRUE.equals(stored.getEnabled()) ? Health.UNAVAILABLE
                : criteria.draining() ? Health.DRAINING
                : policy.dispatchEnabled() ? this.health.health(stored)
                : stored.getStatus() == null ? Health.UNKNOWN
                : stored.getStatus() == 1 ? Health.READY : Health.UNAVAILABLE;
            metrics.add(new Node(id, criteria.region(), health, active.getOrDefault(id, 0), criteria.capacity(), criteria.operations()));
        });
        return new Snapshot(metrics, actual);
    }
}
