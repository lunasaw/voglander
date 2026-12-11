package io.github.lunasaw.voglander.repository.cascade;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;

import static io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg.LOWER;
import static io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg.UPPER;
import static io.github.lunasaw.voglander.repository.cascade.CascadeMediaLifecycleStore.Phase.*;
import static org.junit.jupiter.api.Assertions.*;

public class CascadeMediaLifecycleStoreTest {
    @TempDir Path root;

    @Test
    void hardExitAfterWriteAheadCannotExpireOrReplayRemotelyPossibleMutation() throws Exception {
        Path db = root.resolve("lower.db");
        initialize(db);
        var source = dataSource(db);
        var life = new CascadeMediaLifecycleStore(source);
        var b = lower();
        try (var c = source.getConnection()) {
            c.setAutoCommit(false);
            lease(c, b.leaseId(), "camera", b.nodeId(), "GB_SEND+ONVIF_PULL");
            lease(c, "local-legacy", "other", b.nodeId(), "ONVIF_PULL");
            new CascadeAttemptStore(source).bind(c, b);
            life.stage(c, b, "camera");
            c.commit();
        }
        assertEquals(new CascadeMediaLifecycleStore.State(RESERVED, 0), life.find(b).orElseThrow());
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path log = root.resolve("child.log");
        Process child = new ProcessBuilder(java, "-cp", cp, getClass().getName(), db.toString())
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS));
            assertEquals(77, child.exitValue(), () -> read(log));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(3, TimeUnit.SECONDS);
            }
        }
        var restarted = new CascadeMediaLifecycleStore(dataSource(db));
        assertEquals(new CascadeMediaLifecycleStore.State(MUTATION_POSSIBLE, 1), restarted.find(b).orElseThrow());
        assertFalse(restarted.recordMutationPossible(b, 0));
        assertFalse(restarted.recordMutationPossible(b, 1));
        var newerOwner = new CascadeAttemptStore.Binding(b.attemptId(), LOWER, b.siteId(), b.peerId(), UUID.randomUUID(),
            b.nodeId(), b.nodeEpoch(), b.vhost(), b.app(), b.streamId(), b.leaseId());
        assertTrue(restarted.find(newerOwner).isEmpty());
        assertFalse(restarted.requireEvidence(newerOwner, 1));
        try (var c = source.getConnection(); var stmt = c.createStatement()) {
            // Same predicate used by RegionalMediaStore.clearStalePending.
            assertEquals(1, stmt.executeUpdate("DELETE FROM tb_regional_media_lease WHERE releasable_before>0 AND releasable_before<1000"));
            try (var rs = stmt.executeQuery("SELECT lease_id,releasable_before FROM tb_regional_media_lease")) {
                assertTrue(rs.next());
                assertEquals(b.leaseId(), rs.getString(1));
                assertEquals(0, rs.getLong(2));
                assertFalse(rs.next());
            }
        }
        assertTrue(restarted.requireEvidence(b, 1));
        assertEquals(new CascadeMediaLifecycleStore.State(EVIDENCE_PENDING, 2), restarted.find(b).orElseThrow());
        assertFalse(restarted.recordMutationPossible(b, 2));
    }

    @Test
    void wrongClaimDoesNotStageAndRevertedOriginalTransactionLeavesNothing() throws Exception {
        Path path = root.resolve("rollback.db");
        initialize(path);
        var ds = dataSource(path);
        var b = lower();
        var life = new CascadeMediaLifecycleStore(ds);
        try (var c = ds.getConnection()) {
            c.setAutoCommit(false);
            new CascadeAttemptStore(ds).bind(c, b);
            lease(c, b.leaseId(), "camera", b.nodeId(), "ONVIF_PULL");
            assertThrows(java.sql.SQLException.class, () -> life.stage(c, b, "camera"));
            try (var stmt = c.createStatement(); var rs = stmt.executeQuery("SELECT COUNT(*) FROM tb_cascade_media_lifecycle")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1)); // lifecycle insert rolled back with the failed pin
            }
            c.rollback();
        }
        assertTrue(life.find(b).isEmpty());
        assertTrue(new CascadeAttemptStore(ds).find(b.attemptId(), LOWER).isEmpty());
        assertFalse(life.recordMutationPossible(b, 0));
    }

    @Test
    void upperBindingNeedsNoLowerClaimAndCannotTouchAnotherAttempt() throws Exception {
        Path path = root.resolve("upper.db");
        initialize(path);
        var ds = dataSource(path);
        var life = new CascadeMediaLifecycleStore(ds);
        var b = upper();
        try (var c = ds.getConnection()) {
            c.setAutoCommit(false);
            new CascadeAttemptStore(ds).bind(c, b);
            life.stage(c, b, null);
            c.commit();
        }
        assertEquals(new CascadeMediaLifecycleStore.State(RESERVED, 0), life.find(b).orElseThrow());
        assertFalse(life.requireEvidence(b, 0));
        assertTrue(life.recordMutationPossible(b, 0));
        assertTrue(life.find(lower()).isEmpty());
    }

    @Test
    void losingTheOriginalPinBeforeSendRefusesFirstMutation() throws Exception {
        Path path = root.resolve("missing-pin.db");
        initialize(path);
        var ds = dataSource(path);
        var b = lower();
        var life = new CascadeMediaLifecycleStore(ds);
        try (var c = ds.getConnection()) {
            c.setAutoCommit(false);
            new CascadeAttemptStore(ds).bind(c, b);
            lease(c, b.leaseId(), "camera", b.nodeId(), "GB_SEND+ONVIF_PULL");
            life.stage(c, b, "camera");
            c.commit();
        }
        try (var c = ds.getConnection(); var stmt = c.createStatement()) {
            assertEquals(1, stmt.executeUpdate("DELETE FROM tb_regional_media_lease"));
        }
        assertFalse(life.recordMutationPossible(b, 0));
        assertEquals(new CascadeMediaLifecycleStore.State(RESERVED, 0), life.find(b).orElseThrow());
    }

    public static void main(String[] args) throws Exception {
        // The hard exit is in a dedicated child, before any hypothetical media invocation.
        if (new CascadeMediaLifecycleStore(dataSource(Path.of(args[0]))).recordMutationPossible(lower(), 0)) {
            Runtime.getRuntime().halt(77);
        }
        throw new IllegalStateException("Expected a durable transition before hard exit");
    }

    private static CascadeAttemptStore.Binding lower() {
        return new CascadeAttemptStore.Binding(UUID.fromString("44b77951-1ef0-4ad3-96b7-c3b9b0e11971"), LOWER,
            "lower", "upper", UUID.fromString("468a7a0a-039d-4a19-8677-7f611357dd4c"),
            "node-l", "fixture-generation-l", "vhost", "proxy", "example-lower", "onvif:example-lower");
    }

    private static CascadeAttemptStore.Binding upper() {
        var l = lower();
        return new CascadeAttemptStore.Binding(l.attemptId(), UPPER, l.peerId(), l.siteId(), UUID.randomUUID(),
            "node-u", "fixture-generation-u", "vhost", "rtp", "example-upper", null);
    }

    private static SQLiteDataSource dataSource(Path db) {
        var ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + db);
        return ds;
    }

    private static void initialize(Path db) throws Exception {
        var ds = dataSource(db);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.28-cascade-attempt-fence.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.35-cascade-media-lifecycle.sql")).execute(ds);
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE tb_regional_media_lease (lease_id VARCHAR(180) PRIMARY KEY,"
                + " device_id VARCHAR(80) NOT NULL, node_id VARCHAR(80) NOT NULL, region VARCHAR(80) NOT NULL,"
                + " operation VARCHAR(64) NOT NULL, reason VARCHAR(32) NOT NULL, created_at BIGINT NOT NULL,"
                + " releasable_before BIGINT NOT NULL)");
        }
    }

    private static void lease(Connection conn, String id, String device, String node, String operation) throws Exception {
        try (var stmt = conn.prepareStatement("INSERT INTO tb_regional_media_lease VALUES (?,?,?,'east',?,'fixture',1,100)")) {
            stmt.setString(1, id);
            stmt.setString(2, device);
            stmt.setString(3, node);
            stmt.setString(4, operation);
            stmt.executeUpdate();
        }
    }

    private static String read(Path log) {
        try {
            return Files.readString(log);
        } catch (Exception ignored) {
            return "No child transcript";
        }
    }
}
