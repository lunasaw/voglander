package io.github.lunasaw.voglander.manager.cluster;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology.NodePolicy;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaTopology.RegionTag;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository;
import io.github.lunasaw.voglander.repository.config.SqliteRegionalMediaSchemaMigrator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RegionalMediaTagStoreTest {
    @TempDir Path directory;

    @Test
    void legacyJsonRetainsReferencesAndOldClientDoesNotLoseTitlesOrUnassignedTags() throws Exception {
        try (var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true)) {
            var jdbc = new JdbcTemplate(source);
            var json = new ObjectMapper();
            new SqliteRegionalMediaSchemaMigrator(jdbc, source).migrate();
            var store = new RegionalMediaStore(new RegionalMediaRepository(jdbc), json);
            jdbc.update("UPDATE tb_regional_media_policy SET revision=7, body=? WHERE id=1", """
                {"revision":7,"dispatchEnabled":false,"deviceRegions":{"old":"legacy"},"fallbacks":{"beijing":["other"]},
                "nodes":{"zlm-shanghai":{"region":"shanghai","capacity":64,"draining":false,"operations":["ONVIF_PULL"]}}}
                """);
            var legacy = store.read().orElseThrow();
            assertEquals(Set.of("legacy", "other", "beijing", "shanghai"), legacy.regionTags().keySet());
            assertEquals("北京", legacy.regionTags().get("beijing").name());
            assertEquals("上海", legacy.regionTags().get("shanghai").name());
            assertEquals("legacy", legacy.regionTags().get("legacy").name());
            var tags = new java.util.LinkedHashMap<>(legacy.regionTags());
            tags.put("shanghai", new RegionTag(" 上海东区 ", true));
            tags.put("unused", new RegionTag("机房标签", false));
            var saved = store.replaceRegionTags(7, tags, "actor-1");
            assertEquals("上海东区", saved.regionTags().get("shanghai").name());
            assertFalse(saved.dispatchEnabled());
            assertEquals(legacy.nodes(), saved.nodes());
            assertThrows(IllegalStateException.class, () -> store.replace(legacy, "actor-2"));
            assertThrows(IllegalStateException.class, () -> store.replaceRegionTags(7, tags, "actor-2"));
            assertThrows(IllegalArgumentException.class, () -> store.replace(
                new RegionalMediaTopology(8, false, saved.deviceRegions(), saved.fallbacks(), saved.nodes(), tags), "actor-2"));
            var oldClient = json.readValue("""
                {"revision":8,"dispatchEnabled":false,"deviceRegions":{"other-device":"shanghai"},"fallbacks":{},
                "nodes":{"zlm-shanghai":{"region":"shanghai","capacity":64,"draining":false,"operations":["ONVIF_PULL"]}}}
                """, RegionalMediaTopology.class);
            var after = store.replace(oldClient, "actor-2");
            assertEquals(saved.regionTags(), after.regionTags());
            assertEquals(after, store.read().orElseThrow());
            assertEquals(9, after.revision());
            assertTrue(store.audit(2).get(1).summary().contains("区域标签"));
        }
    }

    @Test
    void validatesTagLifecycleIncludingLiveAllocationsAndRejectsFreehandAssignments() {
        try (var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true)) {
            var jdbc = new JdbcTemplate(source);
            new SqliteRegionalMediaSchemaMigrator(jdbc, source).migrate();
            var store = new RegionalMediaStore(new RegionalMediaRepository(jdbc), new ObjectMapper());
            var tags = new java.util.HashMap<>(store.read().orElseThrow().regionTags());
            tags.put("east", new RegionTag("东部", true));
            tags.put("west", new RegionTag("西部", true));
            store.replaceRegionTags(0, tags, "actor-1");
            var nodes = Map.of("actual-zlm", new NodePolicy("east", 20, false, Set.of(Operation.GB_RECEIVE)));
            assertThrows(IllegalArgumentException.class, () -> store.replace(
                new RegionalMediaTopology(1, false, Map.of("cam", "freehand"), Map.of(), nodes), "actor-2"));
            store.replace(new RegionalMediaTopology(1, false, Map.of(), Map.of("east", List.of("west")), nodes), "actor-2");
            var deactivated = new java.util.HashMap<>(tags);
            deactivated.put("west", new RegionTag("西部", false));
            assertThrows(IllegalArgumentException.class, () -> store.replaceRegionTags(2, deactivated, "actor-1"));
            assertThrows(IllegalArgumentException.class, () -> store.replaceRegionTags(2,
                Map.of("east", new RegionTag("东部",true)), "actor-1"));
            store.replace(new RegionalMediaTopology(2, false, Map.of(), Map.of(), nodes), "actor-2");
            jdbc.update("INSERT INTO tb_regional_media_lease(lease_id,device_id,node_id,region,operation,reason,created_at,releasable_before) VALUES (?,?,?,?,?,?,?,?)",
                "lease", "cam", "actual-zlm", "west", "GB_RECEIVE", "LOCAL", 1, 1);
            assertThrows(IllegalArgumentException.class, () -> store.replaceRegionTags(3, deactivated, "actor-1"));
            jdbc.update("DELETE FROM tb_regional_media_lease WHERE lease_id=?", "lease");
            var after = store.replaceRegionTags(3, deactivated, "actor-1");
            assertFalse(after.regionTags().get("west").active());
            assertThrows(IllegalArgumentException.class, () -> store.replace(
                new RegionalMediaTopology(4, false, Map.of("device", "west"), Map.of(), nodes), "actor-2"));
        }
    }

    @Test
    void simultaneousTagAndTopologyWritesAllowOnlyOneRevision() throws Exception {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("policy.db") + "?busy_timeout=5000");
        var jdbc = new JdbcTemplate(source);
        new SqliteRegionalMediaSchemaMigrator(jdbc, source).migrate();
        var store = new RegionalMediaStore(new RegionalMediaRepository(jdbc), new ObjectMapper());
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        var tags = new java.util.HashMap<>(store.read().orElseThrow().regionTags());
        tags.put("shanghai", new RegionTag("上海东区", true));
        Callable<String> labelEdit = () -> {
            assertTrue(start.await(5, TimeUnit.SECONDS));
            try {
                transactions.execute(status -> store.replaceRegionTags(0, tags, "tag-actor"));
                return "saved";
            } catch (IllegalStateException conflict) {
                return "conflict";
            }
        };
        Callable<String> bindingEdit = () -> {
            assertTrue(start.await(5, TimeUnit.SECONDS));
            try {
                transactions.execute(status -> store.replace(new RegionalMediaTopology(
                    0, false, Map.of("device", "beijing"), Map.of(), Map.of()), "binding-actor"));
                return "saved";
            } catch (IllegalStateException conflict) {
                return "conflict";
            }
        };
        try {
            var labels = pool.submit(labelEdit);
            var bindings = pool.submit(bindingEdit);
            start.countDown();
            assertEquals(Set.of("saved", "conflict"), Set.of(labels.get(10, TimeUnit.SECONDS), bindings.get(10, TimeUnit.SECONDS)));
            assertEquals(1, store.read().orElseThrow().revision());
            assertEquals(1, store.audit(5).size());
        } finally {
            pool.shutdownNow();
        }
    }
}
