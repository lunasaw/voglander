package io.github.lunasaw.voglander.repository.vision;

import org.springframework.jdbc.datasource.DataSourceUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Plugin events have a global commit cursor, separate from task completion batches.
 * The native row locks and the event sequence must use the same physical connection.
 */
public final class VisionPluginEventStore {
    private final DataSource source;

    public VisionPluginEventStore(DataSource source) {
        this.source = Objects.requireNonNull(source);
    }

    public record State(String task, String detector, long attempt, long expires, boolean active) {}
    public record Accepted(long cursor, String digest, long at) {}
    public record Outbox(long cursor, String task, String execution, String detector, String eventId) {}
    public record Summary(long cursor, String eventId, String execution, String detector, long at) {}
    public record Window(List<Summary> items, boolean more) {}
    public record Evidence(String execution, String id, String payload) {}
    public record NativeTask(String type, String state, String ownerType, String owner, String site, long schedule) {}
    public record Pin(long owner, String plugin, String version, String bundle, String profile, String detector) {}
    public record Publication(String plugin, String version, String zip, String manifest, String report, String profiles, String images) {}
    public record Plan(String id, String title, String plugin, String version, String detector, String profile,
                       String region, String regionVersion, String label, String digest) {}

    @FunctionalInterface
    public interface LockedWork<T> {
        T apply(Locked rows) throws SQLException;
    }

    public <T> T withSequenceLock(LockedWork<T> work) throws SQLException {
        var connection = DataSourceUtils.doGetConnection(source);
        try {
            if (!DataSourceUtils.isConnectionTransactional(connection, source) || connection.getAutoCommit()) {
                throw new IllegalStateException("Plugin writes require the event transaction");
            }
            // First statement even on replay or rejection. SQLite takes its writer lock here.
            write(connection, "UPDATE tb_vision_plugin_event_sequence SET event_cursor = event_cursor WHERE counter_id = 1");
            return work.apply(new Locked(connection));
        } finally {
            DataSourceUtils.doReleaseConnection(connection, source);
        }
    }

    /** Valid only in the sequence lock callback. */
    public static final class Locked {
        private final Connection connection;

        private Locked(Connection connection) {
            this.connection = connection;
        }

        public State state(String site, String execution) throws SQLException {
            try (var p = query(connection, """
                SELECT task_id, detector, attempt, lease_expires_at_ms, active FROM tb_vision_plugin_event_execution
                WHERE site_key = ? AND execution_id = ?
                """, site, execution); var r = p.executeQuery()) {
                return r.next() ? new State(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getInt(5) == 1) : null;
            }
        }

        public void start(String site, String execution, String task, String detector, long attempt, long lease) throws SQLException {
            write(connection, """
                INSERT INTO tb_vision_plugin_event_execution
                (site_key, execution_id, task_id, detector, attempt, lease_expires_at_ms, active)
                VALUES (?, ?, ?, ?, ?, ?, 1)
                """, site, execution, task, detector, attempt, lease);
        }

        public void renew(String site, String execution, long attempt, long lease) throws SQLException {
            write(connection, """
                UPDATE tb_vision_plugin_event_execution SET attempt = ?, lease_expires_at_ms = ?
                WHERE site_key = ? AND execution_id = ?
                """, attempt, lease, site, execution);
        }

        public void stop(String site, String execution) throws SQLException {
            write(connection, "UPDATE tb_vision_plugin_event_execution SET active = 0 WHERE site_key = ? AND execution_id = ?",
                site, execution);
        }

        public Accepted accepted(String site, String execution, String id) throws SQLException {
            try (var p = query(connection, """
                SELECT event_cursor, payload_sha256, accepted_at_ms FROM tb_vision_plugin_event
                WHERE site_key = ? AND execution_id = ? AND event_id = ?
                """, site, execution, id); var r = p.executeQuery()) {
                return r.next() ? new Accepted(r.getLong(1), r.getString(2), r.getLong(3)) : null;
            }
        }

        public long nextCursor() throws SQLException {
            write(connection, "UPDATE tb_vision_plugin_event_sequence SET event_cursor = event_cursor + 1 WHERE counter_id = 1");
            try (var p = query(connection, "SELECT event_cursor FROM tb_vision_plugin_event_sequence WHERE counter_id = 1");
                 var r = p.executeQuery()) {
                if (!r.next()) throw new SQLException("Missing event sequencing row");
                return r.getLong(1);
            }
        }

