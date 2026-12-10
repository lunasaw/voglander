package io.github.lunasaw.voglander.manager.cluster;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.annotation.DbType;
import io.github.lunasaw.voglander.repository.config.DatabaseTypeDetector;
import jakarta.annotation.PostConstruct;
import javax.sql.DataSource;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class RegionalMediaStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final DataSource dataSource;

    public RegionalMediaStore(JdbcTemplate jdbc, ObjectMapper json, DataSource dataSource) {
        this.jdbc = jdbc;
        this.json = json;
        this.dataSource = dataSource;
    }

    @PostConstruct
    void migrateSqlite() {
        if (DatabaseTypeDetector.detectDbType(dataSource) != DbType.SQLITE) return;
        jdbc.execute("CREATE TABLE IF NOT EXISTS tb_regional_media_policy "
            + "(id INTEGER PRIMARY KEY, revision BIGINT NOT NULL, epoch BIGINT NOT NULL, body TEXT NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS tb_regional_media_audit "
            + "(revision BIGINT PRIMARY KEY, operator_id VARCHAR(80) NOT NULL, changed_at BIGINT NOT NULL, summary VARCHAR(240) NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS tb_regional_media_lease "
            + "(lease_id VARCHAR(180) PRIMARY KEY, device_id VARCHAR(80) NOT NULL, node_id VARCHAR(80) NOT NULL, "
            + "region VARCHAR(80) NOT NULL, operation VARCHAR(64) NOT NULL, reason VARCHAR(32) NOT NULL, "
            + "created_at BIGINT NOT NULL, releasable_before BIGINT NOT NULL)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS ix_regional_media_lease_node ON tb_regional_media_lease(node_id)");
        try {
            jdbc.update("INSERT INTO tb_regional_media_policy(id, revision, epoch, body) "
                + "SELECT 1, 0, 0, '' WHERE NOT EXISTS (SELECT 1 FROM tb_regional_media_policy WHERE id = 1)");
        } catch (DuplicateKeyException ignored) { /* Another initializer populated the singleton. */ }
    }

    /** No migration yet is only tolerated for legacy dispatch. Orchestration writers then fail closed. */
    public Optional<RegionalMediaTopology> read() {
        try {
            return jdbc.query("SELECT body FROM tb_regional_media_policy WHERE id = 1",
                (row, i) -> decode(row.getString(1))).stream().findFirst();
        } catch (BadSqlGrammarException ex) {
            SQLException cause = ex.getSQLException();
            if (cause != null && ("42P01".equals(cause.getSQLState()) || "42S02".equals(cause.getSQLState()))) {
                return Optional.empty();
            }
            throw ex;
        }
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
        for (String used : jdbc.queryForList("SELECT DISTINCT region FROM tb_regional_media_lease", String.class)) {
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
        int changed = jdbc.update("UPDATE tb_regional_media_policy SET revision=?, body=? WHERE id=1 AND revision=?",
            next.revision(), serialized, proposed.revision());
        if (changed != 1) throw new IllegalStateException("区域调度策略已变更，请刷新后重试");
        jdbc.update("INSERT INTO tb_regional_media_audit(revision, operator_id, changed_at, summary) VALUES (?,?,?,?)",
            next.revision(), operator, System.currentTimeMillis(), tagChange ? "更新区域标签 " + next.regionTags().size() : "调度 " + (next.dispatchEnabled() ? "启用" : "停用")
                + "；设备 " + next.deviceRegions().size() + "；节点 " + next.nodes().size() + "；回退区域 " + next.fallbacks().size());
        return next;
    }

    /** First statement of the transaction: one DB writer elects and reserves atomically across instances. */
    void lockAdmission() {
        if (jdbc.update("UPDATE tb_regional_media_policy SET epoch=epoch+1 WHERE id=1") != 1) {
            throw new IllegalStateException("区域调度存储未就绪");
        }
    }

    public record Allocation(String leaseId, String deviceId, String nodeId, String region, String operation,
        String reason, Instant createdAt) {}
    public record Audit(long revision, String operator, Instant changedAt, String summary) {}

    public List<Allocation> allocations(int limit) {
        return jdbc.query("SELECT lease_id,device_id,node_id,region,operation,reason,created_at "
            + "FROM tb_regional_media_lease ORDER BY created_at DESC LIMIT ?", (rs, i) ->
                new Allocation(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                    rs.getString(6),Instant.ofEpochMilli(rs.getLong(7))), cap(limit));
    }

    List<Allocation> manualPreviewsBefore(long cutoff, String after, int limit) {
        return jdbc.query("SELECT lease_id,device_id,node_id,region,operation,reason,created_at "
                + "FROM tb_regional_media_lease WHERE operation='ONVIF_PULL' AND lease_id LIKE 'onvif:%' "
                + "AND releasable_before=0 AND created_at<=? AND lease_id>? ORDER BY lease_id LIMIT ?",
            (rs, i) -> new Allocation(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), Instant.ofEpochMilli(rs.getLong(7))), cutoff, after, cap(limit));
    }

    boolean releaseAbsentManualPreview(Allocation row) {
        return jdbc.update("DELETE FROM tb_regional_media_lease WHERE lease_id=? AND node_id=? AND created_at=? "
                + "AND device_id=? AND operation='ONVIF_PULL' AND releasable_before=0",
            row.leaseId(), row.nodeId(), row.createdAt().toEpochMilli(), row.deviceId()) == 1;
    }

    public List<Audit> audit(int limit) {
        return jdbc.query("SELECT revision,operator_id,changed_at,summary FROM tb_regional_media_audit ORDER BY revision DESC LIMIT ?",
            (rs, i) -> new Audit(rs.getLong(1),rs.getString(2),Instant.ofEpochMilli(rs.getLong(3)),rs.getString(4)), cap(limit));
    }

    public Map<String, Integer> counts() {
        var rows = jdbc.query("SELECT node_id, COUNT(*) FROM tb_regional_media_lease GROUP BY node_id",
            (rs, i) -> Map.entry(rs.getString(1), rs.getInt(2)));
        return rows.stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    void claim(Allocation allocation, long stalePendingAt) {
        jdbc.update("INSERT INTO tb_regional_media_lease(lease_id,device_id,node_id,region,operation,reason,created_at,releasable_before) VALUES (?,?,?,?,?,?,?,?)",
            allocation.leaseId(), allocation.deviceId(), allocation.nodeId(), allocation.region(), allocation.operation(),
            allocation.reason(), allocation.createdAt().toEpochMilli(), stalePendingAt);
    }

    /** Caller confirms media is established; never expire a still-pinned active stream by policy time alone. */
    public void activate(String leaseId) {
        if (jdbc.update("UPDATE tb_regional_media_lease SET releasable_before=0 WHERE lease_id=?", leaseId) != 1)
            throw new IllegalStateException("区域媒体预留已过期");
    }

    void clearStalePending(long now) {
        jdbc.update("DELETE FROM tb_regional_media_lease WHERE releasable_before>0 AND releasable_before<?", now);
    }

    public void release(String leaseId) {
        jdbc.update("DELETE FROM tb_regional_media_lease WHERE lease_id=?", leaseId);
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
