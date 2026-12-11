package io.github.lunasaw.voglander.repository.cascade;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;

import static io.github.lunasaw.voglander.repository.cascade.CascadeAttemptStore.Leg.LOWER;
import static org.junit.jupiter.api.Assertions.*;

class CascadeInviteTicketStoreTest {
    @TempDir Path root;
    private final CascadeInviteTicketStore ticket = new CascadeInviteTicketStore();
    private final CascadeInviteTicketStore.PeerOffer peer =
        new CascadeInviteTicketStore.PeerOffer(UUID.randomUUID(), "lower", "upper", UUID.randomUUID());
    private final CascadeInviteTicketStore.InitialInvite invite = invite("actual@loopback", 25000, "a".repeat(64));
    private final CascadeAttemptStore.Binding resource = new CascadeAttemptStore.Binding(
        peer.attemptId(), LOWER, "lower", "upper", UUID.randomUUID(), "zlm-lower", "boot-a",
        "__defaultVhost__", "proxy", "local-stream", "onvif:local-stream");

    @Test
    void onlyExactOneShotDialogBindsAndCannotReopenAcrossConnections() throws Exception {
        var source = source();
        var binding = new CascadeAttemptStore(source);
        try (Connection conn = source.getConnection()) {
            assertFalse(ticket.prepare(conn, peer, invite, 10, 40));
            recordOffer(conn, "UPPER");
            assertFalse(ticket.prepare(conn, peer, invite, 10, 31_000));
            assertTrue(ticket.prepare(conn, peer, invite, 10, 40));
        }
        try (Connection conn = source.getConnection()) {
            conn.setAutoCommit(false);
            assertFalse(ticket.bindLower(conn, binding, peer, invite("different@loopback", 25000, "a".repeat(64)), resource, 20));
            assertFalse(ticket.bindLower(conn, binding, peer, invite("actual@loopback", 24000, "a".repeat(64)), resource, 20));
            assertFalse(ticket.bindLower(conn, binding, peer, invite("actual@loopback", 25000, "b".repeat(64)), resource, 20));
            var wrongOwner = new CascadeInviteTicketStore.PeerOffer(peer.attemptId(), "lower", "upper", UUID.randomUUID());
            assertFalse(ticket.bindLower(conn, binding, wrongOwner, invite, resource, 20));
            assertFalse(ticket.bindLower(conn, binding, peer, invite, resource, 40));
            assertTrue(binding.find(peer.attemptId(), LOWER).isEmpty());
            assertTrue(ticket.bindLower(conn, binding, peer, invite, resource, 20));
            conn.commit();
        }
        try (Connection conn = source.getConnection()) {
            conn.setAutoCommit(false);
            assertFalse(ticket.bindLower(conn, binding, peer, invite, resource, 21));
            conn.rollback();
            assertEquals(resource, binding.find(peer.attemptId(), LOWER).orElseThrow().binding());
        }
    }

    @Test
    void noWrongRoleAndRollbackLeavesTicketAndResourceUnchanged() throws Exception {
        var source = source();
        var binding = new CascadeAttemptStore(source);
        try (Connection conn = source.getConnection()) {
            recordOffer(conn, "LOWER");
            assertFalse(ticket.prepare(conn, peer, invite, 10, 40));
            try (var stmt = conn.createStatement()) {
                stmt.executeUpdate("UPDATE tb_cascade_peer_offer SET peer_role='UPPER'");
            }
            assertTrue(ticket.prepare(conn, peer, invite, 10, 40));
            assertThrows(IllegalArgumentException.class, () -> ticket.bindLower(conn, binding, peer, invite, resource, 20));
            conn.setAutoCommit(false);
            assertTrue(ticket.bindLower(conn, binding, peer, invite, resource, 20));
            conn.rollback();
        }
        assertTrue(binding.find(peer.attemptId(), LOWER).isEmpty());
        try (Connection conn = source.getConnection()) {
            conn.setAutoCommit(false);
            assertTrue(ticket.bindLower(conn, binding, peer, invite, resource, 25));
            conn.commit();
        }
    }

    private void recordOffer(Connection conn, String role) throws Exception {
        try (var stmt = conn.prepareStatement("INSERT INTO tb_cascade_peer_offer VALUES (?,?,?,?,?)")) {
            stmt.setString(1, peer.attemptId().toString());
            stmt.setString(2, peer.localSite());
            stmt.setString(3, peer.peerSite());
            stmt.setString(4, role);
            stmt.setString(5, peer.peerOwnerEpoch().toString());
            stmt.executeUpdate();
        }
    }

    private SQLiteDataSource source() {
        var ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + root.resolve("lower.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.28-cascade-attempt-fence.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.30-cascade-invite-ticket.sql")).execute(ds);
        return ds;
    }

    private static CascadeInviteTicketStore.InitialInvite invite(String call, int port, String digest) {
        return new CascadeInviteTicketStore.InitialInvite(call, "from-abc", "34020000002000000099",
            "34020000001320000991", "127.0.0.1", port, "0123456789", digest);
    }
}
