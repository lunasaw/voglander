package io.github.lunasaw.voglander.service.tianyan;

import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class TianyanLoadFixtureTest {
    @TempDir Path dir;
    private TianyanStore store;
    private TianyanApplication app;
    private TianyanActors actors;
    private TransactionTemplate tx;

    private void open() {
        var ds=new DriverManagerDataSource("jdbc:sqlite:"+dir.resolve("load-fixture.sqlite")+"?busy_timeout=5000");
        new ResourceDatabasePopulator(
            new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.17-tianyan-fixed-fixture.sql"), new ClassPathResource("db/migration/sqlite/1.0.21-tianyan-region-task-snapshot.sql"))
            .execute(ds);
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("PRAGMA journal_mode=WAL");
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        store=new TianyanStore(jdbc);
        actors=new TianyanActors(true,true,true,"1,2");
        app=new TianyanApplication(store,tx,actors,false);
    }

    private TianyanLoadFixture fixture(int rounds) {
        return new TianyanLoadFixture(store,app,actors,tx,"1","LOAD-001",rounds,1000,0);
    }

    @Test void fiftyCamerasProduceRealRowsAndOrderedFeedExactlyOncePerRoundAcrossRestart() {
        open();
        app.prepare("1");
        app.prepare("2");
        long first=app.feedHead("1");
        String resume=app.cursor("1","WORKSPACE",first);
        assertEquals(3,first);
        assertTrue(fixture(2).publishNext());
        open();
        var publisher=fixture(2);
        assertTrue(publisher.publishNext());
        assertFalse(publisher.publishNext());
        assertFalse(fixture(2).publishNext());
        var loaded=store.events("1",0,Long.MAX_VALUE).stream().filter(row->row.kind().equals("LOAD_FIXTURE")).toList();
        assertEquals(100,loaded.size());
        assertEquals(50,loaded.stream().map(TianyanStore.Event::camera).distinct().count());
        assertTrue(loaded.stream().allMatch(row->row.evidence().isEmpty()));
        assertEquals(3,app.feedHead("2"));
        assertEquals(3,store.events("2",0,Long.MAX_VALUE).size());
        assertEquals(3,TianyanCatalog.cameras("440100").size()); // existing tracking scope untouched
        assertEquals(1,TianyanCatalog.cameras("440600").size());

        var start=app.startFeed("1",null,null,resume);
        assertFalse(start.reset());
        var rows=app.feedRows("1",start.scope(),start.after(),start.ceiling());
        assertEquals(100,rows.size());
        var ids=new HashSet<String>();
        for(int i=0;i<100;i++) {
            assertEquals(first+i+1,rows.get(i).seq());
            assertEquals("event.upsert",rows.get(i).type());
            var payload=JSONObject.parseObject(rows.get(i).payload()).getJSONObject("payload");
            assertEquals(TianyanCatalog.LOAD_CAMERAS.get(i%50).id(),payload.getString("cameraId"));
            assertEquals("LOAD_FIXTURE",payload.getString("kind"));
            assertTrue(ids.add(payload.getString("eventId")));
        }
        var filter=new TianyanApplication.Filters(null,"fixture-v1","LOAD_FIXTURE",null,null,null,null,200,null);
        assertEquals(100,app.events("1",filter).items().size());
        assertEquals(0,app.events("2",filter).items().size());
    }

    @Test void duplicatePublisherDoesNotDuplicateAndInvalidBudgetsOrOwnersFailClosed() throws Exception {
        open();
        var pool=Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(()->fixture(1).publishNext());
            var second=pool.submit(()->fixture(1).publishNext());
            assertNotEquals(first.get(5,TimeUnit.SECONDS),second.get(5,TimeUnit.SECONDS));
        } finally {pool.shutdownNow();}
        assertEquals(53,app.feedHead("1"));
        assertThrows(IllegalArgumentException.class,
            ()->new TianyanLoadFixture(store,app,actors,tx,"3","LOAD-001",1,1000,0));
        assertThrows(IllegalArgumentException.class,
            ()->new TianyanLoadFixture(store,app,actors,tx,"1","LOAD-abc",1,1000,0));
        assertThrows(IllegalArgumentException.class,()->fixture(21));
        assertThrows(IllegalArgumentException.class,
            ()->new TianyanLoadFixture(store,app,actors,tx,"1","LOAD-001",361,5000,0));
        assertDoesNotThrow(()->new TianyanLoadFixture(store,app,actors,tx,"1","LOAD-001",360,5000,0));
    }
}
