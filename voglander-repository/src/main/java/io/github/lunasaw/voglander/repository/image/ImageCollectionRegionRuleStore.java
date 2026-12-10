package io.github.lunasaw.voglander.repository.image;

import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

/** Database authority for rule definitions. This store does not generate capture tasks. */
@Repository
public class ImageCollectionRegionRuleStore {
    private static final String COLUMNS = "rule_id, owner_id, idempotency_hash, task_name, region_code, region_version,"
        + " region_path, interval_seconds, enabled, revision, created_at_ms, updated_at_ms";
    private static final String SELECT = "SELECT " + COLUMNS + " FROM tb_image_collection_region_rule ";
    private static final RowMapper<RuleDO> MAPPER = (r, n) -> new RuleDO(
        r.getString("rule_id"), r.getLong("owner_id"), r.getString("idempotency_hash"), r.getString("task_name"),
        r.getString("region_code"), r.getString("region_version"), r.getString("region_path"),
        r.getInt("interval_seconds"), r.getInt("enabled") == 1, r.getLong("revision"),
        r.getLong("created_at_ms"), r.getLong("updated_at_ms"));

    private final JdbcTemplate sql;

    public ImageCollectionRegionRuleStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    public record RuleDO(String ruleId, long ownerId, String idempotencyHash, String taskName,
                         String regionCode, String regionVersion, String regionPath, int intervalSeconds,
                         boolean enabled, long revision, long createdAtMs, long updatedAtMs) {}

    public void insert(RuleDO row) {
        try {
            sql.update("INSERT INTO tb_image_collection_region_rule (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                row.ruleId(), row.ownerId(), row.idempotencyHash(), row.taskName(), row.regionCode(), row.regionVersion(),
                row.regionPath(), row.intervalSeconds(), row.enabled() ? 1 : 0, row.revision(),
                row.createdAtMs(), row.updatedAtMs());
        } catch (UncategorizedSQLException error) {
            // Xerial supplies the extended SQLite code but no SQLState, so Spring leaves it uncategorized.
            if (error.getSQLException() instanceof SQLiteException sqlite
                && sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE) {
                throw new DuplicateKeyException("Duplicate region rule key", error);
            }
            throw error;
        }
    }

    public RuleDO findByKey(long owner, String hash) {
        return sql.query(SELECT + "WHERE owner_id=? AND idempotency_hash=?", MAPPER, owner, hash)
            .stream().findFirst().orElse(null);
    }

    public RuleDO find(long owner, String id) {
        return sql.query(SELECT + "WHERE owner_id=? AND rule_id=?", MAPPER, owner, id)
            .stream().findFirst().orElse(null);
    }

    public List<RuleDO> list(long owner, String after, int limit) {
        return after == null
            ? sql.query(SELECT + "WHERE owner_id=? ORDER BY rule_id LIMIT ?", MAPPER, owner, limit)
            : sql.query(SELECT + "WHERE owner_id=? AND rule_id>? ORDER BY rule_id LIMIT ?", MAPPER, owner, after, limit);
    }

    public void disable(long owner, String id, long now) {
        sql.update("""
            UPDATE tb_image_collection_region_rule
            SET enabled=0, revision=revision+1, updated_at_ms=?
            WHERE owner_id=? AND rule_id=? AND enabled=1
            """, now, owner, id);
    }
}
