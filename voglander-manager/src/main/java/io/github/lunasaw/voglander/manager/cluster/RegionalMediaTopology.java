package io.github.lunasaw.voglander.manager.cluster;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;

/** A complete optimistic-lock policy document. Never embeds node endpoints or credentials. */
public record RegionalMediaTopology(long revision, boolean dispatchEnabled,
    Map<String, String> deviceRegions, Map<String, List<String>> fallbacks, Map<String, NodePolicy> nodes) {
    public record NodePolicy(String region, Integer capacity, boolean draining, Set<Operation> operations) {}

    public static RegionalMediaTopology empty() {
        return new RegionalMediaTopology(0, false, Map.of(), Map.of(), Map.of());
    }

    public RegionalMediaTopology validate() {
        if (revision < 0 || deviceRegions == null || fallbacks == null || nodes == null
            || deviceRegions.size() > 10_000 || fallbacks.size() > 128 || nodes.size() > 128
            || dispatchEnabled && nodes.isEmpty()) invalid();
        nodes.forEach((id, policy) -> {
            if (!validId(id) || policy == null || !validId(policy.region())
                || policy.capacity() == null || policy.capacity() < 1 || policy.capacity() > 10_000
                || policy.operations() == null || policy.operations().isEmpty() || policy.operations().stream().anyMatch(java.util.Objects::isNull)) invalid();
        });
        deviceRegions.forEach((id, region) -> { if (!validId(id) || !validId(region)) invalid(); });
        fallbacks.forEach((region, sequence) -> {
            if (!validId(region) || sequence == null || sequence.size() > 16 || sequence.contains(region)
                || new HashSet<>(sequence).size() != sequence.size() || sequence.stream().anyMatch(v -> !validId(v))) invalid();
        });
        return this;
    }

    public RegionalMediaTopology next() {
        return new RegionalMediaTopology(revision + 1, dispatchEnabled, deviceRegions, fallbacks, nodes);
    }

    public static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,80}");
    }
    private static void invalid() {
        throw new IllegalArgumentException("区域调度策略无效");
    }
}
