package io.github.lunasaw.voglander.service.event;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.common.anno.TechnicalScheduler;
import lombok.extern.slf4j.Slf4j;

/** Fixed-size protocol workers. At most one submitted operation per registration, including queued work. */
@Slf4j
@Component
@TechnicalScheduler(category = TechnicalScheduler.Category.PROTOCOL)
public class OnvifCollectionScheduler implements AutoCloseable {
    private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(10);
    private final ThreadPoolExecutor pool;
    private final OnvifSystemCollector collector;
    private final OnvifCollectionProperties config;
    private final List<Slot> slots = new ArrayList<>();
    private final LongSupplier ticker;
    private final AtomicInteger active = new AtomicInteger();
    private volatile boolean running = true;

    @Autowired
    public OnvifCollectionScheduler(OnvifCollectionProperties config, OnvifSystemCollector collector) {
        this(config, collector, System::nanoTime);
    }

    OnvifCollectionScheduler(OnvifCollectionProperties config, OnvifSystemCollector collector, LongSupplier ticker) {
        this.config = config;
        this.collector = collector;
        this.ticker = ticker;
        if (config.enabled()) {
            config.devices().forEach(target -> slots.add(new Slot(collector.loop(target, () -> running))));
        }
        // A disabled deployment can retain site-id to drain crashed owners without starting a new subscription.
        if (config.siteId() != null && !config.siteId().isBlank()) {
            slots.add(new Slot(null));
        }
        AtomicInteger names = new AtomicInteger();
        pool = new ThreadPoolExecutor(config.workers(), config.workers(), 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(Math.max(1, slots.size() * 2)), runnable -> {
                Thread worker = new Thread(runnable, "onvif-system-" + names.incrementAndGet());
                worker.setDaemon(true);
                return worker;
            }, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
    }

    @Scheduled(initialDelay = 3000, fixedDelay = 500)
    public synchronized void dispatch() {
        if (!running) return;
        long now = ticker.getAsLong();
        for (Slot slot : slots) slot.submitIfDue(now);
    }

    int activeTasks() {
        return active.get();
    }

    private final class Slot implements Runnable {
        private final OnvifSystemCollector.Loop loop;
        private boolean submitted;
        private boolean initial = true;
        private long nextRun;
        private Thread worker;

        Slot(OnvifSystemCollector.Loop loop) {
            this.loop = loop;
        }

        synchronized void submitIfDue(long now) {
            if (submitted || !initial && now - nextRun < 0) return;
            submitted = true;
            active.incrementAndGet();
            try {
                pool.execute(this);
            } catch (RejectedExecutionException unavailable) {
                submitted = false;
                active.decrementAndGet();
                log.warn("ONVIF system task not submitted, stopping={}", !running);
            }
        }

        @Override
        public void run() {
            Duration delay = SWEEP_INTERVAL;
            try {
                synchronized (this) {
                    if (!running) return;
                    worker = Thread.currentThread();
                }
                if (loop == null) {
                    collector.sweep(config.siteId());
                } else {
                    delay = loop.cycle();
                }
            } catch (RuntimeException failure) {
                log.warn("ONVIF system task failed, stage={} type={}",
                    loop == null ? "recovery" : "cycle", failure.getClass().getSimpleName());
            } finally {
                synchronized (this) {
                    worker = null;
                    nextRun = ticker.getAsLong() + delay.toNanos();
                    initial = false;
                    submitted = false;
                    active.decrementAndGet();
                }
            }
        }

        synchronized void cancel() {
            if (worker != null) worker.interrupt();
        }
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        if (!running) return;
        running = false;
        slots.forEach(Slot::cancel);
        // Queue cleanup even for idle loops. Each registration has one reserved cleanup slot.
        for (Slot slot : slots) {
            if (slot.loop != null) pool.execute(slot.loop::close);
        }
        pool.shutdown();
        try {
            if (!pool.awaitTermination(20, TimeUnit.SECONDS)) {
                log.warn("ONVIF shutdown timed out, pending cleanup tasks={}", pool.shutdownNow().size());
            }
        } catch (InterruptedException interrupted) {
            log.warn("ONVIF shutdown interrupted, pending cleanup tasks={}", pool.shutdownNow().size());
            Thread.currentThread().interrupt();
        }
    }
}
