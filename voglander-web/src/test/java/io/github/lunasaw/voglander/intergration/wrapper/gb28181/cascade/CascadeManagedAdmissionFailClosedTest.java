package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeManagedAdmission.Decision;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeManagedAdmission.Request;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore.InitialInvite;
import io.github.lunasaw.voglander.repository.cascade.CascadeInviteTicketStore.PeerOffer;
import io.github.lunasaw.voglander.test.base.BaseTest;

/**
 * Fail-closed verification: without a trusted media node generation source, managed admission
 * rejects all requests and allocates zero media resources. Validates the production gap documented
 * in {@code docs/cascade/trusted-generation-gap-analysis.md}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
    "voglander.cascade.managed-peer.enabled=true",
    "voglander.cascade.managed-peer.local-site=test-lower",
    "voglander.cascade.managed-peer.peer-site=test-upper",
    "voglander.cascade.managed-peer.upper-platform-id=34020000002000000001"
})
class CascadeManagedAdmissionFailClosedTest extends BaseTest {

    @Autowired
    private CascadeManagedAdmission admission;

    @Autowired
    private DataSource dataSource;

    private final CascadeInviteTicketStore tickets = new CascadeInviteTicketStore();
    private UUID attemptId;
    private UUID peerOwnerEpoch;

    @BeforeEach
    void prepareTicket() throws Exception {
        attemptId = UUID.randomUUID();
        peerOwnerEpoch = UUID.randomUUID();
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            /* Insert UPPER offer */
            try (PreparedStatement stmt = conn.prepareStatement(
                "INSERT INTO tb_cascade_peer_offer (attempt_id,local_site,peer_site,peer_owner_epoch,peer_role) VALUES (?,?,?,?,?)")) {
                stmt.setString(1, attemptId.toString());
                stmt.setString(2, "test-lower");
                stmt.setString(3, "test-upper");
                stmt.setString(4, peerOwnerEpoch.toString());
                stmt.setString(5, "UPPER");
                stmt.executeUpdate();
            }
            /* Prepare ticket for a valid INVITE */
            PeerOffer offer = new PeerOffer(attemptId, "test-lower", "test-upper", peerOwnerEpoch);
            InitialInvite invite = new InitialInvite(
                "test-call-id-" + System.nanoTime(),
                "test-from-tag",
                "34020000002000000001",
                "34020000001320000001",
                "192.0.2.100",
                20000,
                "1234567890",
                "0".repeat(64)
            );
            long now = System.currentTimeMillis();
            tickets.prepare(conn, offer, invite, now, now + 30_000L);
        }
    }

    @AfterEach
    void cleanup() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(true);
            try (PreparedStatement stmt = conn.prepareStatement("DELETE FROM tb_cascade_invite_ticket WHERE attempt_id=?")) {
                stmt.setString(1, attemptId.toString());
                stmt.executeUpdate();
            }
            try (PreparedStatement stmt = conn.prepareStatement("DELETE FROM tb_cascade_peer_offer WHERE attempt_id=?")) {
                stmt.setString(1, attemptId.toString());
                stmt.executeUpdate();
            }
            try (PreparedStatement stmt = conn.prepareStatement("DELETE FROM tb_cascade_binding WHERE attempt_id=?")) {
                stmt.setString(1, attemptId.toString());
                stmt.executeUpdate();
            }
        }
    }

    /**
     * Without LocalMediaGeneration bean, managed admission rejects the INVITE even when a valid
     * ticket exists. Verifies no media resource or binding is allocated.
     */
    @Test
    void testRejectedWithoutMediaGeneration() throws Exception {
        assertNotNull(admission, "CascadeManagedAdmission bean should be wired when managed-peer.enabled=true");

        Request request = new Request(
            "34020000002000000001",
            "34020000001320000001",
            "test-call-id-" + System.nanoTime(),
            "test-from-tag",
            "198.51.100.10",
            "192.0.2.100",
            20000,
            "1234567890",
            new byte[0]
        );

        Decision decision = admission.admit(request);

        assertEquals(Decision.REJECTED, decision, "Without media generation, all managed INVITEs must be rejected");

        /* Verify no binding was created */
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM tb_cascade_binding WHERE attempt_id=?")) {
            stmt.setString(1, attemptId.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                rs.next();
                assertEquals(0, rs.getInt(1), "No binding should be created when admission is rejected");
            }
        }

        /* Verify ticket remains unspent (can be retried after media generation is wired) */
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT used_ms FROM tb_cascade_invite_ticket WHERE attempt_id=?")) {
            stmt.setString(1, attemptId.toString());
            try (ResultSet rs = stmt.executeQuery()) {
                rs.next();
                assertEquals(null, rs.getObject(1), "Ticket should remain unspent when admission is rejected");
            }
        }
    }

    /**
     * Ordinary (non-managed) platforms bypass the admission gate even when managed-peer is enabled.
     * Verifies the fail-closed behavior is scoped to the configured upper platform only.
     */
    @Test
    void testOrdinaryPlatformBypassesGate() {
        Request ordinaryRequest = new Request(
            "34020000003000000001",  /* Different platform ID */
            "34020000001320000001",
            "ordinary-call-id",
            "ordinary-tag",
            "198.51.100.20",
            "192.0.2.200",
            20010,
            "9876543210",
            new byte[0]
        );

        Decision decision = admission.admit(ordinaryRequest);

        assertEquals(Decision.ORDINARY, decision, "Non-managed platforms should bypass the admission gate");
    }
}
