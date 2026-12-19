package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskHandler;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

class BusinessTaskRuntimeMetricsTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-17T10:00:00Z"), ZoneId.systemDefault());
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final String PREFIX = "voglander.business.";
    private static final String TYPE = "IMAGE_COLLECTION";
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final BizTaskManager tasks = mock(BizTaskManager.class);
    private final BizTaskExecutionManager executions = mock(BizTaskExecutionManager.class);
    private final BizTaskCompletionManager completion = mock(BizTaskCompletionManager.class);
    private final RedisLockUtil lock = mock(RedisLockUtil.class);
    private final LongTaskHandler handler = mock(LongTaskHandler.class);
    private final BusinessTaskProperties settings = new BusinessTaskProperties();
    private final AbstractPlatformTransactionManager tx = new AbstractPlatformTransactionManager() {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object ignored, TransactionDefinition definition) {}
        @Override protected void doCommit(DefaultTransactionStatus status) {}
        @Override protected void doRollback(DefaultTransactionStatus status) {}
    };

    @AfterEach
    void close() {
        context.close();
        registry.close();
    }

    private BusinessTaskRuntime runtime(Executor executor) {
        when(lock.generateLockValue()).thenReturn("test-owner");
        when(lock.lock(anyString(), anyString(), anyInt())).thenReturn(true);
        when(handler.taskType()).thenReturn(TYPE);
        when(handler.payloadVersion()).thenReturn(1);
        when(handler.capabilities()).thenReturn(TaskCapabilities.none());
        var beans = context.getBeanFactory();
        beans.registerSingleton(TaskConstant.EXECUTOR_BEAN_NAME, executor);
        beans.registerSingleton("tasks", tasks);
        beans.registerSingleton("executions", executions);
        beans.registerSingleton("completion", completion);
        beans.registerSingleton("handlers", new LongTaskHandlerRegistry(List.of(handler)));
        beans.registerSingleton("lock", lock);
        beans.registerSingleton("transaction", tx);
        beans.registerSingleton("properties", settings);
        beans.registerSingleton("registry", registry);
        TestPropertyValues.of("voglander.task.runtime-enabled=true").applyTo(context);
        context.register(BusinessTaskRuntimeConfiguration.class, BusinessTaskMetrics.class);
        try (var clock = mockStatic(Clock.class, CALLS_REAL_METHODS)) {
            clock.when(Clock::systemDefaultZone).thenReturn(CLOCK);
            context.refresh();
        }
        return context.getBean(BusinessTaskRuntime.class);
    }

    @Test
    void queueReportsSaturationAndDrainsWithoutPolling() throws Exception {
        settings.setExecutorCoreSize(1);
        settings.setExecutorMaxSize(1);
        settings.setExecutorQueueCapacity(1);
        var pool = new BusinessTaskExecutorConfiguration().businessTaskExecutor(settings);
        pool.initialize();
        var release = new CountDownLatch(1);
        try {
            var runtime = runtime(pool);
            var running = new CountDownLatch(1);
            var drained = new CountDownLatch(1);
            pool.execute(() -> {
                running.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            var gauge = registry.get(PREFIX + "queue.depth").gauge();
            assertEquals(0, gauge.value());
            var queued = execution("queued");
            var rejected = execution("rejected");
            when(executions.findRunnable(NOW, 100)).thenReturn(List.of(queued, rejected));
            when(executions.getForClaim("queued")).thenAnswer(i -> { drained.countDown(); return null; });
            runtime.tick();
            assertEquals(1, gauge.value());
            release.countDown();
            assertTrue(drained.await(5, TimeUnit.SECONDS));
            assertEquals(0, gauge.value());
            verify(executions, never()).getForClaim("rejected");
        } finally {
            release.countDown();
            pool.shutdown();
        }
    }

    @Test
    void lagCountsOnlyNewCommittedPointsIncludingMissed() {
        var runtime = runtime(Runnable::run);
        var scheduled = task();
        scheduled.setState("SCHEDULED");
        scheduled.setTaskMode("FIXED_RATE");
        scheduled.setNextPlanTime(NOW.minusSeconds(65));
        scheduled.setScheduleEndTime(NOW);
        scheduled.setIntervalSeconds(60L);
        scheduled.setScheduleVersion(1);
        scheduled.setVersion(0);
        scheduled.setPlannedCount(2);
        when(tasks.findDueTasks(NOW, 100)).thenReturn(List.of(scheduled));
        when(tasks.getForScheduling("task")).thenAnswer(i -> {
            var copy = new BizTaskDTO();
            org.springframework.beans.BeanUtils.copyProperties(scheduled, copy);
            return copy;
        });
        when(executions.insertIfAbsent(any())).thenReturn(true, true, true, true, false, false);
        when(executions.markMissed(any())).thenReturn(true);
        when(tasks.advanceScheduleCursor(eq("task"), eq(0), eq(NOW.minusSeconds(5)), eq("RUNNING"), eq(NOW), eq(true)))
            .thenReturn(true);
        when(tasks.advanceScheduleCursor("task", 1, null, "RUNNING", NOW)).thenReturn(false, true);
        runtime.tick();
        assertNull(registry.find(PREFIX + "scheduler.lag").timer());
        runtime.tick();
        runtime.tick();
        var lag = registry.get(PREFIX + "scheduler.lag").tag("task_type", TYPE).timer();
        assertEquals(2, lag.count());
        assertEquals(70, lag.totalTime(TimeUnit.SECONDS));
        verify(executions, times(2)).markMissed(any());
    }

    @Test
    void retryCountsCommittedAttemptAndSkipsLostClaimsAndRollbacks() throws Exception {
        var runtime = runnableWorker();
        when(handler.execute(any(), any())).thenThrow(new IllegalArgumentException("sample"));
        when(handler.classify(any(), any())).thenReturn(RetryDecision.retryable("TIMEOUT", "transient"));
        when(executions.markRetryWait(any())).thenReturn(false, true);
        runtime.tick();
        assertTrue(registry.getMeters().isEmpty());
        new TransactionTemplate(tx).executeWithoutResult(status -> {
            runtime.tick();
            assertTrue(registry.getMeters().isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(registry.getMeters().isEmpty());
        runtime.tick();
        assertEquals(1, registry.get(PREFIX + "retry.count").tags("task_type", TYPE, "result", "RETRY_WAIT")
            .counter().count());
        assertEquals(1, durations());
        doReturn(null).when(executions).claim(any());
        runtime.tick();
        assertEquals(1, durations());
    }

    @Test
    void durationTracksSuccessfulAndFailedAttemptsButNeverFailedCompletion() throws Exception {
        var runtime = runnableWorker();
        when(handler.execute(any(), any())).thenReturn(TaskExecutionResult.success(null, null))
            .thenThrow(new IllegalArgumentException());
        runtime.tick();
        assertEquals(1, durations());
        runtime.tick();
        verify(completion).completeFailure(any(), any(), any(), any());
        assertEquals(2, durations());
        when(completion.completeFailure(any(), any(), any(), any())).thenThrow(new IllegalStateException());
        assertThrows(IllegalStateException.class, runtime::tick);
        assertEquals(2, durations());
    }

    @Test
    void exporterExceptionsDoNotTriggerHandlerCompensationOrPreventRecovery() throws Exception {
        registry.config().meterFilter(new MeterFilter() {
            @Override public Meter.Id map(Meter.Id id) { throw new IllegalStateException("unavailable"); }
        });
        var runtime = runnableWorker();
        var compensation = mock(io.github.lunasaw.voglander.client.domain.task.TaskCompensation.class);
        when(handler.execute(any(), any())).thenReturn(new TaskExecutionResult(null, null, null, compensation));
        runtime.tick();
        verify(completion).completeSuccess(any(), any(), any(), any());
        verifyNoInteractions(compensation);
        var metrics = context.getBean(BusinessTaskMetrics.class);
        assertDoesNotThrow(() -> metrics.recordQueueDepth(3));
        assertDoesNotThrow(() -> metrics.recordTask(TYPE, "RUNNING"));
        assertDoesNotThrow(() -> metrics.recordLeaseRecovery(TYPE, "FAILED"));
    }

    @Test
    void runtimeReportsOnlyCommittedLeaseRecoveriesWithoutCreatingRetryCounters() {
        var runtime = runtime(Runnable::run);
        var expired = execution("lost");
        expired.setRecoveryTaskType("IPTV_SYNC");
        expired.setState("RUNNING");
        expired.setClaimToken("old-claim");
        expired.setAttemptCount(1);
        expired.setMaxAttempts(2);
        expired.setLeaseUntil(NOW.minusSeconds(1));
        when(executions.findExpiredLeases(NOW, 100)).thenReturn(List.of(expired));
        when(executions.recoverExpiredLease(any())).thenReturn(true, true, false);
        new TransactionTemplate(tx).executeWithoutResult(status -> {
            runtime.tick();
            assertTrue(registry.getMeters().isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(registry.getMeters().isEmpty());
        runtime.tick();
        runtime.tick();
        assertEquals(1, registry.get(PREFIX + "lease.recovery").tags("task_type", "IPTV_SYNC", "result", "RETRY_WAIT")
            .counter().count());
        assertNull(registry.find(PREFIX + "retry.count").counter());
    }

    private long durations() {
        return registry.get(PREFIX + "execution.duration").tag("task_type", TYPE).timer().count();
    }

    private BusinessTaskRuntime runnableWorker() {
        var runtime = runtime(Runnable::run);
        var pending = execution("step");
        when(executions.findRunnable(NOW, 100)).thenReturn(List.of(pending));
        when(executions.getForClaim("step")).thenReturn(pending);
        when(executions.claim(any())).thenAnswer(i -> {
            var claimed = execution("step");
            claimed.setClaimToken(((BizTaskExecutionDTO)i.getArgument(0)).getClaimToken());
            claimed.setAttemptCount(1);
            claimed.setMaxAttempts(2);
            claimed.setState("RUNNING");
            return claimed;
        });
        when(tasks.getForExecution("task")).thenReturn(task());
        return runtime;
    }

    private static BizTaskDTO task() {
        var row = new BizTaskDTO();
        row.setTaskId("task");
        row.setTaskType(TYPE);
        row.setPayloadVersion(1);
        row.setPayload(new com.alibaba.fastjson2.JSONObject().toJSONString());
        return row;
    }

    private static BizTaskExecutionDTO execution(String id) {
        var row = new BizTaskExecutionDTO();
        row.setExecutionId(id);
        row.setTaskId("task");
        row.setState("PENDING");
        row.setVersion(1);
        return row;
    }
}
