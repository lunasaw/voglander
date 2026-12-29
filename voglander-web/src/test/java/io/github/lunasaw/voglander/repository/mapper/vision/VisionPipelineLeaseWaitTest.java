package io.github.lunasaw.voglander.repository.mapper.vision;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.BusyHandler;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A valid claim at parameter binding can expire while SQLite waits for the first write. */
@Timeout(15)
class VisionPipelineLeaseWaitTest {
    enum Write { ACQUIRE, LOCK_OWNED, RENEW }

    @TempDir Path directory;
    private DriverManagerDataSource source;
    private JdbcTemplate db;
    private SqlSessionFactory sessions;

    @BeforeEach
    void setUp() {
        source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("frames.db") + "?busy_timeout=5000");
        db = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql"),
            new ClassPathResource("db/migration/sqlite/1.0.60-vision-plugin-runtime.sql")).execute(source);
        assertEquals("wal", db.queryForObject("PRAGMA journal_mode=WAL", String.class));
        db.execute("CREATE TABLE unrelated_writes (id INTEGER PRIMARY KEY)");
        db.update("""
            INSERT INTO tb_biz_task (task_id,task_type,task_name,task_mode,state,planned_count,payload,
                payload_version,owner_type,owner_id)
            VALUES ('task','VISION_PIPELINE','frames','ONCE','RUNNING',1,'{}',1,'USER','7')
            """);
        var config = new MybatisConfiguration(new Environment("frames", new JdbcTransactionFactory(), source));
        config.setDatabaseId("sqlite");
        config.addMapper(VisionPipelineTaskMapper.class);
        sessions = new MybatisSqlSessionFactoryBuilder().build(config);
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void expiryDuringWriteLockWaitPreservesTheClaimForRecovery(Write operation) throws Exception {
        exercise(operation, true);
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void liveLeaseStillAllowsTheWriteAfterAnUnrelatedCommit(Write operation) throws Exception {
        exercise(operation, false);
    }

    private void exercise(Write operation, boolean expireWhileWaiting) throws Exception {
        int fence = operation == Write.ACQUIRE ? 0 : 1;
        db.update("""
            INSERT INTO tb_vision_pipeline_task (task_id,orchestration_id,release_id,release_sha256,plan_sha256,
                device_id,channel_id,source_mode,fencing_token,create_time,update_time)
            VALUES ('task','graph','release',?,?,'camera','door','DEVICE_CHANNEL',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
            """, "a".repeat(64), "b".repeat(64), fence);
        var lease = LocalDateTime.now().plus(expireWhileWaiting ? Duration.ofMillis(750) : Duration.ofSeconds(30));
        db.update("""
            INSERT INTO tb_biz_task_execution (execution_id,task_id,state,planned_at,attempt_count,max_attempts,
                claim_token,worker_node,lease_until)
            VALUES ('run','task','RUNNING',CURRENT_TIMESTAMP,1,3,'first','worker',?)
            """, lease.toString());
        var extended = lease.plusMinutes(1);
        int affected = waitForWriter(operation, lease, extended, expireWhileWaiting);

        boolean renewed = !expireWhileWaiting && operation == Write.RENEW;
        boolean changed = !expireWhileWaiting && operation != Write.RENEW;
        var pipeline = db.queryForMap("SELECT version,fencing_token FROM tb_vision_pipeline_task WHERE task_id='task'");
        var execution = db.queryForMap("""
            SELECT version,lease_until,claim_token,state FROM tb_biz_task_execution WHERE execution_id='run'
            """);
        assertAll(
            () -> assertEquals(expireWhileWaiting ? 0 : 1, affected, "affected rows"),
            () -> assertEquals(changed ? 1 : 0, pipeline.get("version"), "pipeline version"),
            () -> assertEquals(changed ? 1 : fence, pipeline.get("fencing_token"), "frame fence"),
            () -> assertEquals(renewed ? 1 : 0, execution.get("version"), "execution version"),
            () -> assertEquals((renewed ? extended : lease).toString(), execution.get("lease_until"), "lease"),
            () -> assertEquals("first", execution.get("claim_token")),
            () -> assertEquals("RUNNING", execution.get("state")),
            () -> assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM unrelated_writes", Integer.class)));
    }

    private int waitForWriter(Write operation, LocalDateTime lease, LocalDateTime extended,
        boolean expireWhileWaiting) throws Exception {
        var blocked = new CompletableFuture<LocalDateTime>();
        var released = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try (var writer = source.getConnection(); var sql = writer.createStatement()) {
            writer.setAutoCommit(false);
            assertEquals(1, sql.executeUpdate("INSERT INTO unrelated_writes DEFAULT VALUES"));
            var result = worker.submit(() -> {
                try (var session = sessions.openSession()) {
                    var mapper = session.getMapper(VisionPipelineTaskMapper.class);
                    // The native busy callback proves SQLite is already executing the bound statement.
                    BusyHandler.setHandler(session.getConnection(), new BusyHandler() {
                        @Override
                        protected int callback(int attempts) {
                            blocked.complete(LocalDateTime.now());
                            try {
                                return attempts == 0 && released.await(5, TimeUnit.SECONDS) ? 1 : 0;
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return 0;
                            }
                        }
                    });
                    var now = LocalDateTime.now();
                    int affected = switch (operation) {
                        case ACQUIRE -> mapper.acquire("task", "run", "first", 1, 1, now);
                        case LOCK_OWNED -> mapper.lockOwned("task", "run", "first", 1, 1, now);
                        case RENEW -> mapper.renew("task", "run", "first", now, extended);
                    };
                    session.commit();
                    return affected;
                } catch (Exception failure) {
                    blocked.completeExceptionally(failure);
                    throw failure;
                }
            });
            assertTrue(blocked.get(5, TimeUnit.SECONDS).isBefore(lease), "the bound write must block before expiry");
            if (expireWhileWaiting) {
                TimeUnit.MILLISECONDS.sleep(Duration.between(LocalDateTime.now(), lease).toMillis() + 50);
            }
            assertEquals(expireWhileWaiting, LocalDateTime.now().isAfter(lease), "lease at writer release");
            writer.commit();
            released.countDown();
            return result.get(5, TimeUnit.SECONDS);
        } finally {
            released.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS), "mapper thread did not stop");
        }
    }
}
