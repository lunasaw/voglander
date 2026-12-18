package io.github.lunasaw.voglander.manager.cluster;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore.Allocation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore.Audit;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology.NodePolicy;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository;
import io.github.lunasaw.voglander.repository.config.SqliteRegionalMediaSchemaMigrator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;

class RegionalMediaPersistenceTest {
    private static final long PRECISE_MILLIS = 9_007_199_254_740_993L;
    private static final String POLICY = "SELECT revision, epoch, body FROM tb_regional_media_policy WHERE id=1";
    private static final String CONFLICT = "区域调度策略已变更，请刷新后重试";

    @TempDir Path directory;

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    static AnnotationConfigApplicationContext open(DataSource source, ObjectMapper mapper) {
        var context = new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class, () -> source);
        context.registerBean(JdbcTemplate.class, () -> new JdbcTemplate(source));
        context.registerBean(ObjectMapper.class, () -> mapper);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(source));
        context.register(Transactions.class, RegionalMediaStore.class,
            RegionalMediaRepository.class, SqliteRegionalMediaSchemaMigrator.class);
        context.refresh();
        return context;
    }

    private DataSource database() {
        return new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("regional.db") + "?busy_timeout=10000");
    }

    @Test
    void serializesConcurrentRevisionsAndRollsBackFailedAudit() throws Exception {
        verifyTransactions(database());
    }

    static void verifyTransactions(DataSource source) throws Exception {
        var jdbc = new JdbcTemplate(source);
        try (var first = open(source, new ObjectMapper()); var second = open(source, new ObjectMapper())) {
            var store = first.getBean(RegionalMediaStore.class);
            var peer = second.getBean(RegionalMediaStore.class);
            assertEquals(RegionalMediaTopology.empty(), store.read().orElseThrow());
            var old = new Audit(0, "old", Instant.ofEpochMilli(PRECISE_MILLIS), "保留原审计");
            insertAudit(jdbc, old);
            var gate = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var left = pool.submit(() -> compete(store, gate, "left"));
                var right = pool.submit(() -> compete(peer, gate, "right"));
                var a = left.get(15, TimeUnit.SECONDS);
                var b = right.get(15, TimeUnit.SECONDS);
                assertNotEquals(a == null, b == null);
                var winner = a == null ? b : a;
                assertEquals(winner, peer.read().orElseThrow());
                assertEquals(1L, winner.revision());
                var latest = store.audit(0);
                assertEquals(1, latest.size());
                assertEquals(a == null ? "right" : "left", latest.get(0).operator());
                assertEquals("调度 启用；设备 1；节点 1；回退区域 0", latest.get(0).summary());
                assertEquals(List.of(latest.get(0), old), peer.audit(100));
            } finally {
                pool.shutdownNow();
            }

            var before = jdbc.queryForMap(POLICY);
            assertEquals(1L, ((Number) before.get("epoch")).longValue());
            assertEquals(CONFLICT, assertThrows(IllegalStateException.class,
                () -> peer.replace(RegionalMediaTopology.empty(), "late")).getMessage());
            assertEquals(before, jdbc.queryForMap(POLICY));

            // The insert follows the policy CAS. The conflict must undo both the new body and writer epoch.
            var reserved = new Audit(2, "previous", Instant.ofEpochMilli(-1), "保留冲突行");
            insertAudit(jdbc, reserved);
            var rows = peer.audit(10);
            var current = store.read().orElseThrow();
            assertThrows(DataAccessException.class, () -> store.replace(current, "writer"));
            assertThrows(DataAccessException.class, () -> peer.replaceRegionTags(1, current.regionTags(), "labels"));
            assertEquals(before, jdbc.queryForMap(POLICY));
            assertEquals(rows, store.audit(10));
            assertEquals(reserved, rows.get(0));
            assertEquals(old, rows.get(2));

            // A stale SQL revision with a still-current serialized body must also fail the CAS.
            jdbc.update("UPDATE tb_regional_media_policy SET revision=3 WHERE id=1");
            var inconsistent = jdbc.queryForMap(POLICY);
            assertEquals(CONFLICT, assertThrows(IllegalStateException.class,
                () -> store.replace(current, "stale")).getMessage());
            assertEquals(inconsistent, jdbc.queryForMap(POLICY));
            assertEquals(rows, peer.audit(10));
        }
    }

    private static RegionalMediaTopology compete(RegionalMediaStore store, CyclicBarrier gate, String actor) throws Exception {
        var node = new NodePolicy("beijing", 12, false, Set.of(Operation.ONVIF_PULL));
        var proposal = new RegionalMediaTopology(0, true, Map.of(actor, "beijing"), Map.of(), Map.of("media", node));
        gate.await(10, TimeUnit.SECONDS);
        try {
            return store.replace(proposal, actor);
        } catch (IllegalStateException conflict) {
            assertEquals(CONFLICT, conflict.getMessage());
            return null;
        }
    }

    private static void insertAudit(JdbcTemplate jdbc, Audit row) {
        jdbc.update("INSERT INTO tb_regional_media_audit(revision,operator_id,changed_at,summary) VALUES (?,?,?,?)",
            row.revision(), row.operator(), row.changedAt().toEpochMilli(), row.summary());
    }

    @Test
    void cleansOnlyExpiredPendingAndUnchangedManualLeases() {
        var source = database();
        // Pending lease cleanup also checks for unfinished recovery in tb_media_session.
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        verifyLeases(source);
    }

    static void verifyLeases(DataSource source) {
        var active = lease("onvif:a", 10);
        var recent = lease("onvif:b", 11);
        var pinned = lease("other", PRECISE_MILLIS);
        try (var context = open(source, new ObjectMapper())) {
            var store = context.getBean(RegionalMediaStore.class);
            store.claim(active, 120);
            store.claim(recent, 0);
            store.claim(pinned, 0);
            store.claim(lease("expired", 9), 119);
            store.claim(lease("onvif:pending", 8), 120);
            var other = new Allocation("onvif:gb", "cam", "other", "beijing", "GB_RECEIVE", "LOCAL", Instant.EPOCH);
            store.claim(other, 0);
            store.clearStalePending(120);
            assertEquals(Map.of("media", 4, "other", 1), store.counts());
            assertEquals("区域媒体预留已过期", assertThrows(IllegalStateException.class,
                () -> store.activate("expired")).getMessage());
            store.activate(active.leaseId());
            assertThrows(DataAccessException.class, () -> store.claim(active, 0));
            assertEquals(List.of(active), store.manualPreviewsBefore(10, "", 100));
            assertEquals(List.of(recent), store.manualPreviewsBefore(11, active.leaseId(), 100));
            assertEquals(List.of(active), store.manualPreviewsBefore(11, "", 0));
            assertFalse(store.releaseAbsentManualPreview(other));
            store.clearStalePending(121);
            assertEquals(List.of(pinned), store.allocations(0));
            assertEquals(List.of(pinned, recent, active, other), store.allocations(100));
        }
        try (var context = open(source, new ObjectMapper())) {
            var store = context.getBean(RegionalMediaStore.class);
            assertEquals(Map.of("media", 3, "other", 1), store.counts());
            store.release(active.leaseId());
            var replacement = lease(active.leaseId(), 20);
            store.claim(replacement, 0);
            assertFalse(store.releaseAbsentManualPreview(active));
            assertTrue(store.releaseAbsentManualPreview(replacement));
            assertFalse(store.releaseAbsentManualPreview(replacement));
            assertEquals(List.of(recent), store.manualPreviewsBefore(100, "", 100));
            store.release(recent.leaseId());
            store.release(recent.leaseId());
            assertEquals(Map.of("media", 1, "other", 1), store.counts());
        }
    }

    private static Allocation lease(String id, long timestamp) {
        return new Allocation(id, "cam", "media", "beijing", "ONVIF_PULL", "LOCAL", Instant.ofEpochMilli(timestamp));
    }
}
