package io.github.lunasaw.voglander.manager.thread;

import io.github.lunasaw.voglander.common.util.Threads;
import org.apache.commons.lang3.concurrent.BasicThreadFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Future;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 线程池配置
 *
 * @author ruoyi
 **/
@lombok.extern.slf4j.Slf4j
@Configuration
@EnableAsync
public class ThreadPoolConfig
{
    private final LongAdder rejectedSipTasks = new LongAdder();

    public long rejectedSipTaskCount() {
        return rejectedSipTasks.sum();
    }

    // 核心线程池大小
    private final int corePoolSize     = 50;

    // 最大可创建的线程数
    private final int maxPoolSize      = 200;

    // 队列最大长度
    private final int queueCapacity    = 1000;

    // 线程池维护线程所允许的空闲时间
    private final int keepAliveSeconds = 300;

    @Bean(name = "threadPoolTaskExecutor")
    public ThreadPoolTaskExecutor threadPoolTaskExecutor()
    {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setMaxPoolSize(maxPoolSize);
        executor.setCorePoolSize(corePoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setKeepAliveSeconds(keepAliveSeconds);
        // 线程池对拒绝任务(无线程可用)的处理策略
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        return executor;
    }

    /**
     * SIP 网关事件 Ingress 执行器（Phase 4）。
     * <p>
     * 供 {@code VoglanderBusinessNotifier#notify} 使用，仅做轻量翻译 + 分片路由，
     * 立即归还 SIP 线程。共享队列饱和、停机后拒绝及停机时未启动的任务均计数，禁止回退到监听线程执行。
     * </p>
     */
    @Bean(name = "sipNotifierExecutor")
    public ThreadPoolTaskExecutor sipNotifierExecutor()
    {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
            @Override
            protected void cancelRemainingTask(Runnable task) {
                super.cancelRemainingTask(task);
                reportSipRejection("cancelled_on_shutdown");
            }
        };
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(10000);
        executor.setKeepAliveSeconds(300);
        executor.setThreadNamePrefix("sip-ingress-");
        // Never block or run business work on the SIP listener. Shared executor tasks have no trusted payload here.
        executor.setRejectedExecutionHandler((task, pool) -> {
            if (task instanceof Future<?> future) {
                future.cancel(false);
            }
            reportSipRejection(pool.isShutdown() ? "shutdown" : "saturated");
        });
        return executor;
    }

    private void reportSipRejection(String reason) {
        rejectedSipTasks.increment();
        log.warn("device_event_delivery protocol=SIP stage=async outcome={} count={}", reason, rejectedSipTasks.sum());
    }

    /**
     * 执行周期性或定时任务
     */
    @Bean(name = "scheduledExecutorService")
    protected ScheduledExecutorService scheduledExecutorService()
    {
        return new ScheduledThreadPoolExecutor(corePoolSize,
                new BasicThreadFactory.Builder().namingPattern("schedule-pool-%d").daemon(true).build(),
                new ThreadPoolExecutor.CallerRunsPolicy())
        {
            @Override
            protected void afterExecute(Runnable r, Throwable t)
            {
                super.afterExecute(r, t);
                Threads.printException(r, t);
            }
        };
    }
}
