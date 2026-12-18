package io.github.lunasaw.voglander.manager.cascade;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaHealth;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Health;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.CascadePeerOfferManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Entry;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Invite;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Leg;
import io.github.lunasaw.voglander.manager.manager.ManagedCascadeManager.Pair;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository;
import io.github.lunasaw.voglander.repository.config.SqliteRegionalMediaSchemaMigrator;
import io.github.lunasaw.voglander.repository.config.SqliteSchemaInitializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;

class ManagedCascadeManagerTest {
    @TempDir Path directory;
    private DataSource source;
    private JdbcTemplate db;

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    @BeforeEach
    void setup() {
        source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("pair.db") + "?busy_timeout=10000");
        db = new JdbcTemplate(source);
        var schema = new SqliteSchemaInitializer();
        ReflectionTestUtils.setField(schema, "dataSource", source);
        schema.initSchemaIfEmpty();
    }

    private AnnotationConfigApplicationContext site(String role) {
        boolean lower = role.equals("LOWER");
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("peer", Map.of(
            "voglander.cascade.managed-media.enabled", true,
            "voglander.cascade.managed-peer.enabled", true,
            "voglander.cascade.managed-peer.local-role", role,
            "voglander.cascade.managed-peer.local-site", lower ? "branch" : "head",
            "voglander.cascade.managed-peer.peer-site", lower ? "head" : "branch")));
        context.registerBean(DataSource.class, () -> source);
        context.registerBean(JdbcTemplate.class, () -> db);
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        var mediaNodes = mock(MediaNodeManager.class);
        var health = mock(RegionalMediaHealth.class);
        var node = new MediaNodeDTO();
        node.setServerId("edge");
        node.setEnabled(true);
        when(mediaNodes.getDTOByServerId("edge")).thenReturn(node);
        when(health.health(node)).thenReturn(Health.READY);
        context.getBeanFactory().registerSingleton("nodes", mediaNodes);
        context.getBeanFactory().registerSingleton("health", health);
        context.register(Transactions.class, RegionalMediaStore.class, RegionalMediaRepository.class,
            SqliteRegionalMediaSchemaMigrator.class, RegionalMediaAdmissions.class, ManagedCascadeManager.class);
        context.refresh();
        var store = context.getBean(RegionalMediaStore.class);
        if (store.read().orElseThrow().revision() == 0) {
            var policy = new RegionalMediaTopology.NodePolicy("beijing", 3, false, Set.of(Operation.GB_SEND, Operation.ONVIF_PULL));
            store.replace(new RegionalMediaTopology(0, true, Map.of("camera","beijing"), Map.of(), Map.of("edge", policy)), "operator");
        }
        return context;
    }

    private Pair pair() {
        var attempt = UUID.randomUUID();
        return new Pair(
            new Leg(attempt, "UPPER", "head", "branch", UUID.randomUUID(), "main", "boot1", "rtp", "a" + attempt, null),
            new Leg(attempt, "LOWER", "branch", "head", UUID.randomUUID(), "edge", "boot2", "managed", "b" + attempt, "l" + attempt),
            new Invite("call" + attempt, "tag", "34020000002000000099", "34020000001320000991", "127.0.0.1",
                30000, "0123456789", "a".repeat(64)));
    }

    private void register(Pair p) {
        assertTrue(new CascadePeerOfferManager(source).register(
            CascadePeerOfferManager.Peer.forLocalRole("branch", "head", "LOWER"), p.upper().attempt(), p.upper().owner()));
    }

    @Test
    void retriesOnlyUnconfirmedReceiverStopsAfterRestartEvenWithoutPair() {
        var waiting = pair().upper();
        var paired = pair();
        var active = pair().upper();
        try (var first = site("UPPER")) {
            var manager = first.getBean(ManagedCascadeManager.class);
            for (Leg leg : List.of(waiting, paired.upper(), active)) {
                manager.stageUpper(leg);
                assertFalse(manager.receiverStopped(leg));
                assertTrue(manager.start(leg));
            }
            manager.pairUpper(paired);
            assertFalse(manager.receiverStopped(active));
            assertTrue(manager.stoppingReceivers().isEmpty());
            assertTrue(manager.stop(waiting));
            assertTrue(manager.stop(paired.upper()));
        }
        try (var branch = site("LOWER"); var second = site("UPPER")) {
            var manager = second.getBean(ManagedCascadeManager.class);
            var lower = branch.getBean(ManagedCascadeManager.class);
            assertTrue(lower.stoppingReceivers().isEmpty());
            assertFalse(lower.receiverStopped(waiting));
            assertEquals(Set.of(waiting, paired.upper()), Set.copyOf(manager.stoppingReceivers()));
            var replaced = new Leg(waiting.attempt(), waiting.role(), waiting.site(), waiting.peer(), waiting.owner(),
                waiting.node(), "reboot", waiting.app(), waiting.stream(), null);
            assertFalse(manager.receiverStopped(replaced));
            assertTrue(manager.receiverStopped(waiting));
            assertFalse(manager.receiverStopped(waiting));
            assertEquals(List.of(paired.upper()), manager.stoppingReceivers());
            var expected = new Entry(paired, null, "EVIDENCE_PENDING", 2);
            assertEquals(expected, manager.find(paired.upper().attempt(), "UPPER").orElseThrow());
            assertTrue(manager.receiverStopped(paired.upper()));
            assertEquals(expected, manager.find(paired.upper().attempt(), "UPPER").orElseThrow());
            assertEquals(waiting, manager.upperByStream(waiting.stream()).orElseThrow());
        }
        try (var third = site("UPPER")) {
            var manager = third.getBean(ManagedCascadeManager.class);
            assertTrue(manager.stop(waiting));
            assertTrue(manager.stoppingReceivers().isEmpty());
            assertFalse(manager.start(waiting));
            assertTrue(manager.stop(active));
            assertEquals(List.of(active), manager.stoppingReceivers());
            assertTrue(manager.receiverStopped(active));
        }
    }

    @Test
    void upperWillNotPairADifferentBootOrReopenAfterRestart() {
        var p = pair();
        try (var first = site("UPPER")) {
            var manager = first.getBean(ManagedCascadeManager.class);
            manager.stageUpper(p.upper());
            assertEquals(p.upper(), manager.upperByStream(p.upper().stream()).orElseThrow());
            assertTrue(manager.upperByStream("unknown").isEmpty());
            assertTrue(manager.start(p.upper()));
            assertFalse(manager.start(p.upper()));
            var u = p.upper();
            var otherBoot = new Leg(u.attempt(), u.role(), u.site(), u.peer(), u.owner(), u.node(), "new", u.app(), u.stream(), null);
            assertThrows(RuntimeException.class, () -> manager.pairUpper(new Pair(otherBoot, p.lower(), p.invite())));
            manager.pairUpper(p);
            assertFalse(manager.stop(otherBoot));
            assertTrue(manager.stop(p.upper()));
        }
        try (var restarted = site("UPPER")) {
            var manager = restarted.getBean(ManagedCascadeManager.class);
            var entry = manager.byStream(p.upper().stream(), "UPPER").orElseThrow();
            assertEquals(new Entry(p, null, "EVIDENCE_PENDING", 2), entry);
            assertFalse(manager.release(entry));
            assertTrue(manager.stop(p.upper()));
            assertEquals(p.upper(), manager.upperByStream(p.upper().stream()).orElseThrow());
            assertFalse(manager.start(p.upper()));
        }
    }

    @Test
    void rejectsMissingOfferAndExpiredOrChangedTicketBeforeMedia() {
        var p = pair();
        try (var lower = site("LOWER")) {
            var manager = lower.getBean(ManagedCascadeManager.class);
            assertTrue(manager.upperByStream(p.upper().stream()).isEmpty());
            assertThrows(RuntimeException.class, () -> manager.prepare(p));
            register(p);
            manager.prepare(p);
            var changed = pair().invite();
            assertThrows(RuntimeException.class, () -> manager.ticket(changed));
            assertThrows(RuntimeException.class, () -> manager.admit(new Pair(p.upper(), p.lower(), changed), "camera"));
            assertEquals(p, manager.ticket(p.invite()));
            db.update("UPDATE tb_cascade_invite_ticket SET expires_ms=1");
            assertThrows(RuntimeException.class, () -> manager.ticket(p.invite()));
            assertThrows(RuntimeException.class, () -> manager.admit(p, "camera"));
            assertTrue(lower.getBean(RegionalMediaStore.class).counts().isEmpty());
            assertTrue(manager.find(p.lower().attempt(), "LOWER").isEmpty());
        }
    }

    @Test
    void transactionRollsBackBindFailureAndGuardsPinnedRowsUntilExactRelease() {
        var p = pair();
        var adjacent = pair();
        var l = p.lower();
        register(p);
        register(adjacent);
        try (var lower = site("LOWER")) {
            var manager = lower.getBean(ManagedCascadeManager.class);
            manager.prepare(p);
            db.execute("""
                CREATE TRIGGER inject BEFORE INSERT ON tb_cascade_media_lifecycle
                BEGIN SELECT RAISE(ABORT, 'fail stage'); END;
                """);
            assertThrows(RuntimeException.class, () -> manager.admit(p, "camera"));
            assertTrue(lower.getBean(RegionalMediaStore.class).counts().isEmpty());
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM tb_cascade_attempt_fence", Integer.class));
            assertEquals(p, manager.ticket(p.invite()));
            db.execute("DROP TRIGGER inject");
            manager.admit(p, "camera");
            assertThrows(RuntimeException.class, () -> manager.ticket(p.invite()));
            assertThrows(RuntimeException.class, () -> manager.admit(p, "camera"));
            manager.prepare(adjacent);
            manager.admit(adjacent, "camera");
            var generic = lower.getBean(RegionalMediaRepository.class);
            assertFalse(generic.activate(l.lease()));
            db.update("INSERT INTO tb_media_session(id,call_id,stream_id,extend) VALUES(1,'other',?,'stale')", l.lease());
            generic.releaseEstablishment(l.lease(), 1, "stale");
            generic.release(l.lease());
            generic.clearStalePending(Long.MAX_VALUE);
            assertEquals(Map.of("edge", 2), generic.counts());
            assertTrue(manager.start(l));
            assertFalse(manager.start(l));
            assertFalse(manager.release(manager.find(l.attempt(), "LOWER").orElseThrow()));
            assertTrue(manager.stop(l));
        }
        try (var second = site("LOWER")) {
            var manager = second.getBean(ManagedCascadeManager.class);
            var entry = new Entry(p, "camera", "EVIDENCE_PENDING", 2);
            assertTrue(manager.pending("LOWER").contains(entry));
            assertFalse(manager.release(new Entry(p, "camera", entry.phase(), 1)));
            assertFalse(manager.release(new Entry(p, "other", entry.phase(), 2)));
            assertFalse(manager.release(new Entry(new Pair(p.upper(), p.lower(), adjacent.invite()), "camera", entry.phase(), 2)));
            assertTrue(manager.release(entry));
            assertFalse(manager.release(entry));
            assertEquals("RELEASED", manager.find(l.attempt(), "LOWER").orElseThrow().phase());
            assertEquals(List.of(adjacent.lower().lease()), db.queryForList("SELECT lease_id FROM tb_regional_media_lease", String.class));
        }
    }

    @Test
    void onlyOneConsumerAndOneReleaseCanWinAcrossInstances() throws Exception {
        var p = pair();
        register(p);
        try (var first = site("LOWER"); var second = site("LOWER")) {
            var left = first.getBean(ManagedCascadeManager.class);
            var right = second.getBean(ManagedCascadeManager.class);
            left.prepare(p);
            var ready = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var a = pool.submit(() -> claim(left, p, ready));
                var b = pool.submit(() -> claim(right, p, ready));
                assertNotEquals(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
                assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_regional_media_lease", Integer.class));
                assertTrue(left.start(p.lower()));
                assertTrue(right.stop(p.lower()));
                var expected = left.find(p.lower().attempt(), "LOWER").orElseThrow();
                var firstRelease = pool.submit(() -> { ready.await(5, TimeUnit.SECONDS); return left.release(expected); });
                var secondRelease = pool.submit(() -> { ready.await(5, TimeUnit.SECONDS); return right.release(expected); });
                assertNotEquals(firstRelease.get(10, TimeUnit.SECONDS), secondRelease.get(10, TimeUnit.SECONDS));
                assertTrue(left.pending("LOWER").isEmpty());
                assertTrue(first.getBean(RegionalMediaStore.class).counts().isEmpty());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static boolean claim(ManagedCascadeManager manager, Pair p, CyclicBarrier ready) throws Exception {
        ready.await(5, TimeUnit.SECONDS);
        try {
            manager.admit(p, "camera");
            return true;
        } catch (org.springframework.dao.DataAccessException | IllegalStateException denied) {
            return false;
        }
    }

    @Test
    void replacedLeaseCannotBeStartedOrReleasedByThePreviousOwner() {
        var p = pair();
        register(p);
        try (var lower = site("LOWER")) {
            var manager = lower.getBean(ManagedCascadeManager.class);
            manager.prepare(p);
            manager.admit(p, "camera");
            db.update("UPDATE tb_regional_media_lease SET created_at=created_at+1");
            assertFalse(manager.start(p.lower()));
            db.update("UPDATE tb_regional_media_lease SET created_at=created_at-1");
            assertTrue(manager.start(p.lower()));
            assertTrue(manager.stop(p.lower()));
            var expected = manager.find(p.lower().attempt(), "LOWER").orElseThrow();
            db.update("UPDATE tb_regional_media_lease SET created_at=created_at+1");
            assertFalse(manager.release(expected));
            assertEquals(expected, manager.pending("LOWER").get(0));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM tb_regional_media_lease", Integer.class));
        }
    }
}
