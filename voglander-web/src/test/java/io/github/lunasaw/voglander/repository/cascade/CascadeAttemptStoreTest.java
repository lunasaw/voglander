package io.github.lunasaw.voglander.repository.cascade;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg.LOWER;
import static io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg.UPPER;
import static org.junit.jupiter.api.Assertions.*;

class CascadeAttemptStoreTest {
    @TempDir Path directory;

    @Test
    void twoIndependentDatabasesRetainTheirBindingsAndFenceAcrossReconnect() throws Exception {
        UUID id = UUID.randomUUID(), lowerOwner = UUID.randomUUID(), upperOwner = UUID.randomUUID();
        CascadeAttemptStore lower = store("lower"), upper = store("upper");
        var l = new CascadeAttemptStore.Binding(id, LOWER, "siteB", "siteA", lowerOwner,
            "nodeB", "epochB", "vh", "proxy", "streamB", "lease");
        var u = new CascadeAttemptStore.Binding(id, UPPER, "siteA", "siteB", upperOwner,
            "nodeA", "epochA", "vh", "rtp", "streamA", null);
        lower.bind(l);
        upper.bind(u);
        assertEquals(l, store("lower").find(id, LOWER).orElseThrow().binding());
        assertEquals(u, store("upper").find(id, UPPER).orElseThrow().binding());
        assertTrue(lower.find(id, UPPER).isEmpty());
        assertTrue(upper.find(id, LOWER).isEmpty());

        assertTrue(lower.advance(l, 0));
        assertFalse(store("lower").advance(l, 0));
        var mismatchedNode = new CascadeAttemptStore.Binding(id, LOWER, "siteB", "siteA", lowerOwner,
            "nodeB", "new-epoch", "vh", "proxy", "streamB", "lease");
        assertFalse(lower.advance(mismatchedNode, 1));
        var stale = new CascadeAttemptStore.Binding(id, LOWER, "siteB", "siteA", UUID.randomUUID(),
            "nodeB", "epochB", "vh", "proxy", "streamB", "lease");
        assertFalse(lower.advance(stale, 1));
        assertEquals(1, lower.find(id, LOWER).orElseThrow().revision());
        assertEquals(0, upper.find(id, UPPER).orElseThrow().revision());
    }

    @Test
    void rejectsBindingAlreadyUsedStreamLeaseOrAttempt() throws Exception {
        CascadeAttemptStore lower = store("lower");
        UUID id = UUID.randomUUID(), owner = UUID.randomUUID();
        lower.bind(new CascadeAttemptStore.Binding(id, LOWER, "siteB", "siteA", owner,
            "nodeB", "epochB", "vh", "proxy", "streamB", "lease"));
        assertThrows(java.sql.SQLException.class, () -> lower.bind(new CascadeAttemptStore.Binding(
            UUID.randomUUID(), LOWER, "siteB", "siteA", owner, "nodeB", "epochB", "vh", "proxy", "streamB", "other")));
        assertThrows(java.sql.SQLException.class, () -> lower.bind(new CascadeAttemptStore.Binding(
            UUID.randomUUID(), LOWER, "siteB", "siteA", owner, "nodeB", "epochB", "vh", "proxy", "newStream", "lease")));
        assertThrows(java.sql.SQLException.class, () -> lower.bind(new CascadeAttemptStore.Binding(
            id, LOWER, "siteB", "siteA", owner, "nodeB", "epochB", "vh", "proxy", "newStream", "other")));
    }

    @Test
    void failedReservationTransactionCannotLeaveAnAttemptVisible() throws Exception {
        var lower = store("lower");
        UUID id = UUID.randomUUID(), owner = UUID.randomUUID();
        var binding = new CascadeAttemptStore.Binding(id, LOWER, "siteB", "siteA", owner,
            "nodeB", "epochB", "vh", "proxy", "streamB", "lease");
        SQLiteDataSource ds = source("lower");
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            lower.bind(conn, binding);
            assertTrue(lower.find(id, LOWER).isEmpty());
            conn.rollback();
        }
        assertTrue(lower.find(id, LOWER).isEmpty());
        lower.bind(binding);
        assertTrue(lower.find(id, LOWER).isPresent());
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            assertTrue(lower.advance(conn, binding, 0));
            conn.rollback();
        }
        assertEquals(0, lower.find(id, LOWER).orElseThrow().revision());
        assertTrue(lower.advance(binding, 0));
    }

    private CascadeAttemptStore store(String name) throws Exception {
        SQLiteDataSource ds = source(name);
        try (Connection conn = ds.getConnection()) {
            new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/sqlite/1.0.28-cascade-attempt-fence.sql")).populate(conn);
        }
        return new CascadeAttemptStore(ds);
    }

    private SQLiteDataSource source(String name) {
        var ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + directory.resolve(name + ".db"));
        return ds;
    }
}