        public void insertEvent(long cursor, String site, String execution, String task, String detector, String id,
                                long attempt, long now, String digest, String canonical) throws SQLException {
            write(connection, """
                INSERT INTO tb_vision_plugin_event
                (event_cursor, site_key, execution_id, task_id, detector, event_id, accepted_attempt, accepted_at_ms,
                 payload_sha256, canonical_payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, cursor, site, execution, task, detector, id, attempt, now, digest, canonical);
        }

        public void enqueue(long cursor, String site) throws SQLException {
            write(connection, "INSERT INTO tb_vision_plugin_event_outbox (event_cursor, site_key) VALUES (?, ?)", cursor, site);
        }

        public NativeTask nativeTask(String task) throws SQLException {
            try (var p = query(connection, """
                SELECT task_type,state,owner_type,owner_id,organization_id,schedule_version FROM tb_biz_task WHERE task_id=?
                """ + lock("native vision task"), task); var r = p.executeQuery()) {
                return r.next() ? new NativeTask(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                    r.getString(5), r.getLong(6)) : null;
            }
        }

        public Pin pin(String site, String task) throws SQLException {
            try (var p = query(connection, """
                SELECT owner_id,plugin_id,plugin_version,bundle_sha256,profile_id,detector
                FROM tb_vision_plugin_task_binding WHERE site_key=? AND task_id=?
                """, site, task); var r = p.executeQuery()) {
                return r.next() ? new Pin(r.getLong(1), r.getString(2), r.getString(3), r.getString(4),
                    r.getString(5), r.getString(6)) : null;
            }
        }

        public void bind(String site, String task, Pin pin) throws SQLException {
            write(connection, """
                INSERT INTO tb_vision_plugin_task_binding
                (site_key, task_id, owner_id, plugin_id, plugin_version, bundle_sha256, profile_id, detector)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, site, task, pin.owner, pin.plugin, pin.version, pin.bundle, pin.profile, pin.detector);
        }

        @FunctionalInterface
        public interface ClaimCheck {
            boolean matches(long schedule, String state, long attempt, String token);
        }

        public LocalDateTime lease(String execution, String task, ClaimCheck check) throws SQLException {
            String locking = lock("native vision task");
            try (var p = query(connection, """
                SELECT schedule_version, state, attempt_count, claim_token, lease_until
                FROM tb_biz_task_execution WHERE execution_id=? AND task_id=?
                """ + locking, execution, task); var r = p.executeQuery()) {
                if (!r.next() || !check.matches(r.getLong(1), r.getString(2), r.getLong(3), r.getString(4))) return null;
                try {
                    if (!locking.isEmpty()) return r.getObject(5, LocalDateTime.class);
                    String stored = r.getString(5);
                    return stored == null ? null : LocalDateTime.parse(stored.replace(' ', 'T'));
                } catch (RuntimeException invalid) {
                    return null;
                }
            }
        }

        private String lock(String operation) throws SQLException {
            return switch (connection.getMetaData().getDatabaseProductName()) {
                case "SQLite" -> "";
                case "MySQL", "MariaDB", "PostgreSQL" -> " FOR UPDATE";
                default -> throw new SQLException("Unsupported " + operation + " database");
            };
        }

        public Plan existing(String site, long owner, String key) throws SQLException {
            return findPlan(connection, PLAN + " AND request_key_sha256=?", site, owner, key);
        }

        public long planCount(String site, long owner) throws SQLException {
            try (var p = query(connection, "SELECT COUNT(*) FROM tb_vision_plugin_task_plan WHERE site_key=? AND owner_id=?",
                site, owner); var r = p.executeQuery()) {
                return r.next() ? r.getLong(1) : 0;
            }
        }

        public Publication published(String site, String id, String version) throws SQLException {
            try (var p = query(connection, """
                SELECT plugin_id,plugin_version,zip_sha256,manifest_sha256,evidence_sha256,runtime_profiles,image_set
                FROM tb_vision_plugin_version WHERE site_key=? AND plugin_id=? AND plugin_version=? AND lifecycle_state='PUBLISHED'
                """ + lock("vision task"), site, id, version); var r = p.executeQuery()) {
                return r.next() ? publication(r) : null;
            }
        }

