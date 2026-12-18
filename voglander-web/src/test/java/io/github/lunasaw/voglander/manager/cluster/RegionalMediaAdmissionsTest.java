package io.github.lunasaw.voglander.manager.cluster;

import static io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation.GB_RECEIVE;
import static io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation.GB_SEND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository;
import io.github.lunasaw.voglander.repository.config.SqliteRegionalMediaSchemaMigrator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

class RegionalMediaAdmissionsTest {
    @TempDir Path tmp;

    @Test
    void dbTransactionPreventsCrossInstanceOverbookingAndPlacementSurvivesPolicyEdit() throws Exception {
        var fixture = fixture();
        seedLabels(fixture.firstStore);
        fixture.firstStore.replace(policy(1,true,true,false),"1");
        var pool=Executors.newFixedThreadPool(2);
        RegionalMediaAdmissions.Claim one;
        RegionalMediaAdmissions.Claim two;
        try {
            var ready=new CountDownLatch(2);
            var start=new CountDownLatch(1);
            var first=pool.submit(() -> { ready.countDown(); start.await(); return fixture.claim("one", fixture.first, fixture.firstTx); });
            var second=pool.submit(() -> { ready.countDown(); start.await(); return fixture.claim("two", fixture.second, fixture.secondTx); });
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            one=first.get(10,TimeUnit.SECONDS);
            two=second.get(10,TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        assertEquals(Set.of("east","west"), Set.of(one.nodeId(), two.nodeId()));
        fixture.first.activate(one);
        fixture.second.activate(two);
        assertEquals(Map.of("east",1,"west",1),fixture.secondStore.counts());
        assertThrows(IllegalStateException.class, () -> fixture.claim("overbook", fixture.second, fixture.secondTx));

        var committed=fixture.firstStore.replace(policy(2,true,false,true),"1");
        assertEquals(3,committed.revision());
        assertThrows(IllegalStateException.class, () -> fixture.secondStore.replace(policy(2,true,true,false),"1"));
        assertEquals(3,fixture.secondStore.audit(10).size());
        assertEquals(2,fixture.secondStore.allocations(10).size());
        assertThrows(IllegalStateException.class, () -> fixture.claim("draining", fixture.second, fixture.secondTx));
        fixture.first.release(one);
        fixture.second.release(two);
        assertTrue(fixture.firstStore.allocations(10).isEmpty());
        assertEquals(committed,fixture(tmp.resolve("routing.db")).firstStore.read().orElseThrow());
    }

    @Test
    void disabledPolicyDoesNotGovernLegacyAndDoesNotClaimMedia() {
        var fixture = fixture();
        assertFalse(fixture.first.governed("camera"));
        assertThrows(IllegalStateException.class, () -> fixture.claim("off", fixture.first, fixture.firstTx));
        assertTrue(fixture.firstStore.allocations(10).isEmpty());
    }

    @Test
    void explicitFallbackOnlyAndUnsupportedCapabilitiesFailClosed() {
        var fixture = fixture();
        seedLabels(fixture.firstStore);
        fixture.firstStore.replace(policy(1,true,false,false),"1");
        var first=fixture.claim("one", fixture.first, fixture.firstTx);
        assertEquals("east",first.nodeId());
        assertThrows(IllegalStateException.class, () -> fixture.claim("no-fallback", fixture.second, fixture.secondTx));
        fixture.first.release(first);
        assertThrows(IllegalStateException.class, () -> fixture.firstTx.execute(s -> fixture.first.reserve("no-operation",
            "camera",Set.of(RegionalMediaPlanner.Operation.ONVIF_PULL))));
        assertTrue(fixture.firstStore.allocations(10).isEmpty());
    }

    private Fixture fixture() { return fixture(tmp.resolve("routing.db")); }

    private Fixture fixture(Path db) {
        var one = new SQLiteDataSource();
        one.setUrl("jdbc:sqlite:" + db + "?journal_mode=WAL&busy_timeout=5000");
        var two = new SQLiteDataSource();
        two.setUrl(one.getUrl());
        if (!java.nio.file.Files.exists(db)) {
            new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/voglander-sqlite.sql")).execute(one);
        }
        var first = store(one);
        var second = store(two);
        var nodes = mock(MediaNodeManager.class);
        var health = mock(RegionalMediaHealth.class);
        for (String id : List.of("east","west")) {
            var dto=new MediaNodeDTO();
            dto.setServerId(id);
            dto.setEnabled(true);
            dto.setStatus(1);
            when(nodes.getDTOByServerId(id)).thenReturn(dto);
            when(health.health(dto)).thenReturn(RegionalMediaPlanner.Health.READY);
        }
        return new Fixture(first, second, new RegionalMediaAdmissions(first,nodes,health), new RegionalMediaAdmissions(second,nodes,health),
            new TransactionTemplate(new DataSourceTransactionManager(one)),new TransactionTemplate(new DataSourceTransactionManager(two)));
    }

    private static RegionalMediaStore store(SQLiteDataSource source) {
        var jdbc = new JdbcTemplate(source);
        new SqliteRegionalMediaSchemaMigrator(jdbc, source).migrate();
        return new RegionalMediaStore(new RegionalMediaRepository(jdbc), new ObjectMapper());
    }

    private static void seedLabels(RegionalMediaStore store) {
        var tags = new java.util.HashMap<>(store.read().orElseThrow().regionTags());
        tags.put("east", new RegionalMediaTopology.RegionTag("东部", true));
        tags.put("west", new RegionalMediaTopology.RegionTag("西部", true));
        store.replaceRegionTags(0, tags, "1");
    }

    private static RegionalMediaTopology policy(long rev,boolean enabled,boolean fallback,boolean drain) {
        return new RegionalMediaTopology(rev,enabled,Map.of("camera","east"),
            fallback ? Map.of("east",List.of("west")) : Map.of(),
            Map.of("east",new RegionalMediaTopology.NodePolicy("east",1,drain,Set.of(GB_RECEIVE,GB_SEND)),
                   "west",new RegionalMediaTopology.NodePolicy("west",1,drain,Set.of(GB_RECEIVE,GB_SEND))));
    }

    private record Fixture(RegionalMediaStore firstStore,RegionalMediaStore secondStore,RegionalMediaAdmissions first,
        RegionalMediaAdmissions second,TransactionTemplate firstTx,TransactionTemplate secondTx) {
        RegionalMediaAdmissions.Claim claim(String key, RegionalMediaAdmissions service, TransactionTemplate tx) {
            return tx.execute(status -> service.reserve(key,"camera",Set.of(GB_RECEIVE,GB_SEND)));
        }
    }
}
