package io.github.lunasaw.voglander.manager.event;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.client.domain.event.DeviceEvent;
import lombok.extern.slf4j.Slf4j;

/**
 * ShardDispatcher 单元测试（Phase 4）。
 * <p>
 * 验证：
 * <ul>
 *   <li>shardKey 计算（deviceId 优先，null 时用 correlationId）</li>
 *   <li>同 deviceId 事件路由到同一分片</li>
 *   <li>不同 deviceId 事件分散到不同分片</li>
 * </ul>
 * </p>
 *
 * @author luna
 */
@Slf4j
class ShardDispatcherTest {

    private final InboundEventDispatcher mockEventDispatcher = mock(InboundEventDispatcher.class);

    private ShardDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        // 创建 4 个分片用于测试
        dispatcher = new ShardDispatcher(4, mockEventDispatcher);
    }

    @AfterEach
    void stopWorkers() {
        dispatcher.shutdown();
    }

    @Test
    void testSameDeviceIdRoutesToSameShard() throws InterruptedException {
        // 同一 deviceId 的事件应路由到同一分片
        String deviceId = "device-123";
        DeviceEvent e1 = createEvent("gb28181", "Lifecycle", "Register", deviceId, 1000L);
        DeviceEvent e2 = createEvent("gb28181", "Notify", "Keepalive", deviceId, 2000L);
        DeviceEvent e3 = createEvent("gb28181", "Lifecycle", "Offline", deviceId, 3000L);

        int shard1 = dispatcher.getShardIndex(e1);
        int shard2 = dispatcher.getShardIndex(e2);
        int shard3 = dispatcher.getShardIndex(e3);

        assertEquals(shard1, shard2, "同一设备的事件应路由到同一分片");
        assertEquals(shard2, shard3, "同一设备的事件应路由到同一分片");
        assertTrue(shard1 >= 0 && shard1 < 4, "分片索引应在 [0, 4) 范围内");
    }

    @Test
    void testDifferentDeviceIdRoutesToDifferentShards() {
        // 不同 deviceId 应分散到不同分片（统计学上）
        Map<Integer, Integer> shardCounts = new HashMap<>();

        for (int i = 0; i < 100; i++) {
            DeviceEvent event = createEvent("gb28181", "Lifecycle", "Register", "device-" + i, 1000L + i);
            int shard = dispatcher.getShardIndex(event);
            shardCounts.put(shard, shardCounts.getOrDefault(shard, 0) + 1);
        }

        // 验证至少有 3 个分片被使用（避免极端偏斜）
        assertTrue(shardCounts.size() >= 3, "100 个不同设备应至少分散到 3 个分片");
        log.info("100 个设备分片分布: {}", shardCounts);
    }

    @Test
    void testShardKeyFallbackToCorrelationId() {
        // deviceId 为 null 时应使用 correlationId
        DeviceEvent sessionEvent = new DeviceEvent(
            "gb28181", "Session", "InviteOk", null, "callId-12345", 1000L, new HashMap<>(), "node-1"
        );

        int shard = dispatcher.getShardIndex(sessionEvent);
        assertTrue(shard >= 0 && shard < 4, "应使用 correlationId 计算分片");

        // 同一 correlationId 应路由到同一分片
        DeviceEvent ackEvent = new DeviceEvent(
            "gb28181", "Session", "Ack", null, "callId-12345", 2000L, new HashMap<>(), "node-1"
        );
        assertEquals(shard, dispatcher.getShardIndex(ackEvent), "同一 callId 应路由到同一分片");
    }

    @Test
    void testDispatchToCorrectShard() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);

        doAnswer(invocation -> {
            latch.countDown();
            return null;
        }).when(mockEventDispatcher).dispatch(any(DeviceEvent.class));

        DeviceEvent event = createEvent("gb28181", "Lifecycle", "Register", "device-1", 1000L);
        dispatcher.dispatch(event);

        // 验证事件被处理
        assertTrue(latch.await(5, TimeUnit.SECONDS), "事件应在 5 秒内被处理");
        verify(mockEventDispatcher, times(1)).dispatch(event);
    }

    @Test
    void testShutdownGracefully() throws Exception {
        var first = createEvent("gb28181", "Lifecycle", "Register", "dev", 1000L);
        var second = createEvent("gb28181", "Lifecycle", "Offline", "dev", 2000L);
        var late = createEvent("gb28181", "Lifecycle", "Register", "dev", 3000L);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var received = new CopyOnWriteArrayList<DeviceEvent>();
        doAnswer(call -> {
            DeviceEvent event = call.getArgument(0);
            received.add(event);
            if (event == first) {
                entered.countDown();
                if (!release.await(8, TimeUnit.SECONDS)) throw new IllegalStateException("释放首事件超时");
            }
            return null;
        }).when(mockEventDispatcher).dispatch(any(DeviceEvent.class));

        var workers = (ExecutorService) ReflectionTestUtils.getField(dispatcher, "executor");
        assertNotNull(workers);
        var closing = new FutureTask<Void>(dispatcher::shutdown, null);
        Thread thread = new Thread(closing, "test-shard-shutdown");
        int shard = dispatcher.getShardIndex(first);
        try {
            dispatcher.dispatch(first);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            dispatcher.dispatch(second);
            assertEquals(1, dispatcher.getShardQueueSize(shard));
            thread.start();
            await().atMost(3, TimeUnit.SECONDS).until(workers::isShutdown);
            assertFalse(closing.isDone(), "停机应等待正在处理的事件");
            dispatcher.dispatch(late);
            assertEquals(1, dispatcher.getShardQueueSize(shard), "关闭后不再接收事件");
        } finally {
            release.countDown();
            thread.join(5000);
        }
        closing.get(1, TimeUnit.SECONDS);
        assertFalse(thread.isAlive());
        assertTrue(workers.isTerminated(), "所有分片工作线程应退出");
        assertEquals(List.of(first, second), received);
        dispatcher.dispatch(late);
        assertEquals(0, dispatcher.getShardQueueSize(shard));
    }

    @Test
    void shutdownDrainsAnOfferAdmittedBeforeClose() throws Exception {
        var entering = new CountDownLatch(1);
        var consuming = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var queue = new LinkedBlockingQueue<DeviceEvent>(1) {
            @Override
            public boolean offer(DeviceEvent event, long timeout, TimeUnit unit) throws InterruptedException {
                entering.countDown();
                return release.await(5, TimeUnit.SECONDS) && super.offer(event, timeout, unit);
            }

            @Override
            public DeviceEvent poll(long timeout, TimeUnit unit) throws InterruptedException {
                consuming.countDown();
                return super.poll(timeout, unit);
            }
        };
        var shard = new EventShard(0, queue, mockEventDispatcher);
        var event = createEvent("gb28181", "Lifecycle", "Register", "dev", 1000L);
        var result = new FutureTask<>(() -> shard.offer(event));
        var producer = new Thread(result, "test-shard-inflight");
        var consumer = new Thread(shard::start, "test-shard-drain");
        try {
            producer.start();
            assertTrue(entering.await(3, TimeUnit.SECONDS));
            shard.shutdown();
            assertFalse(shard.offer(event));
            consumer.start();
            assertTrue(consuming.await(3, TimeUnit.SECONDS), "已放行的生产者仍可能提交事件");
        } finally {
            release.countDown();
            producer.join(4000);
            consumer.join(4000);
        }
        assertTrue(result.get(1, TimeUnit.SECONDS));
        assertFalse(consumer.isAlive());
        assertEquals(0, shard.getQueueSize());
        assertEquals(1, shard.getProcessedCount());
        verify(mockEventDispatcher).dispatch(event);
    }

    @Test
    void forcedStopAccountsForUndeliveredAlarmAfterAnUninterruptibleHandler() throws Exception {
        var first = createEvent("gb28181", "Lifecycle", "Register", "dev", 1000L);
        var pending = createEvent("gb28181", "Notify", "Alarm", "dev", 2000L);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            try {
                release.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // A downstream API can return normally even after interruption.
            }
            return null;
        }).when(mockEventDispatcher).dispatch(first);
        try {
            dispatcher.dispatch(first);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            dispatcher.dispatch(pending);
            ReflectionTestUtils.invokeMethod(dispatcher, "forceStop");
            assertEquals(1L, dispatcher.rejectedAlarmCount());
            assertEquals(0, dispatcher.getShardQueueSize(dispatcher.getShardIndex(pending)));
            verify(mockEventDispatcher, never()).dispatch(pending);
        } finally {
            release.countDown();
        }
    }

    @Test
    void interruptedEnqueueAndStoppedDispatcherCountEachRejectedAlarmOnlyOnce() {
        var alarm = createEvent("gb28181", "Notify", "Alarm", "device", 1000L);
        Thread.currentThread().interrupt();
        try {
            dispatcher.dispatch(alarm);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(1L, dispatcher.rejectedAlarmCount());
        dispatcher.shutdown();
        dispatcher.dispatch(alarm);
        dispatcher.dispatch(createEvent("gb28181", "Notify", "Keepalive", "device", 2000L));
        assertEquals(2L, dispatcher.rejectedAlarmCount());
        verifyNoInteractions(mockEventDispatcher);
    }

    @Test
    void closedShardRefusesBothCriticalAndKeepaliveEvents() {
        var shard = new EventShard(0, new LinkedBlockingQueue<>(2), mockEventDispatcher);
        shard.shutdown();
        assertFalse(shard.offer(createEvent("gb28181", "Lifecycle", "Register", "dev", 1000L)));
        assertFalse(shard.offer(createEvent("gb28181", "Notify", "Keepalive", "dev", 2000L)));
        assertEquals(0, shard.getQueueSize());
        verifyNoInteractions(mockEventDispatcher);
    }

    private DeviceEvent createEvent(String protocol, String group, String name, String deviceId, long ts) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("deviceId", deviceId);
        return new DeviceEvent(protocol, group, name, deviceId, "corr-" + ts, ts, payload, "node-1");
    }
}
