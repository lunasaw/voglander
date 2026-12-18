package io.github.lunasaw.voglander.service.live;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.node.service.NodeService;

/** BE-SIX-02：真实 SQLite、Redis 与编排服务，手动触发 GC，外部媒体和信令隔离。 */
@Execution(ExecutionMode.SAME_THREAD)
class LiveIdleGcIntegrationIT extends BaseAsyncTest {

    @Autowired private MediaSessionManager sessions;
    @Autowired private LiveStreamRegistry registry;
    @MockitoSpyBean private RedisLockUtil locks;
    @Autowired private StringRedisTemplate redis;
    @Autowired private LiveSessionGcService gc;
    @Autowired private MediaPlayService player;
    @MockitoBean private TaskScheduler scheduler;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoBean private SseEventBus events;

    private final MediaProtocolHandler protocol = mock(MediaProtocolHandler.class);
    private final LiveStartDTO request = new LiveStartDTO();
    private final String device = "dev-gc-" + UUID.randomUUID();
    private final String stream = "gb_live_" + device + "_ch";
    private final String call = "call-" + device;
    private final String pending = "live:pending_close:" + stream;
    private final String lock = "live:lock:" + stream;

    @BeforeEach
    void startAndRelease() {
        request.setDeviceId(device);
        request.setChannelId("ch");
        when(channels.getDtoByDeviceId(device, "ch")).thenReturn(new DeviceChannelDTO());
        ZlmNode node = new ZlmNode();
        node.setServerId("gc-node");
        when(nodes.selectNode()).thenReturn(node);
        when(nodes.getAvailableNode(node.getServerId())).thenReturn(node);
        when(router.resolveForDevice(device)).thenReturn(protocol);
        when(protocol.establish(any())).thenAnswer(invocation -> {
            registry.completeFuture(stream);
            return MediaEstablishResult.success(call, "127.0.0.1", 40000);
        });
        try (var zlm = mockStatic(ZlmRestService.class)) {
            assertEquals(call, player.startLive(request).getCallId());
        }
        assertNotNull(sessions.onInviteOk(call));
        assertEquals(1, registry.getRef(stream));
        assertTrue(player.stopLive(stream));
        assertActive(0, true);
    }

    @AfterEach
    void cleanup() {
        MediaSessionDTO filter = new MediaSessionDTO();
        filter.setStreamId(stream);
        assertAll(() -> registry.remove(stream), () -> redis.delete(pending),
            () -> assertTrue(sessions.deleteOne(filter)));
    }

    @Test
    void reuseBeforeScanKeepsSession() {
        reuse();
        gc.drainPendingClose();
        assertActive(1, false);
    }

    @Test
    void reuseAfterScanKeepsSession() throws Exception {
        runDuringGc(Pause.BEFORE_LOCK, this::reuse);
        assertActive(1, false);
    }

    @Test
    void keepAliveAfterScanCancelsClose() throws Exception {
        runDuringGc(Pause.BEFORE_LOCK, () -> player.keepAlive(stream));
        assertActive(0, false);
    }

    @Test
    void drainPendingClose_refPositive_cancelsPendingOnly() {
        // 模拟旧版本留下的过期标记：仍有观众，GC 只可撤销标记。
        assertEquals(1, registry.incRef(stream));
        gc.drainPendingClose();
        assertActive(1, false);
    }

    @Test
    void idleStreamClosesOnce() {
        gc.drainPendingClose();
        gc.drainPendingClose();
        assertClosed();
    }

    @Test
    void busyStreamRetainsPendingForRetry() {
        withLockHeld(() -> {
            gc.drainPendingClose();
            assertActive(0, true);
        });
        gc.drainPendingClose();
        assertClosed();
    }

    @Test
    void startDuringTeardownCannotReuse() throws Exception {
        // 协议终止已开始，Redis 仍可见旧 ACTIVE；此时等锁超时也不能成功复用。
        runDuringGc(Pause.TERMINATING, () -> {
            ServiceException failure = assertThrows(ServiceException.class, () -> player.startLive(request));
            assertEquals(ServiceExceptionEnum.LIVE_INVITE_TIMEOUT.getCode(), failure.getCode());
            assertEquals(0, registry.getRef(stream));
            assertTrue(redis.hasKey(pending));
        });
        assertClosed();
    }

