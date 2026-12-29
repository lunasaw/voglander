package io.github.lunasaw.voglander.manager.spring;

import io.github.lunasaw.voglander.common.monitoring.MonitoringMetric;
import io.github.lunasaw.voglander.manager.manager.AlarmManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.monitoring.MonitoringMetricService;
import io.github.lunasaw.voglander.manager.monitoring.MonitoringSnapshotManager;
import io.github.lunasaw.voglander.manager.service.AlarmService;
import io.github.lunasaw.voglander.manager.service.DeviceChannelService;
import io.github.lunasaw.voglander.manager.service.DeviceService;
import io.github.lunasaw.voglander.manager.service.MediaNodeService;
import io.github.lunasaw.voglander.manager.service.MediaSessionService;
import io.github.lunasaw.voglander.manager.service.MonitoringMetricSnapshotService;
import io.github.lunasaw.voglander.repository.monitoring.MonitoringEventStore;
import io.github.lunasaw.voglander.service.monitoring.MonitoringServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.FixedDelayTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.Task;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MonitoringSchedulingTest {
    @EnableScheduling
    @EnableTransactionManagement(proxyTargetClass = true)
    static class SchedulingConfig {}

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final MonitoringMetricSnapshotService metrics = mock(MonitoringMetricSnapshotService.class);
    private final MonitoringSnapshotManager snapshots = mock(MonitoringSnapshotManager.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    @AfterEach
    void close() {
        context.close();
    }

    @Test
    void registersOnlyOneTriggerPerOperationOnTheMaintenanceScheduler() {
        var tasks = start(Map.of());
        assertEquals(5, tasks.size(), "Four monitoring triggers plus the existing task sweep");
        assertEquals(5, Arrays.stream(SpringDynamicTask.class.getDeclaredMethods())
            .filter(method -> method.isAnnotationPresent(Scheduled.class)).count());
        fixedDelay(tasks, MonitoringMetric.SAMPLE_PERIOD_MS, 0);
        fixedDelay(tasks, 15_000, 5_000);
        fixedDelay(tasks, 3_600_000, 3_600_000);
        cron(tasks, "0 0 * * * *");
        cron(tasks, "0 0/5 * * * ?");
    }

    @Test
    void configuredTriggersInvokeEachHandlerOnceAndSampleThroughTransactionProxies() {
        var tasks = start(Map.of(
            "voglander.monitoring.sampling-interval-ms", "23000",
            "voglander.monitoring.sampling-initial-delay-ms", "7000",
            "voglander.monitoring.cleanup-interval-ms", "90000",
            "voglander.monitoring.cleanup-initial-delay-ms", "11000"));
        verifyNoInteractions(metrics, snapshots, transactions);

        when(metrics.save(any())).thenReturn(true);
        fixedDelay(tasks, MonitoringMetric.SAMPLE_PERIOD_MS, 0).run();
        verify(metrics, times(8)).save(any());
        verify(transactions).commit(any());
        verifyNoInteractions(snapshots);

        fixedDelay(tasks, 23_000, 7_000).run();
        verify(snapshots, times(8)).insert(any());
        verify(snapshots).countEvents(anyLong(), anyLong());
        verify(transactions, times(2)).commit(any());

        cron(tasks, "0 0 * * * *").run();
        verify(metrics).remove(any());
        fixedDelay(tasks, 90_000, 11_000).run();
        verify(snapshots).deleteBefore(anyLong());
        verify(transactions, times(2)).getTransaction(any());
        verifyNoMoreInteractions(metrics, snapshots, transactions);
    }

    @Test
    void failedMetricWriteRollsBackAndReleasesTheSamplerForTheNextTrigger() {
        var sample = fixedDelay(start(Map.of()), MonitoringMetric.SAMPLE_PERIOD_MS, 0);
        var failure = new IllegalStateException("write failed");
        when(metrics.save(any())).thenThrow(failure).thenReturn(true);
        assertSame(failure, assertThrows(IllegalStateException.class, sample::run));
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());

        sample.run();
        verify(metrics, times(9)).save(any());
        verify(transactions).commit(any());
    }

    @Test
    void secondSnapshotWriteFailureRollsBackAndTheNextScheduledBatchCommits() throws InterruptedException {
        var sample = fixedDelay(start(Map.of()), 15_000, 5_000);
        doNothing().doThrow(new IllegalStateException("second snapshot write failed")).doNothing()
            .when(snapshots).insert(any());

        // Exercise Spring's recurring-task error handling with only two ticks and no wall-clock sleeps.
        var ticks = new CountDownLatch(2);
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setAwaitTerminationSeconds(5);
        scheduler.initialize();
        try {
            scheduler.scheduleWithFixedDelay(() -> {
                if (ticks.getCount() == 0) return;
                try {
                    sample.run();
                } finally {
                    ticks.countDown();
                }
            }, Duration.ofMillis(10));
            assertTrue(ticks.await(5, TimeUnit.SECONDS), "The recurring sampler stopped after a failed write");
        } finally {
            scheduler.shutdown();
        }

        var order = inOrder(transactions, snapshots);
        order.verify(snapshots, times(2)).insert(any());
        order.verify(transactions).rollback(any());
        order.verify(snapshots, times(8)).insert(any());
        order.verify(transactions).commit(any());
    }

    private List<Task> start(Map<String, Object> properties) {
        var sources = context.getEnvironment().getPropertySources();
        sources.remove("systemProperties");
        sources.remove("systemEnvironment");
        sources.addFirst(new MapPropertySource("monitoring", properties));
        // Spring resolves and registers the real triggers. Only the test fires them.
        var scheduler = mock(TaskScheduler.class);
        when(scheduler.getClock()).thenReturn(Clock.systemUTC());
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        context.registerBean(TaskScheduler.class, () -> scheduler);
        context.registerBean(PlatformTransactionManager.class, () -> transactions);
        context.registerBean(MonitoringMetricSnapshotService.class, () -> metrics);
        context.registerBean(MonitoringSnapshotManager.class, () -> snapshots);
        for (var type : List.of(DeviceService.class, DeviceChannelService.class, MediaSessionService.class,
                MediaNodeService.class, AlarmService.class, MonitoringEventStore.class, DeviceManager.class,
                DeviceChannelManager.class, MediaSessionManager.class, MediaNodeManager.class, AlarmManager.class)) {
            context.getBeanFactory().registerSingleton(type.getName(), mock(type));
        }
        context.register(SchedulingConfig.class, SpringDynamicTask.class, MonitoringMetricService.class, MonitoringServiceImpl.class);
        context.refresh();
        return context.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks().stream()
            .map(ScheduledTask::getTask).toList();
    }

    private static Runnable fixedDelay(List<Task> tasks, long interval, long initialDelay) {
        var matches = tasks.stream().filter(task -> task instanceof FixedDelayTask delay
            && delay.getIntervalDuration().equals(Duration.ofMillis(interval))
            && delay.getInitialDelayDuration().equals(Duration.ofMillis(initialDelay))).toList();
        assertEquals(1, matches.size(), "fixed delay " + interval + " with initial delay " + initialDelay);
        return matches.get(0).getRunnable();
    }

    private static Runnable cron(List<Task> tasks, String expression) {
        var matches = tasks.stream().filter(task -> task instanceof CronTask cron
            && expression.equals(cron.getExpression())).toList();
        assertEquals(1, matches.size(), expression);
        return matches.get(0).getRunnable();
    }
}
