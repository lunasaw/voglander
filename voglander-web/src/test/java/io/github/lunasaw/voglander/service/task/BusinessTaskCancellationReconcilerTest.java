package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.repository.mapper.BizTaskMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.sqlite.SQLiteDataSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class BusinessTaskCancellationReconcilerTest {
    @TempDir
    Path tmp;

    @Test
    void abandonsFutureRunsButWaitsForAnInFlightClaim() throws Exception {
        var fixture = new Fixture();
        fixture.task("t", "2026-01-01 00:00:00");
        fixture.execution("t", "e1", "PENDING", 0, 0);
        fixture.execution("t", "e2", "RUNNING", 1, 0);
        var reconcile = fixture.reconciler();

        reconcile.run();

        assertEquals("CANCELLING", fixture.taskRow("t").get("state"));
        assertEquals("CANCELLED", fixture.executionRow("e1").get("state"));
        fixture.complete("t", "e2");
        reconcile.run();
        assertEquals("CANCELLED", fixture.taskRow("t").get("state"));
        assertEquals(6, fixture.taskRow("t").get("cancelled_count"));
        assertNull(fixture.taskRow("t").get("next_plan_time"));
    }

    @Test
    void drainsPendingAndRetryButPreservesRunningUntilWorkerCompletes() throws Exception {
        var fixture = new Fixture();
        fixture.task("mixed", "2026-01-01 00:00:00");
        fixture.execution("mixed", "pending", "PENDING", 0, 7);
        fixture.execution("mixed", "retry", "RETRY_WAIT", 1, 8);
        fixture.execution("mixed", "running", "RUNNING", 2, 9);
        var originalTask = fixture.taskRow("mixed");
        var originalRunning = fixture.executionRow("running");
        var reconcile = fixture.reconciler();

        reconcile.run();

        assertEquals(originalTask, fixture.taskRow("mixed"));
        fixture.assertCancelledExecution("pending", 8);
        fixture.assertCancelledExecution("retry", 9);
        assertEquals(originalRunning, fixture.executionRow("running"));
        var cancelledPending = fixture.executionRow("pending");
        var cancelledRetry = fixture.executionRow("retry");

        fixture.complete("mixed", "running");
        var completed = fixture.executionRow("running");
        reconcile.run();

        fixture.assertTerminalTask("mixed", 6, 5);
        assertEquals(1, fixture.taskRow("mixed").get("failed_count"));
        assertEquals(completed, fixture.executionRow("running"));
        assertEquals(cancelledPending, fixture.executionRow("pending"));
        assertEquals(cancelledRetry, fixture.executionRow("retry"));
        var terminal = fixture.taskRow("mixed");

        reconcile.run();

        assertEquals(terminal, fixture.taskRow("mixed"));
        assertEquals(cancelledPending, fixture.executionRow("pending"));
        assertEquals(cancelledRetry, fixture.executionRow("retry"));
        assertEquals(completed, fixture.executionRow("running"));
    }

    @Test
    void workerCompletionAfterScanIsIncludedInCancellationTotals() throws Exception {
        var fixture = new Fixture();
        fixture.task("racing", "2026-01-01 00:00:00");
        fixture.execution("racing", "pending", "PENDING", 0, 7);
        fixture.execution("racing", "running", "RUNNING", 1, 9);
        fixture.afterScan = candidates -> {
            assertEquals(List.of("racing"), candidates);
            assertEquals("RUNNING", fixture.executionRow("running").get("state"));
            fixture.complete("racing", "running");
        };

        fixture.reconciler().run();

        fixture.assertTerminalTask("racing", 6, 5);
        assertEquals(1, fixture.taskRow("racing").get("failed_count"));
        assertEquals("FAILED", fixture.executionRow("running").get("state"));
        assertEquals(10, fixture.executionRow("running").get("version"));
        fixture.assertCancelledExecution("pending", 8);
    }

    @Test
    void staleCandidateDoesNotChangeTaskOrExecutions() throws Exception {
        var fixture = new Fixture();
        fixture.task("stale", "2026-01-01 00:00:00");
        fixture.execution("stale", "pending", "PENDING", 0, 7);
        fixture.execution("stale", "retry", "RETRY_WAIT", 1, 8);
        var originalPending = fixture.executionRow("pending");
        var originalRetry = fixture.executionRow("retry");
        fixture.afterScan = candidates -> {
            assertEquals(List.of("stale"), candidates);
            assertEquals(1, fixture.db.update("""
                UPDATE tb_biz_task SET state = 'FAILED', version = version + 1 WHERE task_id = 'stale'
                """));
        };

        fixture.reconciler().run();

        assertEquals("FAILED", fixture.taskRow("stale").get("state"));
        assertEquals(4, fixture.taskRow("stale").get("version"));
        assertEquals(originalPending, fixture.executionRow("pending"));
        assertEquals(originalRetry, fixture.executionRow("retry"));
    }

    @Test
    void taskWriteFailureRollsBackItsExecutionButKeepsEarlierCommit() throws Exception {
        var fixture = new Fixture();
        fixture.task("second", "2026-01-01 00:00:00");
        fixture.task("first", "2026-01-01 00:00:00");
        fixture.execution("first", "first-pending", "PENDING", 0, 7);
        fixture.execution("second", "second-pending", "PENDING", 0, 8);
        var beforeTask = fixture.taskRow("second");
        var beforeExecution = fixture.executionRow("second-pending");
        fixture.db.execute("""
            CREATE TRIGGER fail_second_cancel BEFORE UPDATE OF state ON tb_biz_task
            WHEN OLD.task_id = 'second' AND NEW.state = 'CANCELLED'
            BEGIN
              SELECT CASE WHEN EXISTS (
                SELECT 1 FROM tb_biz_task_execution WHERE execution_id = 'second-pending' AND state = 'CANCELLED'
              ) THEN RAISE(ABORT, 'fixture failure after execution write')
                ELSE RAISE(ABORT, 'fixture failure before execution write') END;
            END
            """);

        DataAccessException failure = assertThrows(DataAccessException.class, fixture.reconciler()::run);

        assertTrue(failure.getMostSpecificCause().getMessage().contains("fixture failure after execution write"));
        fixture.assertTerminalTask("first", 7, 4);
        fixture.assertCancelledExecution("first-pending", 8);
        assertEquals(beforeTask, fixture.taskRow("second"));
        assertEquals(beforeExecution, fixture.executionRow("second-pending"));
    }

    private final class Fixture {
        private final SQLiteDataSource source = new SQLiteDataSource();
        private final JdbcTemplate db;
        private final TransactionTemplate tx;
        private final BizTaskManager manager;
        private Consumer<List<String>> afterScan = ignored -> {};

        private Fixture() throws Exception {
            source.setUrl("jdbc:sqlite:" + tmp.resolve("cancellation.db"));
            db = new JdbcTemplate(source);
            var transactionManager = new DataSourceTransactionManager(source);
            tx = new TransactionTemplate(transactionManager);
            new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);

            var configuration = new MybatisConfiguration();
            configuration.setDatabaseId("sqlite");
            var sessionFactory = new MybatisSqlSessionFactoryBean();
            sessionFactory.setDataSource(source);
            sessionFactory.setConfiguration(configuration);
            sessionFactory.setMapperLocations(new ClassPathResource("mapper/BizTaskMapper.xml"));
            var session = new SqlSessionTemplate(sessionFactory.getObject());
            var target = new BizTaskManager() {
                @Override
                public List<String> findCancellingTaskIds() {
                    List<String> candidates = super.findCancellingTaskIds();
                    // Place a committed worker change after the real scan and before the per-task update.
                    afterScan.accept(candidates);
                    return candidates;
                }
            };
            setField(target, "bizTaskMapper", session.getMapper(BizTaskMapper.class));
            var interceptor = new TransactionInterceptor();
            interceptor.setTransactionManager(transactionManager);
            interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
            var proxy = new ProxyFactory(target);
            proxy.addAdvice(interceptor);
            manager = (BizTaskManager) proxy.getProxy();
        }

        private BusinessTaskCancellationReconciler reconciler() {
            return new BusinessTaskCancellationReconciler(manager);
        }

        private void task(String id, String updateTime) {
            db.update("""
                INSERT INTO tb_biz_task (task_id, task_type, task_name, task_mode, state, update_time, next_plan_time,
                  planned_count, success_count, missed_count, payload, payload_version, owner_type, owner_id, version)
                VALUES (?, 'FIXTURE', ?, 'RECURRING', 'CANCELLING', ?, '2026-02-01 00:00:00',
                  10, 2, 1, '', 1, 'USER', 'fixture-owner', 3)
                """, id, id, updateTime);
        }

        private void execution(String task, String id, String state, int planOffset, int version) {
            db.update("""
                INSERT INTO tb_biz_task_execution (execution_id, task_id, planned_at, state, next_attempt_time, version)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, task, "2026-01-01 00:00:0" + planOffset, state,
                state.equals("RUNNING") ? null : "2026-02-01 00:00:00", version);
        }

        private void complete(String task, String execution) {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "worker commit must precede reconciliation");
            tx.executeWithoutResult(status -> {
                assertEquals(1, db.update("""
                    UPDATE tb_biz_task_execution SET state = 'FAILED', version = version + 1, finished_at = CURRENT_TIMESTAMP
                    WHERE execution_id = ? AND state = 'RUNNING'
                    """, execution));
                assertEquals(1, db.update("""
                    UPDATE tb_biz_task SET failed_count = failed_count + 1, version = version + 1 WHERE task_id = ?
                    """, task));
            });
        }

        private Map<String, Object> taskRow(String id) {
            return db.queryForMap("SELECT * FROM tb_biz_task WHERE task_id = ?", id);
        }

        private Map<String, Object> executionRow(String id) {
            return db.queryForMap("SELECT * FROM tb_biz_task_execution WHERE execution_id = ?", id);
        }

        private void assertTerminalTask(String id, int cancelled, int version) {
            var task = taskRow(id);
            assertEquals("CANCELLED", task.get("state"));
            assertEquals(cancelled, task.get("cancelled_count"));
            assertEquals(version, task.get("version"));
            assertNull(task.get("next_plan_time"));
            assertNotNull(task.get("completed_time"));
            assertEquals(task.get("completed_time"), task.get("update_time"));
        }

        private void assertCancelledExecution(String id, int version) {
            var execution = executionRow(id);
            assertEquals("CANCELLED", execution.get("state"));
            assertEquals(version, execution.get("version"));
            assertNull(execution.get("next_attempt_time"));
            assertNotNull(execution.get("finished_at"));
            assertEquals(execution.get("finished_at"), execution.get("update_time"));
        }
    }
}
