package io.github.lunasaw.voglander.service.event;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.service.event.OnvifCollectionProperties.Target;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Batch;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Lifetime;
import io.github.lunasaw.voglander.service.event.OnvifPullPoint.Session;

class OnvifCollectionSchedulerTest extends OnvifCollectionFixture {
    private final AtomicLong ticks = new AtomicLong();
    private final OnvifPullPoint provider = mock(OnvifPullPoint.class);
    private final Session session = mock(Session.class);

    private OnvifCollectionScheduler scheduler(OnvifCollectionProperties properties) {
        var collector = new OnvifSystemCollector(gate, ownership, observations, codec, diagnostics,
            provider, now::get, ticks::get);
        return new OnvifCollectionScheduler(properties, collector, ticks::get);
    }

    private void waitFor(java.util.function.BooleanSupplier check) throws Exception {
        long limit = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!check.getAsBoolean() && System.nanoTime() < limit) {
            Thread.sleep(10L);
        }
        assertTrue(check.getAsBoolean());
    }

    @Test
    void defaultOffDoesNotContactTheProviderOrClaim() {
        try (var scheduler = scheduler(OnvifCollectionProperties.disabled())) {
            scheduler.dispatch();
            assertEquals(0, scheduler.activeTasks());
            verifyNoInteractions(provider);
            assertEquals(0, count("tb_event_subscription_lease"));
        }
    }

    @Test
    void oneWorkerPerTargetAndForcedStopInterruptsPullThenClosesExactlyOnce() throws Exception {
        var lifetime = new Lifetime(START.toString(), START.plusSeconds(100).toString());
        when(provider.open(target)).thenReturn(session);
        when(session.cameraName()).thenReturn("front");
        when(session.capabilities()).thenReturn(1);
        when(session.subscribe(any())).thenReturn(lifetime);
        var reached = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var requests = new AtomicInteger();
        when(session.pull(any(), anyInt())).thenAnswer(call -> {
            if (requests.incrementAndGet() == 1) {
                return new Batch(lifetime, List.of(change("1", "true", "A")), List.of());
            }
            reached.countDown();
            try {
                new CountDownLatch(1).await(10, TimeUnit.SECONDS);
                throw new AssertionError("in-flight operation was not interrupted");
            } catch (InterruptedException stopped) {
                cancelled.countDown();
                throw stopped;
            }
        });
        var scheduler = scheduler(new OnvifCollectionProperties(true, "site", List.of(target), 2));
        try {
            scheduler.dispatch();
            waitFor(() -> scheduler.activeTasks() == 0);
            ticks.addAndGet(Duration.ofSeconds(1).toNanos());
            scheduler.dispatch();
            waitFor(() -> scheduler.activeTasks() == 0);
            assertEquals(1, count("tb_event WHERE status='ACTIVE'"));
            ticks.addAndGet(Duration.ofSeconds(1).toNanos());
            scheduler.dispatch();
            assertTrue(reached.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 20; i++) {
                scheduler.dispatch();
            }
            assertEquals(2, requests.get());
            assertEquals(1, scheduler.activeTasks());
        } finally {
            scheduler.close();
        }
        assertTrue(cancelled.await(2, TimeUnit.SECONDS));
        scheduler.dispatch();
        scheduler.close();
        verify(session, times(1)).close();
        assertEquals(0, scheduler.activeTasks());
        assertEquals(1, count("tb_event WHERE status='UNKNOWN' AND revision=2"));
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
    }

    @Test
    void backoffAndGlobalConcurrencyBoundAlsoApplyToRepeatedDispatch() throws Exception {
        Target other = new Target("two", "b".repeat(32), 1, target.cellMotion(), null, List.of());
        var props = new OnvifCollectionProperties(true, "site", List.of(target, other), 1);
        var collector = mock(OnvifSystemCollector.class);
        var first = mock(OnvifSystemCollector.Loop.class);
        var second = mock(OnvifSystemCollector.Loop.class);
        when(collector.loop(eq(target), any())).thenReturn(first);
        when(collector.loop(eq(other), any())).thenReturn(second);
        var busy = new AtomicInteger();
        var max = new AtomicInteger();
        var calls = new AtomicInteger();
        for (var worker : List.of(first, second)) {
            when(worker.cycle()).thenAnswer(invocation -> {
                max.accumulateAndGet(busy.incrementAndGet(), Math::max);
                calls.incrementAndGet();
                try {
                    Thread.sleep(30L);
                    return Duration.ofSeconds(20);
                } finally {
                    busy.decrementAndGet();
                }
            });
        }
        try (var scheduler = new OnvifCollectionScheduler(props, collector, ticks::get)) {
            for (int i = 0; i < 20; i++) scheduler.dispatch();
            waitFor(() -> scheduler.activeTasks() == 0);
            assertEquals(1, max.get());
            assertEquals(2, calls.get());
            ticks.addAndGet(Duration.ofSeconds(19).toNanos());
            scheduler.dispatch();
            waitFor(() -> scheduler.activeTasks() == 0);
            assertEquals(2, calls.get());
            ticks.addAndGet(Duration.ofSeconds(1).toNanos());
            scheduler.dispatch();
            waitFor(() -> scheduler.activeTasks() == 0);
            assertEquals(4, calls.get());
        }
        verify(first).close();
        verify(second).close();
    }

    @Test
    void sweepAfterCrashCanDrainExpiredHoldersEvenWithCollectionDisabled() throws Exception {
        start();
        send(change("1", "1", null));
        now.set(permit.expiresAt());
        connect();
        configure(target);
        try (var scheduler = scheduler(new OnvifCollectionProperties(false, "site", List.of(), 1))) {
            scheduler.dispatch();
            waitFor(() -> scheduler.activeTasks() == 0);
        }
        verifyNoInteractions(provider);
        assertEquals(1, count("tb_event WHERE status='UNKNOWN'"));
        assertEquals(1, count("tb_event_subscription_lease WHERE lease_state='RELEASED'"));
    }
}
