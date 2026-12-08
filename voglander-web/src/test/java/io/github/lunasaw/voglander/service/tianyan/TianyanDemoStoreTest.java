package io.github.lunasaw.voglander.service.tianyan;

import static org.junit.jupiter.api.Assertions.*;
import java.awt.Color;
import java.nio.file.Path;
import javax.imageio.ImageIO;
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

    private void boot() { boot(false); }

    private void boot(boolean fixedFixture) {
        var ds=new DriverManagerDataSource("jdbc:sqlite:"+dir.resolve("ty.sqlite")+"?busy_timeout=5000");
        var migration=new ResourceDatabasePopulator(new ClassPathResource("db/migration/sqlite/1.0.16-tianyan-demo.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.17-tianyan-fixed-fixture.sql"), new ClassPathResource("db/migration/sqlite/1.0.21-tianyan-region-task-snapshot.sql"));
        migration.execute(ds);migration.execute(ds); // migration is additive and repeatable on SQLite
        var jdbc=new JdbcTemplate(ds);
        jdbc.execute("PRAGMA journal_mode=WAL");
        store=new TianyanStore(jdbc);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        app=new TianyanApplication(store,tx,new TianyanActors(true,true,true,"1,2"),fixedFixture);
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

    @Test void simultaneousColdWorkspaceReadsShareOneEnrollmentAndSeed() throws Exception {
        boot();
        var gate=new java.util.concurrent.CountDownLatch(1);
        var pool=Executors.newFixedThreadPool(8);
        try {
            var requests=new java.util.ArrayList<java.util.concurrent.Future<TianyanApplication.FeedStart>>();
            for(int i=0;i<8;i++) requests.add(pool.submit(()->{
                gate.await();
                return app.startFeed("2",null,null,null);
            }));
            gate.countDown();
            for(var request:requests) assertEquals(3,request.get(5,java.util.concurrent.TimeUnit.SECONDS).ceiling());
            assertEquals(3,store.events("2",0,Long.MAX_VALUE).size());
        } finally { pool.shutdownNow(); }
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

    @Test void fixedFixtureDistinctSameCameraWindowsLateEvidenceAndExplicitArchiveGap() throws Exception {
        boot(true);
        String task=create();
        assertEquals(TianyanFixedFixture.PROFILE,store.fixtureProfile("1",task));
        attach(task);
        for(int i=0;i<6;i++) yieldSample(task,1);
        var initial=app.task("1",task);
        var initialB=byCamera(initial,"B");

        boot(false); // Enrollment toggle applies to new tasks only.
        Thread.sleep(2L);
        yieldSample(task,1);
        yieldSample(task,1); // deterministic cassette is exhausted
        var all=app.observations("1",task,null,null,50,null).items();
        assertEquals(7,all.size());
        assertEquals(initialB,byCamera(app.task("1",task),"B"));
        assertEquals("2026-12-06T12:00:20Z",initialB.get("observedAt"));
        var late=at(all,"2026-12-06T12:00:15Z");
        assertTrue(Instant.parse(late.get("receivedAt").toString()).isAfter(Instant.parse(initialB.get("receivedAt").toString())));

        var a00=at(all,"2026-12-06T12:00:00Z");
        var a60=at(all,"2026-12-06T12:01:00Z");
        assertEquals("A",a00.get("cameraId"));assertEquals("A",a60.get("cameraId"));
        assertNotEquals(a00.get("evidenceId"),a60.get("evidenceId"));
        assertCapture("1",a00,"fixture-a00",false);
        assertCapture("1",a60,"fixture-a60",true);
        String gap=at(all,"2026-12-06T12:00:30Z").get("kind").toString();
        assertEquals("SOURCE_GAP",gap);

        var c50=at(all,"2026-12-06T12:00:50Z");
        String cEvidence=c50.get("evidenceId").toString();
        var missing=app.openEvidence("1",cEvidence,"RECORDING");
        assertEquals("NO_RECORDING",missing.get("openStatus"));
        assertFalse(missing.containsKey("mediaUrl"));
        assertFalse(missing.containsKey("expiresAt"));
        assertEquals(cEvidence,byCamera(app.task("1",task),"C").get("evidenceId"));
        assertEquals("READY",app.openEvidence("1",cEvidence,"IMAGE").get("openStatus"));
        assertFalse(new ClassPathResource("tianyan-demo/fixture-c50.mp4").exists());
        assertEquals(404,assertThrows(TianyanApplication.Failure.class,()->app.openEvidence("2",cEvidence,"IMAGE")).status);
    }

    private static Map<?,?> byCamera(Map<String,Object> task,String camera) {
        return (Map<?,?>)((Map<?,?>)task.get("lastEvidenceByCamera")).get(camera);
    }

    private static Map<?,?> at(List<?> rows,String utc) {
        return rows.stream().map(x->(Map<?,?>)x).filter(r->utc.equals(r.get("observedAt"))).findFirst().orElseThrow();
    }

    private void assertCapture(String owner,Map<?,?> hit,String stem,boolean yellow) throws Exception {
        String id=hit.get("evidenceId").toString();
        for(String kind:List.of("IMAGE","RECORDING")) {
            var content=app.openEvidence(owner,id,kind);
            assertEquals("READY",content.get("openStatus"));
            assertEquals(hit.get("observedAt"),content.get("captureAt"));
            var path=content.get("mediaUrl").toString();
            var grant=app.readMedia(path.substring(path.lastIndexOf('/')+1));
            assertEquals(stem,grant.assetId());
            assertEquals(kind,grant.kind());
            if(kind.equals("RECORDING")) {
                assertEquals(Instant.parse(hit.get("observedAt").toString()).plusSeconds(2),
                    Instant.parse(content.get("availableTo").toString()));
                assertTrue(new ClassPathResource("tianyan-demo/"+grant.assetId()+".mp4").exists());
            } else {
                var png=new ClassPathResource("tianyan-demo/"+grant.assetId()+".png");
                try(var in=png.getInputStream()) {
                    var c=new Color(ImageIO.read(in).getRGB(100,70));
                    assertTrue(c.getRed()>140&&c.getBlue()<80);
                    if(yellow) assertTrue(c.getGreen()>135);
                    else assertTrue(c.getGreen()<75);
                }
            }
        }
    }

    @Test void readsExactlyOneBoundedRouteSecretSource() throws Exception {
        var file=dir.resolve("route-secret");
        var key="a".repeat(32);
        java.nio.file.Files.writeString(file,key+"\n");
        assertEquals(key,TianyanReferenceRoutes.loadServiceKey("",file.toString()));
        assertEquals(key,TianyanReferenceRoutes.loadServiceKey(key,""));
        assertEquals("",TianyanReferenceRoutes.loadServiceKey("",""));
        assertThrows(IllegalArgumentException.class,()->TianyanReferenceRoutes.loadServiceKey(key,file.toString()));
        assertThrows(IllegalArgumentException.class,()->TianyanReferenceRoutes.loadServiceKey("",dir.resolve("absent").toString()));
        java.nio.file.Files.writeString(file,"a".repeat(129));
        assertThrows(IllegalArgumentException.class,()->TianyanReferenceRoutes.loadServiceKey("",file.toString()));
        java.nio.file.Files.writeString(file," ");
        assertThrows(IllegalArgumentException.class,()->TianyanReferenceRoutes.loadServiceKey("",file.toString()));
    }

    @Test void referenceDecodeHasNoFallbackAndNoSingleSegmentForgery() {
        var steps=JSONObject.of("steps",List.of(JSONObject.of("polyline","113.3,23.1;113.4,23.2;113.4,23.2;113.5,23.3")));
        assertEquals(3,TianyanReferenceRoutes.decode(com.alibaba.fastjson2.JSON.parseArray(com.alibaba.fastjson2.JSON.toJSONString(steps.get("steps")))).size());
        var routes=new TianyanReferenceRoutes("");
        var output=routes.resolve(new TianyanApplication.RouteInput("WALKING","key",113.3,23.1,113.4,23.2));
        assertEquals("UNAVAILABLE",output.get("status"));assertFalse(output.containsKey("path"));
    }
}
