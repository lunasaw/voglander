package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventOutboxManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventOutboxManager.Candidate;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventOutboxManager.Claim;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/** The application scheduler only triggers a scan. No frame or scheduler thread waits on the sink. */
@Slf4j
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.MAINTENANCE)
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionPipelineEventOutboxWorker implements SchedulingConfigurer, AutoCloseable {
    private static final int MAX_SINK_CALLS = 3;
    private final VisionPipelineEventOutboxManager manager;
    private final TrustedVisionEventSink sink;
    private final Counter deadLetters;
    private final Clock clock;
    private final int batchSize;
    private final Duration timeout;
    private final ThreadPoolExecutor pool;
    private Future<?> active;

    @Autowired
    public VisionPipelineEventOutboxWorker(VisionPipelineEventOutboxManager manager,
        ObjectProvider<TrustedVisionEventSink> sinks, ObjectProvider<MeterRegistry> metrics,
        @Value("${voglander.vision-runtime.event-outbox-batch-size:100}") int batchSize) {
        this(manager, sinks.getIfUnique(), metrics.getIfUnique(), Clock.systemUTC(), batchSize, Duration.ofSeconds(5));
    }

    VisionPipelineEventOutboxWorker(VisionPipelineEventOutboxManager manager, TrustedVisionEventSink sink,
        MeterRegistry metrics, Clock clock, int batchSize, Duration timeout) {
        if (batchSize < 1 || batchSize > 1000) throw new IllegalArgumentException("invalid outbox batch size");
        this.manager = manager;
        this.sink = sink;
        this.deadLetters = metrics == null ? null : metrics.counter("vision_pipeline_event_outbox_dead_letter_total");
        this.clock = clock;
        this.batchSize = batchSize;
        this.timeout = timeout;
        // One scan and one call at a time, with bounded spare capacity for calls still exiting after timeout.
        var threads = new CustomizableThreadFactory("vision-outbox-");
        threads.setDaemon(true);
        int threadsNeeded = MAX_SINK_CALLS + 1;
        pool = new ThreadPoolExecutor(threadsNeeded, threadsNeeded, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), threads, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        if (sink != null) registrar.addFixedDelayTask(this::dispatch, Duration.ofSeconds(1));
    }

    synchronized Future<?> dispatch() {
        if (sink == null || pool.isShutdown() || (active != null && !active.isDone())) return active;
        // Do not spend delivery attempts when every call slot is still occupied.
        if (pool.getActiveCount() >= MAX_SINK_CALLS) return active;
        active = pool.submit(this::deliverBatch);
        return active;
    }

    void deliverBatch() {
        if (sink == null || pool.isShutdown()) return;
        try {
            for (var row : manager.due(clock.instant(), batchSize)) {
                if (Thread.currentThread().isInterrupted() || pool.isShutdown()) return;
                try {
                    if (!deliver(row)) return;
                } catch (RuntimeException unavailable) {
                    // A lost acknowledgement stays PROCESSING until its lease expires.
                    log.warn("Vision outbox delivery state unavailable cursor={}", row.cursor());
                }
            }
        } catch (RuntimeException unavailable) {
            log.warn("Vision outbox scan failed");
        }
    }

    private boolean deliver(Candidate row) {
        if (row.exhausted()) {
            if (manager.exhaust(row, clock.instant())) alert(row.cursor(), row.attempts());
            return true;
        }
        var claim = manager.claim(row, clock.instant());
        if (claim == null) return true;
        Future<Boolean> call = pool.submit(() -> {
            var event = manager.event(claim);
            return event != null && !Thread.currentThread().isInterrupted() && clock.instant().isBefore(claim.until())
                && sink.deliver(event);
        });
        boolean delivered;
        try {
            delivered = call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            call.cancel(true);
            finish(claim, false);
            return false;
        } catch (InterruptedException interrupted) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException failed) {
            delivered = false;
        }
        finish(claim, delivered);
        return true;
    }

    private void finish(Claim claim, boolean delivered) {
        if (manager.finish(claim, clock.instant(), delivered) && !delivered && claim.finalAttempt()) {
            alert(claim.cursor(), claim.attempt());
        }
    }

    private void alert(long cursor, int attempts) {
        log.error("{} cursor={} attempts={}", VisionStableErrorCode.VISION_EVENT_OUTBOX_DEAD_LETTER, cursor, attempts);
        if (deadLetters != null) deadLetters.increment();
    }

    /** Internal operator action. Does not send directly or change the original fact. */
    public boolean retryDeadLetter(long cursor) {
        return manager.retryDeadLetter(cursor, clock.instant());
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        for (var pending : pool.shutdownNow()) {
            if (pending instanceof Future<?> future) future.cancel(true);
        }
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) log.warn("Vision outbox shutdown timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
