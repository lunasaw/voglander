package io.github.lunasaw.voglander.service.vision.plugin.events;

import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteConfig;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.core.io.FileSystemResource;
import org.sqlite.SQLiteDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

final class VisionPluginRuntimeTaskSqliteTest {
    private static final String SITE="test-site", TASK="test-task", EXEC="test-execution";
    private static final String TOKEN_A="synthetic-test-claim-token-one", TOKEN_B="synthetic-test-claim-token-two";
    private static final Instant NOW=Instant.parse("2026-12-08T05:00:00Z");

    @Test void nativeOwnershipClaimsExpiryAndCommitAreAuthoritative() throws Exception {
        var path=Files.createTempFile("vision-runtime-test-", ".sqlite");
        var config=new SQLiteConfig();
        config.setBusyTimeout(10_000);
        config.enforceForeignKeys(true);
        var source=new SQLiteDataSource(config);
        source.setUrl("jdbc:sqlite:" + path);
        var pool=Executors.newFixedThreadPool(2);
        var clock=new TestClock();
        try {
            try(var c=source.getConnection(); var st=c.createStatement()) {
                for (var file : new String[]{"../../voglander-sqlite.sql", "1.0.9-durable-business-task-engine.sql", "1.0.27-vision-plugin-events.sql",
                    "1.0.31-vision-plugin-native-task.sql"}) {
                    ScriptUtils.executeSqlScript(c, new FileSystemResource(Path.of("../sql/migration/sqlite/",file).normalize()));
                }
                st.execute("""
                    INSERT INTO tb_biz_task(task_id, task_type, task_name, task_mode, state, payload, payload_version,
                    owner_type, owner_id, organization_id) VALUES
                    ('test-task','VISION_PLUGIN','safe sample','ONCE','RUNNING','{}',1,'USER','7','test-site'),
                    ('wrong-type','AI_ANALYSIS','not this runtime','ONCE','RUNNING','{}',1,'USER','7','test-site')
                    """);
                st.execute("""
                    INSERT INTO tb_biz_task_execution(execution_id, task_id, planned_at, state, attempt_count, max_attempts,
                    claim_token, lease_until) VALUES
                    ('test-execution','test-task','2026-12-08T05:00:00','RUNNING',1,5,'synthetic-test-claim-token-one','2026-12-08T05:00:12')
                    """);
            }
            var approved=new VisionPluginRuntimeTask.PublishedProfile("safe.fixture", "1.0.0", "a".repeat(64), "cpu", "fixture.presence", "CPU");
            var runtime=new VisionPluginRuntimeTask(source, clock, SITE, (site,id,version,profile,detector) ->
                SITE.equals(site) && approved.pluginId().equals(id) && approved.version().equals(version) &&
                    approved.profile().equals(profile) && approved.detector().equals(detector)?Optional.of(approved):Optional.empty());
            assertFalse(runtime.mayRead(7,TASK));
            assertThrows(VisionPluginRuntimeTask.Denied.class, () -> runtime.bind(8,TASK,"safe.fixture","1.0.0","cpu","fixture.presence"));
            assertThrows(VisionPluginRuntimeTask.Denied.class, () -> runtime.bind(7,"wrong-type","safe.fixture","1.0.0","cpu","fixture.presence"));
            assertThrows(VisionPluginRuntimeTask.Denied.class, () -> runtime.bind(7,TASK,"safe.fixture","1.0.0","gpu","fixture.presence"));
            runtime.bind(7,TASK,"safe.fixture","1.0.0","cpu","fixture.presence");
            runtime.bind(7,TASK,"safe.fixture","1.0.0","cpu","fixture.presence");
            assertTrue(runtime.mayRead(7,TASK));
            assertFalse(runtime.mayRead(8,TASK));
            var a=new VisionPluginRuntimeTask.Claim(TASK,EXEC,1,TOKEN_A);
            assertFalse(a.toString().contains(TOKEN_A));
            assertThrows(VisionPluginRuntimeTask.Denied.class, () -> runtime.append(new VisionPluginRuntimeTask.Claim(TASK,EXEC,1,TOKEN_B),event("wrong")));
            var first=runtime.append(a,event("first"));
            try(var c=source.getConnection(); var st=c.createStatement()) {
                c.setAutoCommit(false);
                st.execute("UPDATE tb_biz_task_execution SET attempt_count=2, claim_token='synthetic-test-claim-token-two', lease_until='2026-12-08T05:00:22'");
                var started = new CountDownLatch(1);
                var outOfDate = pool.submit(() -> { started.countDown();
                    return assertThrows(VisionPluginRuntimeTask.Denied.class, () -> runtime.append(a,event("old"))); });
                assertTrue(started.await(5,TimeUnit.SECONDS));
                c.commit();
                assertNotNull(outOfDate.get(10,TimeUnit.SECONDS));
            }
            var b=new VisionPluginRuntimeTask.Claim(TASK,EXEC,2,TOKEN_B);
            assertEquals(first,runtime.append(b,event("first")));

            // Deliberately expire the lease between event/outbox SQL and transaction commit. The attempt must roll back both rows and the cursor.
            clock.expireDuringCommit=true;
            assertThrows(VisionPluginRuntimeTask.Denied.class,() -> runtime.append(b,event("late")));
            assertEquals(1,new VisionPluginEventReader(source).read(SITE,TASK,0,100).events().size());
            clock.expireDuringCommit=false;
            clock.calls.set(0);
            try(var c=source.getConnection(); var st=c.createStatement()) {
                st.execute("UPDATE tb_biz_task_execution SET lease_until='2026-12-08T05:01:00'");
            }
            assertEquals(first.cursor()+1,runtime.append(b,event("next")).cursor());

            // A concurrent native stop takes the real SQLite transaction lock and commits before this submission.
            try(var stopper=source.getConnection(); var st=stopper.createStatement()) {
                stopper.setAutoCommit(false);
                st.execute("UPDATE tb_biz_task SET state='CANCELLING', schedule_version=2 WHERE task_id='test-task'");
                var started=new CountDownLatch(1);
                var raced=pool.submit(() -> {started.countDown();
                    return assertThrows(VisionPluginRuntimeTask.Denied.class,() -> runtime.append(b,event("after-stop")));});
                assertTrue(started.await(5,TimeUnit.SECONDS));
                stopper.commit();
                assertNotNull(raced.get(10,TimeUnit.SECONDS));
            }
            assertEquals(2,new VisionPluginEventReader(source).read(SITE,TASK,0,100).events().size());
            assertTrue(runtime.mayRead(7,TASK)); // Stopping a task never exposes others' history and does not erase own history.
            try(var c=source.getConnection(); var st=c.createStatement()) {
                st.execute("UPDATE tb_biz_task SET owner_id='8' WHERE task_id='test-task'");
            }
            assertFalse(runtime.mayRead(7,TASK));
            assertFalse(runtime.mayRead(8,TASK)); // A pinned binding is not silently transferable.
        } finally { pool.shutdownNow(); Files.deleteIfExists(path); }
    }

    private static byte[] event(String id) {
        return """
          {"specversion":"1.0","type":"voglander.vision.detected.v1","source":"urn:voglander:execution:test-execution",
            "id":"%s","time":"2026-12-08T05:00:00Z","data":{"detectionType":"fixture.presence","confidence":1}}
          """.formatted(id).getBytes(StandardCharsets.UTF_8);
    }

    private static final class TestClock extends Clock {
        private final AtomicLong calls=new AtomicLong();
        private boolean expireDuringCommit;
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return NOW.plusSeconds(expireDuringCommit && calls.incrementAndGet()>1?60:0);}
    }
}
