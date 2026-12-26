package io.github.lunasaw.voglander.intergration.wrapper.gb28181.handler;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.trace.SipMessageTracer;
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
