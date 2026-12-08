package io.github.lunasaw.voglander.manager.cluster;

import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;

/** A complete optimistic-lock policy document. Never embeds node endpoints or credentials. */
public record RegionalMediaTopology(long revision, boolean dispatchEnabled,
    Map<String, String> deviceRegions, Map<String, List<String>> fallbacks, Map<String, NodePolicy> nodes,
    Map<String, RegionTag> regionTags) {
    private static final int MAX_REGION_TAGS = 12_500;
    private static final Map<String, RegionTag> STOCK_TAGS = Map.of(
        "beijing", new RegionTag("北京", true), "shanghai", new RegionTag("上海", true));

    public RegionalMediaTopology(long revision, boolean dispatchEnabled, Map<String, String> deviceRegions,
        Map<String, List<String>> fallbacks, Map<String, NodePolicy> nodes) {
        this(revision, dispatchEnabled, deviceRegions, fallbacks, nodes, null);
    }

    public record RegionTag(String name, Boolean active) {}
    public record NodePolicy(String region, Integer capacity, boolean draining, Set<Operation> operations) {}

    public static RegionalMediaTopology empty() {
        return new RegionalMediaTopology(0, false, Map.of(), Map.of(), Map.of(), STOCK_TAGS);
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
        if (regionTags != null) {
            if (regionTags.size() > MAX_REGION_TAGS) throw new IllegalArgumentException("区域标签数量超过上限");
            regionTags.forEach((id, tag) -> {
                if (!validId(id) || tag == null || tag.name() == null || tag.active() == null || tag.name().isBlank()
                    || tag.name().codePointCount(0, tag.name().length()) > 80
                    || tag.name().codePoints().anyMatch(v -> Character.isISOControl(v) || Character.getType(v) == Character.FORMAT)) {
                    throw new IllegalArgumentException("区域标签标识或名称无效");
                }
            });
            for (String id : referencedRegions()) {
                RegionTag tag = regionTags.get(id);
                if (tag == null || !tag.active()) {
                    throw new IllegalArgumentException("正在引用的区域必须是启用的标签：" + id);
                }
            }
        }
        return this;
    }

    public Set<String> referencedRegions() {
        var referenced = new HashSet<>(deviceRegions.values());
        nodes.values().forEach(node -> referenced.add(node.region()));
        fallbacks.forEach((home, sequence) -> {
            referenced.add(home);
            referenced.addAll(sequence);
        });
        return referenced;
    }

    /** Normalize only a document read from storage, never infer freehand IDs from an API proposal. */
    RegionalMediaTopology normalizeStoredTags() {
        if (regionTags != null) return this;
        validate();
        var inferred = new LinkedHashMap<>(STOCK_TAGS);
        referencedRegions().stream().sorted().forEach(id -> inferred.putIfAbsent(id, new RegionTag(id, true)));
        return withRegionTags(Map.copyOf(inferred));
    }

    RegionalMediaTopology withRegionTags(Map<String, RegionTag> tags) {
        return new RegionalMediaTopology(revision, dispatchEnabled, deviceRegions, fallbacks, nodes, tags);
    }

    public RegionalMediaTopology next() {
        return new RegionalMediaTopology(revision + 1, dispatchEnabled, deviceRegions, fallbacks, nodes, regionTags);
    }

    public static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,80}");
    }
    private static void invalid() {
        throw new IllegalArgumentException("区域调度策略无效");
    }
}
