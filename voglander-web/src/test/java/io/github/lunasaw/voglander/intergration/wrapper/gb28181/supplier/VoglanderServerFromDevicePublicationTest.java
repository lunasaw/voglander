package io.github.lunasaw.voglander.intergration.wrapper.gb28181.supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.lunasaw.sip.common.constant.Constant;
import io.github.lunasaw.sip.common.entity.FromDevice;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.config.properties.VoglanderSipServerProperties;
import org.junit.jupiter.api.Test;

class VoglanderServerFromDevicePublicationTest {

    private static final String SERVER_ID = "34020000002000000001";
    private static final String DEFAULT_IP = "127.0.0.1";
    private static final int DEFAULT_PORT = 5060;
    private static final int WAIT_SECONDS = 5;

    @Test
    void concurrentReaderSeesCompleteDefaultDevice() throws Exception {
        var properties = new BlockingIpProperties();
        var supplier = supplier(properties);
        var initializer = start("initial-reader", supplier::getServerFromDevice);
        Worker<Observation> reader;
        try {
            properties.awaitIpRead();
            reader = start("concurrent-reader", () -> {
                FromDevice device = supplier.getServerFromDevice();
                return new Observation(device, Fields.capture(device));
            });
            reader.awaitResultOrLock();
        } finally {
            properties.releaseIpRead.countDown();
        }

        FromDevice initialized = initializer.result();
        Observation observed = reader.result();
        assertSame(initialized, observed.device());
        assertDefaultFields(observed.fields());
        assertSame(initialized, supplier.getServerFromDevice());
    }

    @Test
    void concurrentReplacementIsNotChangedByInitialization() throws Exception {
        var properties = new BlockingIpProperties();
        var supplier = supplier(properties);
        var replacement = replacement();
        Fields expected = Fields.capture(replacement);
        var initializer = start("initial-reader", supplier::getServerFromDevice);
        Worker<Void> setter;
        try {
            properties.awaitIpRead();
            setter = start("replacement-writer", () -> {
                supplier.setServerFromDevice(replacement);
                return null;
            });
            setter.awaitResultOrLock();
        } finally {
            properties.releaseIpRead.countDown();
        }

        initializer.result();
        setter.result();
        assertSame(replacement, supplier.getServerFromDevice());
        assertEquals(expected, Fields.capture(replacement));
    }

    @Test
    void externalReplacementAndNullResetKeepExistingSemantics() {
        var supplier = supplier(new VoglanderSipServerProperties());
        FromDevice initialized = supplier.getServerFromDevice();
        assertDefaultFields(Fields.capture(initialized));

        var replacement = replacement();
        Fields expected = Fields.capture(replacement);
        supplier.setServerFromDevice(replacement);
        assertSame(replacement, supplier.getServerFromDevice());
        assertEquals(expected, Fields.capture(supplier.getServerFromDevice()));

        supplier.setServerFromDevice(null);
        FromDevice rebuilt = supplier.getServerFromDevice();
        assertNotSame(initialized, rebuilt);
        assertNotSame(replacement, rebuilt);
        assertDefaultFields(Fields.capture(rebuilt));
        assertSame(rebuilt, supplier.getServerFromDevice());
        assertEquals(expected, Fields.capture(replacement));
    }

    private static VoglanderServerDeviceSupplier supplier(VoglanderSipServerProperties properties) {
        var supplier = new VoglanderServerDeviceSupplier();
        setField(supplier, "serverProperties", properties);
        return supplier;
    }

    private static FromDevice replacement() {
        var value = new FromDevice();
        value.setUserId("34020000002000000002");
        value.setIp("192.0.2.20");
        value.setPort(5070);
        value.setHostAddress("192.0.2.20:5070");
        value.setRealm("34020001");
        value.setTransport("TCP");
        value.setCharset("GB2312");
        value.setFromTag("replacement-tag");
        value.setAgent("replacement-agent");
        return value;
    }

    private static void assertDefaultFields(Fields fields) {
        assertEquals(SERVER_ID, fields.userId());
        assertEquals(DEFAULT_IP, fields.ip());
        assertEquals(DEFAULT_PORT, fields.port());
        assertEquals(DEFAULT_IP + ":" + DEFAULT_PORT, fields.host());
        assertEquals("34020000", fields.realm());
        assertEquals("UDP", fields.transport());
        assertEquals("UTF-8", fields.charset());
        assertFalse(fields.tag() == null || fields.tag().isBlank());
        assertEquals(Constant.AGENT, fields.agent());
    }

    private record Observation(FromDevice device, Fields fields) {}

    private record Fields(String userId, String ip, int port, String host, String realm, String transport, String charset,
                          String tag, String agent) {
        private static Fields capture(FromDevice value) {
            return new Fields(value.getUserId(), value.getIp(), value.getPort(), value.getHostAddress(), value.getRealm(),
                value.getTransport(), value.getCharset(), value.getFromTag(), value.getAgent());
        }
    }

    private static <T> Worker<T> start(String name, Callable<T> action) {
        var future = new FutureTask<>(action);
        var thread = new Thread(future, name);
        thread.setDaemon(true);
        thread.start();
        return new Worker<>(future, thread);
    }

    private record Worker<T>(FutureTask<T> future, Thread thread) {
        private void awaitResultOrLock() {
            // An unlocked caller completes on the original code. A synchronized caller is allowed to wait.
            await().atMost(Duration.ofSeconds(WAIT_SECONDS)).until(() -> {
                Thread.State state = thread.getState();
                return future.isDone() || state == Thread.State.BLOCKED || state == Thread.State.WAITING;
            });
        }

        private T result() throws Exception {
            return future.get(WAIT_SECONDS, TimeUnit.SECONDS);
        }
    }

    private static final class BlockingIpProperties extends VoglanderSipServerProperties {
        private final CountDownLatch enteredIpRead = new CountDownLatch(1);
        private final CountDownLatch releaseIpRead = new CountDownLatch(1);
        private final AtomicBoolean firstIpRead = new AtomicBoolean(true);

        @Override
        public String getIp() {
            if (firstIpRead.getAndSet(false)) {
                enteredIpRead.countDown();
                try {
                    assertTrue(releaseIpRead.await(2L * WAIT_SECONDS, TimeUnit.SECONDS),
                        "first IP read never released");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("first IP read interrupted", e);
                }
            }
            return super.getIp();
        }

        private void awaitIpRead() throws InterruptedException {
            assertTrue(enteredIpRead.await(WAIT_SECONDS, TimeUnit.SECONDS), "initializer did not read IP");
        }
    }
}
