package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.lunasaw.sipgateway.core.api.envelope.GatewayEvent;
import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier.VoglanderBusinessNotifier;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.notifier.VoglanderBusinessNotifierFallback;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.trace.SipMessageTracer;
import io.github.lunasaw.voglander.manager.event.InboundEventDispatcher;
import io.github.lunasaw.voglander.manager.event.ShardDispatcher;
import io.github.lunasaw.voglander.manager.thread.ThreadPoolConfig;

class GbDispatchSafetyTest {
    @Test
    void saturationShutdownAndCancellationOfAlreadyQueuedWorkAreObservableWithoutCallerRuns() throws Exception {
        var config = new ThreadPoolConfig();
        var pool = config.sipNotifierExecutor();
        pool.setCorePoolSize(1);
        pool.setMaxPoolSize(1);
        pool.setQueueCapacity(1);
        pool.initialize();
        var entered = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        var ran = new AtomicBoolean();
        try {
            pool.execute(() -> {
                entered.countDown();
                try {
                    blocked.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var queued = pool.submit(() -> ran.set(true));
            var rejected = pool.submit(() -> ran.set(true));
            assertTrue(rejected.isCancelled());
            assertEquals(1L, config.rejectedSipTaskCount());
            pool.shutdown();
            assertTrue(queued.isCancelled());
            assertEquals(2L, config.rejectedSipTaskCount());
            pool.execute(() -> ran.set(true));
            assertEquals(3L, config.rejectedSipTaskCount());
            assertFalse(ran.get());
        } finally {
            blocked.countDown();
            pool.shutdown();
        }
    }

    @Test
    void directDispatcherDoesNotStartTracingPreviouslyUnloggedPayloads() {
        var fallback = new VoglanderBusinessNotifierFallback();
        var dispatcher = mock(InboundEventDispatcher.class);
        ReflectionTestUtils.setField(fallback, "dispatcher", dispatcher);
        var position = new GatewayEvent("gb28181.Notify.MobilePosition", "test-device", null, 1L,
            Map.of("longitude", "synthetic-position"), "test-node");
        var offline = new GatewayEvent("gb28181.Lifecycle.Offline", "test-device", null, 2L,
            Map.of("registerInfo", "synthetic-registration"), "test-node");
        var logger = (Logger)LoggerFactory.getLogger("SIP_MSG_TRACE");
        var messages = new ListAppender<ILoggingEvent>();
        var level = logger.getLevel();
        var additive = logger.isAdditive();
        messages.start();
        logger.setAdditive(false);
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        logger.addAppender(messages);
        try {
            fallback.notify(position);
            fallback.notify(offline, null);
            var delivered = ArgumentCaptor.forClass(DeviceEvent.class);
            verify(dispatcher, times(2)).dispatch(delivered.capture());
            assertSame(position.payload(), delivered.getAllValues().get(0).payload());
            assertSame(offline.payload(), delivered.getAllValues().get(1).payload());
            assertEquals(0, messages.list.size(), "The direct path has no protocol trace");

            var primary = new VoglanderBusinessNotifier();
            var shards = mock(ShardDispatcher.class);
            ReflectionTestUtils.setField(primary, "shardDispatcher", shards);
            var alarm = new GatewayEvent("gb28181.Notify.Alarm", "test-device", null, 3L,
                Map.of("description", "synthetic-alarm"), "test-node");
            primary.notify(alarm);
            primary.notify(alarm, null);
            verify(shards, times(2)).dispatch(delivered.capture());
            assertEquals(2, messages.list.size());
            for (var message : messages.list) {
                assertEquals("[SIP-RECV] type=gb28181.Notify.Alarm, body=[redacted]", message.getFormattedMessage());
            }
        } finally {
            logger.detachAppender(messages);
            logger.setLevel(level);
            logger.setAdditive(additive);
            messages.stop();
        }
    }

    @Test
    void inboundAlarmAndRegistrationTracesDoNotRenderPayloadOrPeerIdentity() {
        var logger = (Logger)LoggerFactory.getLogger("SIP_MSG_TRACE");
        var messages = new ListAppender<ILoggingEvent>();
        messages.start();
        var level = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        logger.addAppender(messages);
        try {
            for (String type : new String[] {"gb28181.Notify.Alarm", "gb28181.Lifecycle.Register"}) {
                SipMessageTracer.recv(type, "sensitive-peer", "sensitive-correlation", "sensitive-node",
                    Map.of("authorization", "sensitive-payload"));
            }
            assertEquals(2, messages.list.size());
            for (var message : messages.list) {
                assertTrue(message.getFormattedMessage().contains("body=[redacted]"));
                assertFalse(message.getFormattedMessage().contains("sensitive"));
            }
        } finally {
            logger.detachAppender(messages);
            logger.setLevel(level);
            messages.stop();
        }
    }
}
