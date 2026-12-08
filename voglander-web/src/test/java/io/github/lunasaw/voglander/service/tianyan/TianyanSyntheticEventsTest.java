package io.github.lunasaw.voglander.service.tianyan;

import static io.github.lunasaw.voglander.service.tianyan.TianyanSyntheticEvents.Label.*;
import static io.github.lunasaw.voglander.service.tianyan.TianyanSyntheticEvents.Source.*;
import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import io.github.lunasaw.voglander.service.tianyan.TianyanSyntheticEvents.Mutation;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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

class TianyanSyntheticEventsTest {
    @TempDir Path dir;
    private TianyanStore store;
    private TianyanApplication app;
    private TianyanSyntheticEvents events;
    private static final String REF="E-00000001";
    private static final String CREATE="EVT-create_01", CORRECT="EVT-correct_01", REMOVE="EVT-remove_01";

    private void boot(String alpha,String beta) {
        var ds=new DriverManagerDataSource("jdbc:sqlite:"+dir.resolve("events.sqlite")+"?busy_timeout=5000");
        var migration=new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.17-tianyan-fixed-fixture.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.18-tianyan-event-lifecycle.sql"), new ClassPathResource("db/migration/sqlite/1.0.21-tianyan-region-task-snapshot.sql"));
        migration.execute(ds);
        migration.execute(ds);
        var db=new JdbcTemplate(ds);
        db.execute("PRAGMA journal_mode=WAL");
        var tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        store=new TianyanStore(db);
        app=new TianyanApplication(store,tx,new TianyanActors(true,true,true,"1,2"),false);
        events=new TianyanSyntheticEvents(store,app,tx,alpha,beta);
    }

    @Test void durableIdempotentRevisionAndRetractionArePrivateAndReachRegionalFeed() {
        boot("1","2");
        app.prepare("1");
        app.prepare("2");
        long first=app.feedHead("1"),second=app.feedHead("2");
        Instant time=Instant.now().minusSeconds(10);
        var input=new Mutation(REF,0,"A",time,REPORTED);
        var created=events.upsert(FIXTURE_ALPHA,CREATE,input);
        assertEquals(1,created.revision());
        assertEquals(created,events.upsert(FIXTURE_ALPHA,CREATE,input));
        assertEquals(first+1,app.feedHead("1"));
        assertEquals("IDEMPOTENCY_MISMATCH", assertThrows(TianyanApplication.Failure.class,()->events.upsert(
            FIXTURE_ALPHA,CREATE,new Mutation(REF,0,"A",time,CONFIRMED))).code);
        assertEquals(second,app.feedHead("2"));
        assertFalse(hasEvent("2",created.eventId()));
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,
            ()->events.remove(FIXTURE_BETA,REMOVE,REF,1)).status);
        var other=events.upsert(FIXTURE_BETA,CREATE,input);
        assertNotEquals(created.eventId(),other.eventId());

        var correct=new Mutation(REF,1,"A",time.minusSeconds(3),CONFIRMED);
        var revision=events.upsert(FIXTURE_ALPHA,CORRECT,correct);
        assertEquals(created.eventId(),revision.eventId());
        assertEquals(2,revision.revision());
        assertTrue(hasEvent("1",created.eventId()));
        assertEquals("EVENT_REVISION_CONFLICT",assertThrows(TianyanApplication.Failure.class,
            ()->events.remove(FIXTURE_ALPHA,REMOVE,REF,1)).code);
        var retracted=events.remove(FIXTURE_ALPHA,REMOVE,REF,2);
        assertEquals(3,retracted.revision());
        assertTrue(retracted.removed());

        boot("1","2"); // a new connection pool and service instance, same durable facts
        assertEquals(retracted, events.remove(FIXTURE_ALPHA,REMOVE,REF,2));
        assertEquals(created, events.upsert(FIXTURE_ALPHA,CREATE,input));
        assertEquals(revision, events.upsert(FIXTURE_ALPHA,CORRECT,correct));
        assertEquals("EVENT_REVISION_CONFLICT",assertThrows(TianyanApplication.Failure.class,()->events.upsert(
            FIXTURE_ALPHA,"EVT-reattach_01",new Mutation(REF,3,"A",time,CONFIRMED))).code);
        assertFalse(hasEvent("1",created.eventId()));
        assertTrue(hasEvent("2",other.eventId()));
        assertEquals(3,store.eventIdentity("1","FIXTURE_ALPHA",REF).revision());

        var rows=app.feedRows("1","region:440100",first,app.feedHead("1"))
            .stream().map(r->JSONObject.parseObject(r.payload())).toList();
        assertEquals(List.of("event.upsert","event.upsert","event.remove"),rows.stream().map(r->r.getString("type")).toList());
        assertEquals(List.of(1,2,3),rows.stream().map(r->r.getInteger("revision")).toList());
        assertTrue(rows.stream().allMatch(r->created.eventId().equals(r.getString("entityId"))));
        assertTrue(rows.stream().allMatch(r->app.allowsFeedRow("region:440100",r)));
        assertFalse(rows.stream().anyMatch(r->app.allowsFeedRow("region:440600",r)));
        assertNull(rows.get(0).getJSONObject("payload").getString("evidenceId"));
        assertEquals(time.minusSeconds(3).toEpochMilli(),Instant.parse(rows.get(1).getJSONObject("payload")
            .getString("occurredAt")).toEpochMilli());
    }

    @Test void concurrentReplayPublishesOnceAndDisabledBindingsReject() throws Exception {
        boot("1","3");
        app.prepare("1");
        var input=new Mutation(REF,0,"A",Instant.now().minusSeconds(1),REPORTED);
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,()->events.upsert(FIXTURE_BETA,CREATE,input)).status);
        assertEquals(400,assertThrows(TianyanApplication.Failure.class,()->events.upsert(
            FIXTURE_ALPHA,CREATE,new Mutation(REF,0,"not-a-camera",input.occurredAt(),REPORTED))).status);
        long head=app.feedHead("1");
        var pool=Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(()->events.upsert(FIXTURE_ALPHA,CREATE,input));
            var b=pool.submit(()->events.upsert(FIXTURE_ALPHA,CREATE,input));
            assertEquals(a.get(4,TimeUnit.SECONDS),b.get(4,TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
        assertEquals(head+1,app.feedHead("1"));
        boot("","");
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,()->events.upsert(FIXTURE_ALPHA,CREATE,input)).status);
    }

    private boolean hasEvent(String owner,String id) {
        var filters=new TianyanApplication.Filters("440100","fixture-v1",null,null,null,null,null,200,null);
        return app.events(owner,filters).items().stream().map(e->(Map<?,?>)e).anyMatch(e->id.equals(e.get("eventId")));
    }
}
