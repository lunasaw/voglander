package io.github.lunasaw.voglander.manager.cluster;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository.LeaseRow;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class RegionalMediaStore {
    private final RegionalMediaRepository repository;
    private final ObjectMapper json;

    public RegionalMediaStore(RegionalMediaRepository repository, ObjectMapper json) {
        this.repository = repository;
        this.json = json;
    }

    /** No migration yet is only tolerated for legacy dispatch. Orchestration writers then fail closed. */
    public Optional<RegionalMediaTopology> read() {
        return repository.policyBody().map(this::decode);
    }

    @Transactional
    public RegionalMediaTopology replace(RegionalMediaTopology proposed, String operator) {
        // Take the same writer lock first, including on SQLite DEFERRED transactions.
        lockAdmission();
        var current = requireRevision(proposed.revision());
        if (proposed.regionTags() != null && !proposed.regionTags().equals(current.regionTags())) {
            throw new IllegalArgumentException("请在区域标签页单独维护标签");
        }
        return persist(proposed.withRegionTags(current.regionTags()), operator, false);
    }

    @Transactional
    public RegionalMediaTopology replaceRegionTags(long revision, Map<String, RegionalMediaTopology.RegionTag> proposed, String operator) {
        if (proposed == null) throw new IllegalArgumentException("区域标签列表不能为空");
        // Serialize against allocations just like the existing regional reservation path.
        lockAdmission();
        var current = requireRevision(revision);
        if (!proposed.keySet().containsAll(current.regionTags().keySet())) {
            throw new IllegalArgumentException("区域标签标识不可删除，请停用不再引用的标签");
        }
        var tags = new java.util.LinkedHashMap<String, RegionalMediaTopology.RegionTag>();
        proposed.forEach((id, tag) -> tags.put(id, tag == null || tag.name() == null ? tag
            : new RegionalMediaTopology.RegionTag(tag.name().strip(), tag.active())));
        var candidate = current.withRegionTags(tags).validate();
        for (String used : repository.leasedRegions()) {
            var tag = tags.get(used);
            // A lease may predate the migration; do not create an inactive alias for that live region either.
            if (tag != null && !tag.active()) {
                throw new IllegalArgumentException("区域仍有活动会话，不能停用：" + used);
            }
        }
        return persist(candidate, operator, true);
    }

    private RegionalMediaTopology requireRevision(long revision) {
        var current = read().orElseThrow(() -> new IllegalStateException("区域调度存储未就绪"));
        if (current.revision() != revision) throw new IllegalStateException("区域调度策略已变更，请刷新后重试");
        return current;
    }

    private RegionalMediaTopology persist(RegionalMediaTopology proposed, String operator, boolean tagChange) {
        proposed.validate();
        RegionalMediaTopology next = proposed.next();
        String serialized = encode(next);
        if (serialized.length() > 2_000_000) throw new IllegalArgumentException("区域调度策略过大");
        if (!repository.replacePolicy(proposed.revision(), next.revision(), serialized)) {
            throw new IllegalStateException("区域调度策略已变更，请刷新后重试");
        }
        repository.appendAudit(next.revision(), operator, System.currentTimeMillis(),
            tagChange ? "更新区域标签 " + next.regionTags().size() : "调度 " + (next.dispatchEnabled() ? "启用" : "停用")
                + "；设备 " + next.deviceRegions().size() + "；节点 " + next.nodes().size() + "；回退区域 " + next.fallbacks().size());
        return next;
    }

    /** First statement of the transaction: one DB writer elects and reserves atomically across instances. */
    void lockAdmission() {
        if (!repository.incrementEpoch()) {
            throw new IllegalStateException("区域调度存储未就绪");
        }
    }

    public record Allocation(String leaseId, String deviceId, String nodeId, String region, String operation,
        String reason, Instant createdAt) {}
    public record Audit(long revision, String operator, Instant changedAt, String summary) {}

    public List<Allocation> allocations(int limit) {
        return allocations(repository.allocations(cap(limit)));
    }

    List<Allocation> manualPreviewsBefore(long cutoff, String after, int limit) {
        return allocations(repository.manualPreviewsBefore(cutoff, after, cap(limit)));
    }

    private static List<Allocation> allocations(List<LeaseRow> rows) {
        return rows.stream().map(row -> new Allocation(row.leaseId(), row.deviceId(), row.nodeId(),
            row.region(), row.operation(), row.reason(), row.createdAt())).collect(Collectors.toList());
    }

    private static LeaseRow leaseRow(Allocation allocation) {
        return new LeaseRow(allocation.leaseId(), allocation.deviceId(), allocation.nodeId(), allocation.region(),
            allocation.operation(), allocation.reason(), allocation.createdAt());
    }

    boolean releaseAbsentManualPreview(Allocation row) {
        return repository.releaseAbsentManualPreview(leaseRow(row));
    }

    public List<Audit> audit(int limit) {
        return repository.audit(cap(limit)).stream()
            .map(row -> new Audit(row.revision(), row.operator(), row.changedAt(), row.summary()))
            .collect(Collectors.toList());
    }

    public Map<String, Integer> counts() {
        return repository.counts();
    }

    void claim(Allocation allocation, long stalePendingAt) {
        repository.claim(leaseRow(allocation), stalePendingAt);
    }

    /** Caller confirms media is established; never expire a still-pinned active stream by policy time alone. */
    public void activate(String leaseId) {
        if (!repository.activate(leaseId)) throw new IllegalStateException("区域媒体预留已过期");
    }

    void clearStalePending(long now) {
        repository.clearStalePending(now);
    }

    public void releaseEstablishment(String leaseId, long ownerId, String recoveryState) {
        repository.releaseEstablishment(leaseId, ownerId, recoveryState);
    }

    public void release(String leaseId) {
        repository.release(leaseId);
    }

    private static int cap(int limit) { return Math.max(1, Math.min(limit, 100)); }

    private RegionalMediaTopology decode(String value) {
        if (value.isBlank()) return RegionalMediaTopology.empty();
        try { return json.readValue(value, RegionalMediaTopology.class).normalizeStoredTags().validate(); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("区域调度策略损坏"); }
    }

    private String encode(RegionalMediaTopology topology) {
        try { return json.writeValueAsString(topology); }
        catch (JsonProcessingException ex) { throw new IllegalArgumentException("区域调度策略无效"); }
    }
}
