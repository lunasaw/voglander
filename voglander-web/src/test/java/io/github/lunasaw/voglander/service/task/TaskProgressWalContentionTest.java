package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.sqlite.BusyHandler;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.InnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.assembler.BizTaskAssembler;
import io.github.lunasaw.voglander.manager.assembler.BizTaskEventAssembler;
import io.github.lunasaw.voglander.manager.assembler.BizTaskExecutionAssembler;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskProgressDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskEventManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.service.impl.BizTaskExecutionServiceImpl;
import io.github.lunasaw.voglander.manager.service.impl.BizTaskServiceImpl;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.mapper.BizTaskEventMapper;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.repository.mapper.BizTaskMapper;

class TaskProgressWalContentionTest {
    private static final Clock CLOCK = Clock.systemDefaultZone();

    @TempDir
    Path directory;

    private final MybatisPlusInterceptor plugins = new MybatisPlusInterceptor();
    private final BizTaskManager tasks = new BizTaskManager();
    private final DataSourceTransactionManager transactions = new DataSourceTransactionManager();
    private DriverManagerDataSource source;
    private JdbcTemplate db;
    private BizTaskExecutionMapper executionMapper;
    private BizTaskExecutionManager executions;
    private BizTaskCompletionManager completion;

    @BeforeEach
    void setUp() throws Exception {
        source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("progress.db") + "?busy_timeout=500");
        transactions.setDataSource(source);
        db = new JdbcTemplate(source);
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        assertEquals("wal", db.queryForObject("PRAGMA journal_mode=WAL", String.class));
        db.execute("CREATE TABLE unrelated_writes (id INTEGER PRIMARY KEY)");
        long now = CLOCK.millis();
        db.update("""
            INSERT INTO tb_biz_task (task_id, task_type, task_name, task_mode, state, planned_count,
                payload, payload_version, owner_type, owner_id, create_time, update_time)
            VALUES ('task','VISION_PIPELINE','frames','ONCE','RUNNING',1,'{}',1,'USER','7',?,?)
            """, now, now);
        db.update("""
            INSERT INTO tb_biz_task_execution (execution_id, task_id, state, planned_at, create_time, update_time)
            VALUES ('run','task','PENDING',?,?,?)
            """, now, now, now);

