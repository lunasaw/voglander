package io.github.lunasaw.voglander.service.task;

import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.stream.Collectors;

import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.enums.task.BusinessTaskTypeEnum;
import io.github.lunasaw.voglander.common.enums.task.TaskExecutionStateEnum;
import io.github.lunasaw.voglander.common.enums.task.TaskStateEnum;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;

/** Bounded-cardinality observations. Publishing a measurement must never affect the task. */
@Component
@Slf4j
public class BusinessTaskMetrics {
    private static final Set<String> TASK_TYPES = names(BusinessTaskTypeEnum.values());
    private static final Set<String> TASK_STATES = names(TaskStateEnum.values());
    private static final Set<String> EXECUTION_STATES = names(TaskExecutionStateEnum.values());
    private static final Set<String> RESULTS = Set.of("RETRY_WAIT", "FAILED", "TIMEOUT");
    private static final Set<String> FORBIDDEN_TAG_KEYS = Set.of(
        "taskId", "userId", "subjectId", "message", "path", "secret",
        "task_id", "user_id", "subject_id");

    private final MeterRegistry meterRegistry;
    private final AtomicInteger reportedDepth = new AtomicInteger();
    private volatile IntSupplier queueSize = reportedDepth::get;
    private boolean registered;

    public BusinessTaskMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void recordTask(String taskType, String state) {
        count("voglander.business.task.count", taskType, "state", tag(state, TASK_STATES));
    }

    public void recordExecution(String taskType, String state) {
        count("voglander.business.execution.count", taskType, "state", tag(state, EXECUTION_STATES));
    }

    public void recordExecutionDuration(String taskType, Duration duration) {
        time("voglander.business.execution.duration", taskType, duration);
    }

    public void recordSchedulerLag(String taskType, Duration lag) {
        time("voglander.business.scheduler.lag", taskType, lag);
    }

    public void recordQueueDepth(int depth) {
        reportedDepth.set(Math.max(0, depth));
        registerQueue();
    }

    // Read on scrape so a dequeue by a worker is visible even between scheduler ticks.
    void bindQueue(Executor executor) {
        if (executor instanceof ThreadPoolTaskExecutor spring) {
            queueSize = spring::getQueueSize;
        } else if (executor instanceof ThreadPoolExecutor pool) {
            queueSize = () -> pool.getQueue().size();
        } else {
            return;
        }
        registerQueue();
    }

    private synchronized void registerQueue() {
        if (!registered) {
            observe(() -> {
                Gauge.builder("voglander.business.queue.depth", this, BusinessTaskMetrics::depth)
                    .register(meterRegistry);
                registered = true;
            });
        }
    }

    private double depth() {
        try {
            return queueSize.getAsInt();
        } catch (RuntimeException unavailable) {
            return Double.NaN;
        }
    }

    public void recordRetry(String taskType, String result) {
        count("voglander.business.retry.count", taskType, "result", tag(result, RESULTS));
    }

    public void recordLeaseRecovery(String taskType, String result) {
        count("voglander.business.lease.recovery", taskType, "result", tag(result, RESULTS));
    }

    public void recordProgressWrite(String taskType, boolean throttled) {
        count("voglander.business.progress.write", taskType, "result", throttled ? "THROTTLED" : "PERSISTED");
    }

    public static Set<String> forbiddenTagKeys() {
        return FORBIDDEN_TAG_KEYS;
    }

    // Only new observations made at write boundaries use this. SSE listeners are already post-commit.
    void afterCommit(Runnable observation) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            observe(() -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { observe(observation); }
            }));
        } else if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            observe(observation);
        }
    }

    private void count(String name, String type, String key, String value) {
        observe(() -> meterRegistry.counter(name, "task_type", taskTypeTag(type), key, value).increment());
    }

    private void time(String name, String type, Duration duration) {
        if (duration != null && !duration.isNegative()) {
            observe(() -> Timer.builder(name).tag("task_type", taskTypeTag(type))
                .register(meterRegistry).record(duration));
        }
    }

    private static void observe(Runnable observation) {
        try {
            observation.run();
        } catch (RuntimeException unavailable) {
            log.warn("Business task metric unavailable: {}", unavailable.getClass().getSimpleName());
        }
    }

    private static Set<String> names(Enum<?>[] codes) {
        return Arrays.stream(codes).map(Enum::name).collect(Collectors.toUnmodifiableSet());
    }

    private static String taskTypeTag(String value) {
        if (TaskConstant.isDomainOnly(value)) return value.strip().toUpperCase(Locale.ROOT);
        return tag(value, TASK_TYPES);
    }

    private static String tag(String value, Set<String> allowed) {
        String normalized = value == null ? "" : value.strip().toUpperCase(Locale.ROOT);
        return allowed.contains(normalized) ? normalized : "unknown";
    }
}