        public void insertPlan(String site, long owner, String key, Plan plan, Publication registry,
                               String image, long now) throws SQLException {
            write(connection, """
                INSERT INTO tb_vision_plugin_task_plan
                (site_key,owner_id,plan_id,request_key_sha256,request_sha256,title,plugin_id,plugin_version,
                 zip_sha256,manifest_sha256,worker_report_sha256,image_sha256,profile_id,detector,
                 region_code,region_version,region_label,created_at_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, site, owner, plan.id, key, plan.digest, plan.title, plan.plugin, plan.version, registry.zip,
                registry.manifest, registry.report, image, plan.profile, plan.detector, plan.region, plan.regionVersion,
                plan.label, now);
        }
    }

    // Reads retain the original independent, short-lived connection even when the caller has a transaction.
    public List<Outbox> outbox(String site, long after, int limit) throws SQLException {
        try (var conn = source.getConnection(); var p = query(conn, """
            SELECT o.event_cursor, e.task_id, e.execution_id, e.detector, e.event_id
            FROM tb_vision_plugin_event_outbox o JOIN tb_vision_plugin_event e ON e.event_cursor = o.event_cursor
            WHERE o.site_key = ? AND e.site_key = ? AND o.event_cursor > ? ORDER BY o.event_cursor LIMIT ?
            """, site, site, after, limit); var r = p.executeQuery()) {
            var rows = new ArrayList<Outbox>();
            while (r.next()) rows.add(new Outbox(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5)));
            return List.copyOf(rows);
        }
    }

    public Window window(String site, String task, long after, int limit) throws SQLException {
        try (var conn = source.getConnection(); var p = conn.prepareStatement("""
            SELECT o.event_cursor, e.event_id, e.execution_id, e.detector, e.accepted_at_ms
            FROM tb_vision_plugin_event_outbox o JOIN tb_vision_plugin_event e ON e.event_cursor = o.event_cursor
            WHERE o.site_key = ? AND e.site_key = ? AND e.task_id = ? AND o.event_cursor > ?
            ORDER BY o.event_cursor LIMIT ?
            """)) {
            p.setQueryTimeout(4);
            p.setString(1, site);
            p.setString(2, site);
            p.setString(3, task);
            p.setLong(4, after);
            p.setInt(5, limit + 1);
            try (var r = p.executeQuery()) {
                var items = new ArrayList<Summary>(limit);
                while (items.size() < limit && r.next()) {
                    items.add(new Summary(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5)));
                }
                return new Window(List.copyOf(items), items.size() == limit && r.next());
            }
        }
    }

    public Evidence evidence(String site, String task, long cursor) throws SQLException {
        try (var conn = source.getConnection(); var p = conn.prepareStatement("""
            SELECT execution_id,event_id,canonical_payload FROM tb_vision_plugin_event
            WHERE site_key=? AND task_id=? AND event_cursor=?
            """)) {
            p.setQueryTimeout(4);
            p.setString(1, site);
            p.setString(2, task);
            p.setLong(3, cursor);
            try (var r = p.executeQuery()) {
                return r.next() ? new Evidence(r.getString(1), r.getString(2), r.getString(3)) : null;
            }
        }
    }

    public boolean owned(String site, long owner, String task, String type) throws SQLException {
        try (var conn = source.getConnection(); var p = query(conn, """
            SELECT 1 FROM tb_vision_plugin_task_binding b JOIN tb_biz_task t ON t.task_id=b.task_id
            WHERE b.site_key=? AND t.organization_id=? AND b.task_id=? AND b.owner_id=?
              AND t.task_type=? AND t.owner_type='USER' AND t.owner_id=?
            """, site, site, task, owner, type, Long.toString(owner)); var r = p.executeQuery()) {
            return r.next();
        }
    }

    public List<Publication> catalog(String site) throws SQLException {
        try (var conn = source.getConnection(); var p = query(conn, """
            SELECT plugin_id,plugin_version,zip_sha256,manifest_sha256,evidence_sha256,runtime_profiles,image_set
            FROM tb_vision_plugin_version WHERE site_key=? AND lifecycle_state='PUBLISHED'
            ORDER BY plugin_id,plugin_version LIMIT 50
            """, site)) {
            p.setQueryTimeout(4);
            try (var r = p.executeQuery()) {
                var rows = new ArrayList<Publication>();
                while (r.next()) rows.add(publication(r));
                return List.copyOf(rows);
            }
        }
    }

    private static Publication publication(ResultSet r) throws SQLException {
        return new Publication(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5),
            r.getString(6), r.getString(7));
    }

    private static final String PLAN = """
        SELECT plan_id,title,plugin_id,plugin_version,detector,profile_id,region_code,region_version,region_label,request_sha256
        FROM tb_vision_plugin_task_plan WHERE site_key=? AND owner_id=?
        """;

    public List<Plan> plans(String site, long owner, int limit) throws SQLException {
        try (var conn = source.getConnection(); var p = query(conn, PLAN + " ORDER BY created_at_ms DESC,plan_id DESC LIMIT ?",
            site, owner, limit); var r = p.executeQuery()) {
            var result = new ArrayList<Plan>();
            while (r.next()) result.add(plan(r));
            return List.copyOf(result);
        }
    }

    public Plan detail(String site, long owner, String task) throws SQLException {
        try (var conn = source.getConnection()) {
            return findPlan(conn, PLAN + " AND plan_id=?", site, owner, task);
        }
    }

    private static Plan findPlan(Connection conn, String select, String site, long owner, String value) throws SQLException {
        try (var p = query(conn, select, site, owner, value); var r = p.executeQuery()) {
            return r.next() ? plan(r) : null;
        }
    }

    private static Plan plan(ResultSet r) throws SQLException {
        return new Plan(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6),
            r.getString(7), r.getString(8), r.getString(9), r.getString(10));
    }

    private static PreparedStatement query(Connection conn, String text, Object... args) throws SQLException {
        var p = conn.prepareStatement(text);
        try {
            for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
            return p;
        } catch (SQLException | RuntimeException failure) {
            try { p.close(); } catch (SQLException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    private static void write(Connection conn, String text, Object... args) throws SQLException {
        try (var p = query(conn, text, args)) { p.executeUpdate(); }
    }
}