        var config = new MybatisConfiguration();
        config.setDatabaseId("sqlite");
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(config);
        factory.setPlugins(plugins);
        factory.setMapperLocations(new ClassPathResource("mapper/BizTaskMapper.xml"),
            new ClassPathResource("mapper/BizTaskExecutionMapper.xml"),
            new ClassPathResource("mapper/BizTaskEventMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        var taskMapper = session.getMapper(BizTaskMapper.class);
        executionMapper = session.getMapper(BizTaskExecutionMapper.class);
        var taskStore = new BizTaskServiceImpl();
        var executionStore = new BizTaskExecutionServiceImpl();
        setField(taskStore, "baseMapper", taskMapper);
        setField(executionStore, "baseMapper", executionMapper);
        setField(tasks, "bizTaskService", taskStore);
        setField(tasks, "bizTaskAssembler", new BizTaskAssembler());
        var events = new BizTaskEventManager();
        setField(events, "bizTaskEventMapper", session.getMapper(BizTaskEventMapper.class));
        setField(events, "bizTaskEventAssembler", new BizTaskEventAssembler());
        var executionTarget = new BizTaskExecutionManager();
        var completionTarget = new BizTaskCompletionManager();
        for (var target : List.of(executionTarget, completionTarget)) {
            setField(target, "bizTaskMapper", taskMapper);
            setField(target, "bizTaskExecutionMapper", executionMapper);
            setField(target, "bizTaskService", taskStore);
            setField(target, "bizTaskExecutionService", executionStore);
        }
        setField(executionTarget, "bizTaskExecutionAssembler", new BizTaskExecutionAssembler());
        setField(completionTarget, "bizTaskAssembler", new BizTaskAssembler());
        setField(completionTarget, "bizTaskEventManager", events);
        executions = (BizTaskExecutionManager) transactional(executionTarget);
        completion = (BizTaskCompletionManager) transactional(completionTarget);
    }

    @Test
    void unrelatedCommitDuringSecondFrameMustNotFailOrReplayTheHandler() throws Exception {
        var lock = mock(RedisLockUtil.class);
        when(lock.generateLockValue()).thenReturn("lock");
        when(lock.lock(TaskConstant.EXECUTION_LOCK_PREFIX + "run", "lock", 5)).thenReturn(true);
        var handler = mock(LongTaskHandler.class);
        when(handler.taskType()).thenReturn("VISION_PIPELINE");
        when(handler.payloadVersion()).thenReturn(1);
        when(handler.capabilities()).thenReturn(new TaskCapabilities(false, false, false, true, false));
        var failures = new ArrayList<Throwable>();
        when(handler.classify(any(), any())).thenAnswer(invocation -> {
            failures.add(invocation.getArgument(0));
            return null;
        });
        when(handler.execute(any(), any())).thenAnswer(invocation -> {
            LongTaskContext context = invocation.getArgument(0);
            context.reportProgress(1, 2, "frames");
            commitBeforeNextWrite();
            context.reportProgress(2, 2, "frames");
            // Terminal completion can fill in progress. Verify both committed rows before it runs.
            assertProgress(2);
            return TaskExecutionResult.success(null, null);
        });
        var worker = new BizTaskWorker(executions, tasks, new LongTaskHandlerRegistry(List.of(handler)),
            completion, lock, new TransactionTemplate(transactions), CLOCK, "node", 90, 5, () -> "active");

        worker.execute("run");

        verify(handler).execute(any(), any());
        assertEquals(1, db.queryForObject("SELECT count(*) FROM unrelated_writes", Integer.class));
        assertEquals(2, db.queryForObject("SELECT progress_current FROM tb_biz_task_execution", Integer.class));
        assertEquals("SUCCEEDED", db.queryForObject("SELECT state FROM tb_biz_task_execution", String.class),
            () -> "An unrelated WAL commit must not invalidate the active claim. Handler failures " + failures);
        assertEquals("COMPLETED", db.queryForObject("SELECT state FROM tb_biz_task", String.class));
        assertEquals(List.of("SUCCEEDED"), db.queryForList("SELECT event_type FROM tb_biz_task_event", String.class));
        assertEquals(List.of(), failures);
    }

    @Test
    void replacedClaimStillRejectsProgressAndLeavesBothRowsUnchanged() {
        db.update("UPDATE tb_biz_task_execution SET state='RUNNING', claim_token='replacement', attempt_count=2");
        var reporter = new ThrottledTaskProgressReporter(executions, 500, 0, 0, null, LocalDateTime.now(CLOCK));
        var stale = new ClaimedTaskContext("task", "run", "previous", 1, 0, 0, 0, CLOCK, reporter,
            () -> true, () -> false);

        var error = assertThrows(ServiceException.class, () -> stale.reportProgress(1, 2, "frames"));

        assertEquals(ServiceExceptionEnum.TASK_CLAIM_CONFLICT.getCode(), error.getCode());
        assertEquals("replacement", db.queryForObject("SELECT claim_token FROM tb_biz_task_execution", String.class));
        assertProgress(0);
    }

    @Test
    void progressStillCommitsWhenTheWriteLockClearsWithinTheLease() throws Exception {
        var now = LocalDateTime.now(CLOCK);
        var until = now.plusMinutes(1);
        seedRunningClaim(until);

        assertTrue(underWriteLock(until, false, () -> reportProgress(now)));
        assertProgress(2);
        assertEquals("active", db.queryForObject("SELECT claim_token FROM tb_biz_task_execution", String.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"updateProgress", "markRetryWait", "markTerminal", "completeSuccess"})
    void leaseExpiringWhileWaitingForTheWriterLeavesRecoveryFactsIntact(String operation) throws Exception {
        var now = LocalDateTime.now(CLOCK);
        var until = now.plusNanos(600_000_000);
        seedRunningClaim(until);
        var execution = db.queryForMap("SELECT * FROM tb_biz_task_execution");
        var task = db.queryForMap("SELECT * FROM tb_biz_task");

        boolean accepted = underWriteLock(until, true, () -> switch (operation) {
            case "updateProgress" -> reportProgress(now);
            case "markRetryWait" -> executionMapper.markRetryWait("run", "active", now.plusMinutes(1),
                "RETRY", "late", now) == 1;
            case "markTerminal" -> executionMapper.markTerminal("run", "active", "FAILED", now,
                null, null, null, "FAILED", "late", false, now) == 1;
            case "completeSuccess" -> executionMapper.completeSuccess("run", "active", now,
                2, 2, "frames", 2, null, null, null, now) == 1;
            default -> throw new AssertionError(operation);
        });

        assertAll(operation,
            () -> assertFalse(accepted, "The lease expired before SQLite granted write access"),
            () -> assertEquals(execution, db.queryForMap("SELECT * FROM tb_biz_task_execution")),
            () -> assertEquals(task, db.queryForMap("SELECT * FROM tb_biz_task")),
            () -> assertEquals(0, db.queryForObject("SELECT count(*) FROM tb_biz_task_event", Integer.class)));
    }

    private void seedRunningClaim(LocalDateTime until) {
        assertEquals(1, db.update("""
            UPDATE tb_biz_task_execution SET state='RUNNING', claim_token='active', worker_node='node',
                attempt_count=1, max_attempts=3, version=7, lease_until=? WHERE execution_id='run'
            """, until.toString()));
    }

    private boolean reportProgress(LocalDateTime now) {
        var progress = new BizTaskProgressDTO();
        progress.setTaskId("task");
        progress.setExecutionId("run");
        progress.setClaimToken("active");
        progress.setCurrent(2L);
        progress.setTotal(2L);
        progress.setRevision(2L);
        progress.setMessage("frames");
        progress.setReportedAt(now);
        return executions.updateProgress(progress);
    }

    private boolean underWriteLock(LocalDateTime until, boolean expire, BooleanSupplier write) throws SQLException {
        try (var holder = source.getConnection(); var sql = holder.createStatement()) {
            holder.setAutoCommit(false);
            assertEquals(1, sql.executeUpdate("INSERT INTO unrelated_writes DEFAULT VALUES"));
            // SQLite invokes this only after the bound statement has actually hit the other writer.
            // Release that independent connection here so no thread scheduling race decides the test.
            var busy = new BusyHandler() {
                LocalDateTime blockedAt;
                LocalDateTime releasedAt;

                @Override
                protected int callback(int count) throws SQLException {
                    if (blockedAt != null) return 0;
                    blockedAt = LocalDateTime.now(CLOCK);
                    if (expire) {
                        try {
                            Thread.sleep(Math.max(0, Duration.between(blockedAt, until).toMillis() + 25));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new SQLException(interrupted);
                        }
                    }
                    releasedAt = LocalDateTime.now(CLOCK);
                    holder.commit();
                    return 1;
                }
            };
            plugins.addInnerInterceptor(new InnerInterceptor() {
                @Override
                public void beforeUpdate(Executor executor, MappedStatement statement, Object parameter) throws SQLException {
                    if (busy.blockedAt == null) {
                        BusyHandler.setHandler(executor.getTransaction().getConnection(), busy);
                    }
                }
            });
            boolean accepted = write.getAsBoolean();
            assertNotNull(busy.blockedAt, "The write must encounter the unrelated SQLite writer");
            assertTrue(busy.blockedAt.isBefore(until), "The claim must be live when waiting starts");
            assertEquals(expire, busy.releasedAt.isAfter(until), "Lease status at lock release");
            assertEquals(1, db.queryForObject("SELECT count(*) FROM unrelated_writes", Integer.class));
            return accepted;
        }
    }

    private void commitBeforeNextWrite() {
        plugins.addInnerInterceptor(new InnerInterceptor() {
            private boolean committed;

            @Override
            public void beforeUpdate(Executor executor, MappedStatement statement, Object parameter) throws SQLException {
                if (committed) return;
                assertFalse(executor.getTransaction().getConnection().getAutoCommit());
                // A direct second connection commits while the worker transaction is open. Only an
                // existing read snapshot goes stale. Do not introduce a read or depend on a Mapper signature.
                try (var writer = source.getConnection(); var sql = writer.createStatement()) {
                    assertEquals(1, sql.executeUpdate("INSERT INTO unrelated_writes DEFAULT VALUES"));
                    committed = true;
                }
            }
        });
    }

    private void assertProgress(int expected) {
        for (String table : List.of("tb_biz_task_execution", "tb_biz_task")) {
            var row = db.queryForMap("SELECT progress_current, progress_total, progress_revision FROM " + table);
            assertEquals(expected, row.get("progress_current"), table);
            assertEquals(expected, row.get("progress_total"), table);
            assertEquals(expected, row.get("progress_revision"), table);
        }
    }

    private Object transactional(Object target) {
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(transactions);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(advice);
        return proxy.getProxy();
    }
}