    @Test
    void busyStreamRejectsReleaseAndHeartbeat() {
        withLockHeld(() -> {
            ServiceException failure = assertThrows(ServiceException.class, () -> player.keepAlive(stream));
            assertEquals(ServiceExceptionEnum.STREAM_NOT_READY.getCode(), failure.getCode());
            assertActive(0, true);
        });
        reuse();
        withLockHeld(() -> {
            ServiceException failure = assertThrows(ServiceException.class, () -> player.stopLive(stream));
            assertEquals(ServiceExceptionEnum.STREAM_NOT_READY.getCode(), failure.getCode());
            assertActive(1, false);
        });
    }

    private void withLockHeld(Runnable action) {
        String owner = locks.generateLockValue();
        assertTrue(locks.lock(lock, owner, 20));
        try {
            action.run();
        } finally {
            assertTrue(locks.unLock(lock, owner));
        }
    }

    private enum Pause { BEFORE_LOCK, TERMINATING }

    private void runDuringGc(Pause point, Runnable action) throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        Callable<Void> pause = () -> {
            reached.countDown();
            assertTrue(resume.await(12, TimeUnit.SECONDS), "等待观看者操作超时");
            return null;
        };
        var drain = new FutureTask<>(gc::drainPendingClose, null);
        Thread worker = new Thread(drain, "idle-gc-test");
        if (point == Pause.BEFORE_LOCK) {
            // 旧实现读零后直接抢关流锁，新实现扫描后先抢建流锁。只暂停 GC 线程的首次加锁。
            doAnswer(invocation -> {
                if (Thread.currentThread() == worker && reached.getCount() > 0) {
                    pause.call();
                }
                return invocation.callRealMethod();
            }).when(locks).lock(anyString(), anyString(), anyInt());
        } else {
            doAnswer(invocation -> pause.call()).when(protocol).terminate(any());
        }
        worker.start();
        try {
            assertTrue(reached.await(5, TimeUnit.SECONDS), "未命中回收屏障");
            assertEquals(0, registry.getRef(stream));
            assertTrue(redis.hasKey(pending));
            action.run();
        } finally {
            resume.countDown();
            drain.get(5, TimeUnit.SECONDS);
        }
    }

    private void reuse() {
        var reused = player.startLive(request);
        assertEquals(call, reused.getCallId());
        assertEquals(Status.ACTIVE, reused.getStatus());
        assertEquals(1, reused.getRefCount());
        assertActive(1, false);
    }

    private void assertActive(long ref, boolean expectedPending) {
        MediaSessionDTO row = sessions.getByStreamId(stream);
        assertAll(
            () -> assertEquals(call, row.getCallId()),
            () -> assertEquals(Status.ACTIVE, row.getStatus()),
            () -> {
                LiveSessionInfo cached = registry.getSession(stream);
                assertNotNull(cached);
                assertEquals(call, cached.getCallId());
                assertEquals(Status.ACTIVE, cached.getStatus());
            },
            () -> assertEquals(ref, registry.getRef(stream)),
            () -> assertEquals(expectedPending, redis.hasKey(pending)),
            () -> verify(protocol).establish(any()),
            () -> verify(protocol, never()).terminate(any()),
            () -> verify(events, never()).publish(argThat(e -> "live.closed".equals(e.getTopic()))));
    }

    private void assertClosed() {
        MediaSessionDTO row = sessions.getByStreamId(stream);
        assertEquals(call, row.getCallId());
        assertEquals(Status.CLOSED, row.getStatus());
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
        assertFalse(redis.hasKey(pending));
        verify(protocol).terminate(any());
        verify(protocol).terminate(argThat(ctx -> call.equals(ctx.getCallId())
            && stream.equals(ctx.getStreamId()) && "idle_gc".equals(ctx.getReason())));
        verify(events).publish(any());
        verify(events).publish(new SseEvent("live.closed", Map.of("streamId", stream, "reason", "idle_gc")));
    }
}
