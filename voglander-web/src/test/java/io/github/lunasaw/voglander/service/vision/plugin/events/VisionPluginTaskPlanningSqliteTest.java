package io.github.lunasaw.voglander.service.vision.plugin.events;

import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class VisionPluginTaskPlanningSqliteTest {
    private static final String SITE="local-test";
    private static final String PLUGIN="safe.synthetic", VERSION="1.0.0", DETECTOR="fixture.presence", PROFILE="linux.cpu";
    private static final String ZIP="a".repeat(64), MANIFEST="b".repeat(64), IMAGE="c".repeat(64), REPORT="d".repeat(64);

    @Test void durableHoldsProjectOnlyVerifiedPublishedCpu() throws Exception {
        var file=Files.createTempFile("vision-planning-", ".sqlite");
        var config=new SQLiteConfig();
        config.setBusyTimeout(10_000);
        config.enforceForeignKeys(true);
        var ds=new SQLiteDataSource(config);
        ds.setUrl("jdbc:sqlite:"+file);
        var pool=Executors.newFixedThreadPool(2);
        try {
            migrate(ds);
            seedPublished(ds);
            var verified = provider();
            var self = new VisionPluginTaskPlanning(ds,Clock.systemDefaultZone(),SITE,null,(code,v)->Optional.empty());
            var input = new VisionPluginTaskPlanning.Request("合成区域",PLUGIN,VERSION,DETECTOR,PROFILE,"500000","offline-v1");
            assertFalse(self.capabilities().createAvailable());
            assertTrue(self.catalog().isEmpty());
            assertEquals(503,assertThrows(VisionPluginTaskPlanning.Refused.class,() -> self.create(1,"idem-1",input)).status());

            var core=new VisionPluginTaskPlanning(ds,Clock.systemDefaultZone(),SITE,verified,
                (code,v) -> code.equals("500000") && v.equals("offline-v1") ? Optional.of("重庆市") : Optional.empty());
            assertEquals(List.of(new VisionPluginTaskPlanning.Choice(PLUGIN,VERSION,DETECTOR,PROFILE)),core.catalog());
            assertEquals(409,assertThrows(VisionPluginTaskPlanning.Refused.class,() -> core.create(7,"bad-region",
                new VisionPluginTaskPlanning.Request("地域",PLUGIN,VERSION,DETECTOR,PROFILE,"500000","old"))).status());
            assertEquals(409,assertThrows(VisionPluginTaskPlanning.Refused.class,() -> core.create(7,"bad-profile",
                new VisionPluginTaskPlanning.Request("地域",PLUGIN,VERSION,DETECTOR,"linux.gpu",null,null))).status());
            var gate=new CountDownLatch(1);
            var a=pool.submit(()->{gate.await();return core.create(7,"idem-1",input);});
            var b=pool.submit(()->{gate.await();return core.create(7,"idem-1",input);});
            gate.countDown();
            var first=a.get(10,TimeUnit.SECONDS);
            var replay=b.get(10,TimeUnit.SECONDS);
            assertEquals(first.item(),replay.item());
            assertNotEquals(first.created(),replay.created());
            assertEquals("WAITING_FOR_DEVICES",first.item().state());
            assertEquals("NOT_STARTED",first.item().deviceEvaluation());
            assertEquals("重庆市",first.item().regionLabel());
            assertEquals(409,assertThrows(VisionPluginTaskPlanning.Refused.class,() -> core.create(7,"idem-1",
                new VisionPluginTaskPlanning.Request("different",PLUGIN,VERSION,DETECTOR,PROFILE,"500000","offline-v1"))).status());
            assertTrue(core.detail(8,first.item().id()).isEmpty());
            assertTrue(core.list(8,10).isEmpty());
            assertEquals(1,core.list(7,10).size());
            try(var c=ds.getConnection();var st=c.createStatement()) {
                try(var r=st.executeQuery("""
                     SELECT plan_id,image_sha256,(SELECT count(*) FROM tb_biz_task WHERE task_type='VISION_PLUGIN'),
                        (SELECT count(*) FROM tb_biz_task_execution) FROM tb_vision_plugin_task_plan
                     """)){
                    assertTrue(r.next()); assertEquals(first.item().id(),r.getString(1));assertEquals(IMAGE,r.getString(2));
                    assertEquals(0,r.getLong(3));assertEquals(0,r.getLong(4));assertFalse(r.next());
                }
                st.execute("UPDATE tb_vision_plugin_version SET lifecycle_state='REVOKED'");
            }
            assertTrue(core.catalog().isEmpty());
            assertEquals(first.item(),core.create(7,"idem-1",input).item());
            assertEquals(409,assertThrows(VisionPluginTaskPlanning.Refused.class,()->core.create(7,"new-after-revoke",input)).status());
            assertEquals(1,core.list(7,10).size());
        } finally {pool.shutdownNow();Files.deleteIfExists(file);}
    }

    static void seedPublished(SQLiteDataSource ds) throws SQLException {
    try(var c=ds.getConnection(); var p=c.prepareStatement("""
        INSERT INTO tb_vision_plugin_version(site_key,plugin_id,plugin_version,zip_sha256,manifest_sha256,
        runtime_profiles,request_key,upload_ref,lifecycle_state,revision,updated_epoch_ms,evidence_sha256,image_set)
        VALUES (?,?,?,?,?,'linux.cpu,linux.gpu','fixture-reg','fixture-upload','PUBLISHED',4,1,?,?)
        """)) {
        p.setString(1,SITE); p.setString(2,PLUGIN); p.setString(3,VERSION); p.setString(4,ZIP);
        p.setString(5,MANIFEST); p.setString(6,REPORT); p.setString(7,PROFILE+"="+IMAGE+",linux.gpu="+"e".repeat(64));p.executeUpdate();
    }
    }

    static void migrate(SQLiteDataSource ds) throws SQLException {
        try(var c=ds.getConnection()){
            for(String file:List.of("voglander-sqlite.sql","migration/sqlite/1.0.25-vision-plugin-registry.sql",
                "migration/sqlite/1.0.27-vision-plugin-events.sql","migration/sqlite/1.0.32-vision-plugin-task-plan.sql","migration/sqlite/1.0.32-vision-plugin-task-plan.sql")){
                ScriptUtils.executeSqlScript(c,new FileSystemResource(Path.of("../sql",file)));
            }
        }
    }

    static VisionPluginTaskPlanning.TrustedProjection provider() {
        return (site,zip,manifest,report) -> SITE.equals(site) && ZIP.equals(zip) && MANIFEST.equals(manifest) && REPORT.equals(report)
            ? List.of(new VisionPluginTaskPlanning.VerifiedCandidate(PLUGIN,VERSION,DETECTOR,PROFILE,IMAGE,"CPU","SYNTHETIC_NON_IDENTITY"),
                new VisionPluginTaskPlanning.VerifiedCandidate(PLUGIN,VERSION,DETECTOR,"linux.gpu","e".repeat(64),"GPU","SYNTHETIC_NON_IDENTITY"))
            : List.of();
    }
}
