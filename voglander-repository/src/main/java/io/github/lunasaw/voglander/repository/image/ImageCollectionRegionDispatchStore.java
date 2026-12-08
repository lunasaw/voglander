package io.github.lunasaw.voglander.repository.image;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import io.github.lunasaw.voglander.common.constant.image.ImageConstant;

@Repository
public class ImageCollectionRegionDispatchStore {
    private final JdbcTemplate sql;

    public ImageCollectionRegionDispatchStore(JdbcTemplate sql) {
        this.sql = sql;
    }

    public record Link(String ruleId, String deviceKey, String channelKey, long slotMs, long revision, String taskId) {}
    public record Evaluation(long evaluatedAtMs, boolean eligible) {}

    public boolean ownerAuthorized(long id) {
        if (id != 1) return false;
        return sql.queryForList("""
            SELECT m.permission FROM tb_user u
            JOIN tb_user_role ur ON u.id=ur.user_id
            JOIN tb_role r ON r.id=ur.role_id AND r.status=1
            JOIN tb_role_menu rm ON rm.role_id=r.id
            JOIN tb_menu m ON m.id=rm.menu_id AND m.status=1
            WHERE u.id=? AND u.status=1 AND m.permission=?
            """, String.class, id, ImageConstant.PERMISSION_COLLECTION_CREATE).contains(ImageConstant.PERMISSION_COLLECTION_CREATE);
    }

    public boolean inventoryOnline(String deviceId, String channelId) {
        // Exact Java equality remains necessary on case-insensitive DB deployments.
        return sql.query("""
            SELECT d.device_id, c.channel_id, c.device_id FROM tb_device d JOIN tb_device_channel c ON c.device_id=d.device_id
            WHERE d.device_id=? AND c.channel_id=? AND d.status=1 AND c.status=1
            """, (rs, idx) -> deviceId.equals(rs.getString(1)) && channelId.equals(rs.getString(2)) && deviceId.equals(rs.getString(3)), deviceId, channelId)
            .contains(true);
    }

    public List<String> rulesForEvaluation(int limit) {
        return sql.queryForList("""
            SELECT r.rule_id FROM tb_image_collection_region_rule r
            LEFT JOIN tb_image_collection_region_evaluation e ON e.rule_id=r.rule_id
            WHERE r.enabled=1 ORDER BY COALESCE(e.evaluated_at_ms, 0), r.rule_id LIMIT ?
            """, String.class, limit);
    }

    public Evaluation evaluation(String ruleId) {
        return sql.query("""
            SELECT evaluated_at_ms, eligible FROM tb_image_collection_region_evaluation WHERE rule_id=?
            """, (rs, n) -> new Evaluation(rs.getLong(1), rs.getInt(2) == 1), ruleId).stream().findFirst().orElse(null);
    }

    public void evaluate(String ruleId, long now, boolean eligible) {
        if (updateEvaluation(ruleId, now, eligible) != 0) return;
        try {
            uniqueWrite(() -> sql.update("""
                INSERT INTO tb_image_collection_region_evaluation (rule_id,evaluated_at_ms,eligible) VALUES (?,?,?)
                """, ruleId, now, eligible ? 1 : 0));
        } catch (DuplicateKeyException concurrent) {
            updateEvaluation(ruleId, now, eligible);
        }
    }

    private int updateEvaluation(String ruleId, long now, boolean eligible) {
        return sql.update("""
            UPDATE tb_image_collection_region_evaluation SET evaluated_at_ms=?, eligible=?
            WHERE rule_id=? AND evaluated_at_ms<?
            """, now, eligible ? 1 : 0, ruleId, now);
    }

    public boolean knownSlot(String ruleId, String deviceId, String channelId, long slot) {
        return !sql.queryForList("""
            SELECT 1 FROM tb_image_collection_region_dispatch WHERE rule_id=? AND device_id=? AND channel_id=? AND slot_ms=?
            """, Integer.class, ruleId, exactKey(deviceId), exactKey(channelId), slot).isEmpty();
    }

    /** First write in the child creation transaction; a duplicate must roll back before retry. */
    public void reserve(String ruleId, String deviceId, String channelId, long slot, long revision) {
        uniqueWrite(() -> sql.update("""
            INSERT INTO tb_image_collection_region_dispatch (rule_id,device_id,channel_id,slot_ms,rule_revision)
            VALUES (?,?,?,?,?)
            """, ruleId, exactKey(deviceId), exactKey(channelId), slot, revision));
    }

    public void finish(String ruleId, String deviceId, String channelId, long slot, String taskId) {
        if (sql.update("""
            UPDATE tb_image_collection_region_dispatch SET task_id=? WHERE rule_id=? AND device_id=?
                AND channel_id=? AND slot_ms=? AND task_id IS NULL
            """, taskId, ruleId, exactKey(deviceId), exactKey(channelId), slot) != 1) {
            throw new IllegalStateException("region dispatch reservation was not linked");
        }
    }

    public Link link(String taskId) {
        return sql.query("""
            SELECT rule_id,device_id,channel_id,slot_ms,rule_revision,task_id
            FROM tb_image_collection_region_dispatch WHERE task_id=?
            """, (rs, n) -> new Link(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getLong(5), rs.getString(6)), taskId).stream().findFirst().orElse(null);
    }

    public static String exactKey(String id) {
        return HexFormat.of().formatHex(id.getBytes(StandardCharsets.US_ASCII));
    }

    private static void uniqueWrite(Runnable write) {
        try {
            write.run();
        } catch (UncategorizedSQLException error) {
            if (error.getSQLException() instanceof SQLiteException cause
                && (cause.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE
                || cause.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_PRIMARYKEY)) {
                throw new DuplicateKeyException("Duplicate regional dispatch identity", error);
            }
            throw error;
        }
    }
}
