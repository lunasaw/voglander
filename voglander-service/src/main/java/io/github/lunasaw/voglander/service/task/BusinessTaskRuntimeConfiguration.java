package io.github.lunasaw.voglander.service.task;

import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.Executor;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.TaskTerminalStateEvaluator;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "voglander.task", name = "runtime-enabled", havingValue = "true")
class BusinessTaskRuntimeConfiguration {
    @Bean
    // Only explicit false disables a requested runtime. Missing dependencies must still fail startup.
    @ConditionalOnProperty(prefix = "voglander.task", name = "enabled", matchIfMissing = true)
    BusinessTaskRuntime businessTaskRuntime(BizTaskManager tasks, BizTaskExecutionManager executions,
        BizTaskCompletionManager completion, LongTaskHandlerRegistry handlers, RedisLockUtil lock,
        PlatformTransactionManager transaction, @Qualifier(TaskConstant.EXECUTOR_BEAN_NAME) Executor executor,
        BusinessTaskProperties props, BusinessTaskMetrics metrics) {
        metrics.bindQueue(executor);
        Clock clock = Clock.systemDefaultZone();
        var materializer = new TaskScheduleMaterializer(
            new TaskSchedulePlanner(clock, TaskConstant.DEFAULT_ALLOWED_DELAY_SECONDS),
            executions, tasks, clock, 2, TaskConstant.DEFAULT_CATCHUP_BATCH,
            TaskScheduleMaterializer.randomExecutionIdSupplier(), new TaskTerminalStateEvaluator(), metrics);
        var tx = new TransactionTemplate(transaction);
        var scheduler = new BizTaskScheduler(tasks, lock, tx, materializer, clock, TaskConstant.DEFAULT_SCAN_BATCH, 10);
        var worker = new BizTaskWorker(executions, tasks, handlers, completion, lock, tx, clock, UUID.randomUUID().toString(),
            TaskConstant.DEFAULT_LEASE_SECONDS, 10, props.getProgressMinIntervalMs(),
            TaskConstant.DEFAULT_RETRY_INITIAL_DELAY_SECONDS, TaskConstant.DEFAULT_RETRY_MAX_DELAY_SECONDS,
            () -> UUID.randomUUID().toString(), metrics);
        var dispatcher = new BizTaskDispatcher(executions, executor, worker, clock, TaskConstant.DEFAULT_SCAN_BATCH);
        var recovery = new BizTaskLeaseRecovery(executions, clock, TaskConstant.DEFAULT_SCAN_BATCH,
            TaskConstant.DEFAULT_RETRY_INITIAL_DELAY_SECONDS, TaskConstant.DEFAULT_RETRY_MAX_DELAY_SECONDS, metrics);
        return new BusinessTaskRuntime(recovery::recoverExpiredLeases, new BusinessTaskCancellationReconciler(tasks),
            scheduler::scanDueTasks, dispatcher::dispatchRunnableExecutions);
    }
}
