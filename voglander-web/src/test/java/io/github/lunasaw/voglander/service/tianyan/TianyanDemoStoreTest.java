package io.github.lunasaw.voglander.service.tianyan;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.repository.tianyan.TianyanStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class TianyanDemoStoreTest {
    @TempDir Path dir;
    private TianyanStore store;
    private TianyanApplication app;
    private TransactionTemplate tx;

    private void boot() {
        var ds=new DriverManagerDataSource("jdbc:sqlite:"+dir.resolve("ty.sqlite")+"?busy_timeout=5000");
        var migration=new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"));
        migration.execute(ds);migration.execute(ds); // migration is additive and repeatable on SQLite
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("PRAGMA journal_mode=WAL");
        store=new TianyanStore(jdbc);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        app=new TianyanApplication(store,tx,new TianyanActors(true,true,true,"1,2"));
    }

    private static TianyanApplication.CreateTask task(String kind,String target) {
        return new TianyanApplication.CreateTask(kind,target,"440100","fixture-v1");
    }
    private String create() { return (String)app.create("1","seed-key",task("PERSON_DEMO","P-01")).get("taskId"); }
    private void attach(String id) {
        tx.executeWithoutResult(s-> {
            store.lockActor("1");
            assertTrue(store.attachWindow(store.task("1",id),"child",TianyanApplication.now()));
        });
    }
    private void yieldSample(String id,long fence) {
        tx.executeWithoutResult(s->app.completeSample("1",id,"child",fence));
    }

    @Test void restartReplayFenceScopeEvidenceAndRouteMode() {
        boot();String task=create();
        assertEquals(task,create());
        assertEquals("IDEMPOTENCY_MISMATCH",assertThrows(TianyanApplication.Failure.class,
            ()->app.create("1","seed-key",task("VEHICLE_DEMO","V-01"))).code);
        attach(task);
        String cursor=(String)app.task("1",task).get("snapshotCursor");
        for(int i=0;i<5;i++) yieldSample(task,1);
        var before=app.observations("1",task,null,null,2,null);
        assertEquals(2,before.items().size());assertNotNull(before.nextBefore());
        assertEquals(3,app.observations("1",task,null,null,200,before.nextBefore()).items().size());
        var all=app.observations("1",task,null,null,20,null).items();
        var chronological=new java.util.ArrayList<>(all);java.util.Collections.reverse(chronological);
        assertEquals(List.of("A","B","C","NO_MATCH","A"),chronological.stream()
            .map(o->(Map<?,?>)o).map(o->String.valueOf(o.get("cameraId")==null?o.get("kind"):o.get("cameraId"))).toList());
        var first=(Map<?,?>)all.get(0);var previous=(Map<?,?>)all.get(2);
        assertEquals("WALKING",app.route("1",task,String.valueOf(previous.get("observationId")),
            String.valueOf(first.get("observationId"))).mode());
        var open=app.openEvidence("1",String.valueOf(first.get("evidenceId")),"RECORDING");
        assertEquals("READY",open.get("openStatus"));
        assertTrue(Instant.parse(open.get("availableTo").toString()).isAfter(Instant.parse(open.get("captureAt").toString())));
        var evidenceId=String.valueOf(first.get("evidenceId"));
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,()->app.openEvidence("2",evidenceId,"IMAGE")).status);
        app.prepare("2");
        assertTrue(app.startFeed("2",null,null,cursor).reset());
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,()->app.task("2",task)).status);
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,()->app.task("3",task)).status);

        boot(); // reopen the same SQLite file using fresh stores and service instances
        assertEquals("RUNNING",app.task("1",task).get("state"));
        var replay=app.startFeed("1",task,null,cursor);
        assertFalse(replay.reset());
        assertEquals(10,app.feedRows("1",replay.scope(),replay.after(),replay.ceiling()).size());
        assertTrue(app.startFeed("1",null,"440100",cursor).reset()); // scope binding
        assertEquals("STOPPING",app.stop("1",task,"stop-key").get("state"));
        yieldSample(task,1); // old worker is fenced after stop
        yieldSample(task,2); // even the new fence cannot admit when STOPPING
        assertEquals(5,app.observations("1",task,null,null,20,null).items().size());
    }

    @Test void concurrentSameKeyAndOwnerPrivateEvents() throws Exception {
        boot();app.prepare("1");
        var pool=Executors.newFixedThreadPool(2);
        try {
            var result=pool.invokeAll(List.<Callable<String>>of(this::create,this::create));
            assertEquals(result.get(0).get(),result.get(1).get());
            assertEquals(1,app.tasks("1",null,50,null).items().size());
            assertTrue(app.tasks("2",null,50,null).items().isEmpty());
            var f=new TianyanApplication.Filters("440100","fixture-v1",null,null,null,null,null,2,null);
            assertEquals(2,app.events("1",f).items().size());
            var x=app.events("1",f);
            assertEquals(1,app.events("1",new TianyanApplication.Filters("440100","fixture-v1",null,null,null,null,
                null,2,x.nextCursor())).items().size());
            assertEquals(400,assertThrows(TianyanApplication.Failure.class,()->app.events("2",new TianyanApplication.Filters(
                "440100","fixture-v1",null,null,null,null,null,2,x.nextCursor()))).status);
        } finally {pool.shutdownNow();}
    }

    @Test void referenceDecodeHasNoFallbackAndNoSingleSegmentForgery() {
        var steps=JSONObject.of("steps",List.of(JSONObject.of("polyline","113.3,23.1;113.4,23.2;113.4,23.2;113.5,23.3")));
        assertEquals(3,TianyanReferenceRoutes.decode(com.alibaba.fastjson2.JSON.parseArray(com.alibaba.fastjson2.JSON.toJSONString(steps.get("steps")))).size());
        var routes=new TianyanReferenceRoutes("");
        var output=routes.resolve(new TianyanApplication.RouteInput("WALKING","key",113.3,23.1,113.4,23.2));
        assertEquals("UNAVAILABLE",output.get("status"));assertFalse(output.containsKey("path"));
    }
}
