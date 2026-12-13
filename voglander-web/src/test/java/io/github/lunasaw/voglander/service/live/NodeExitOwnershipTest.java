package io.github.lunasaw.voglander.service.live;

import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.ACTIVE;
import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.CLOSED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.event.NodeExitedEvent;
import io.github.lunasaw.voglander.common.event.StreamOfflineEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.node.service.NodeService;

/** #365 节点退出与同名重播。真实 SQLite、Redis 和锁，媒体、信令及 SSE 发送端隔离。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
@Execution(ExecutionMode.SAME_THREAD)
class NodeExitOwnershipTest extends BaseAsyncTest {

    @Autowired private LiveStreamEventListener listener;
    @Autowired private MediaPlayService player;
    @Autowired private LivePlayController controller;
    @Autowired private LiveStreamRegistry registry;
    @Autowired private RedisLockUtil locks;
    @Autowired private RedisCache lockCache;
    @Autowired private StringRedisTemplate redis;
    @MockitoSpyBean private MediaSessionManager sessions;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoBean private SseEventBus bus;
    @MockitoBean private CloudRecordingService recording;
    @MockitoBean private RegionalMediaAdmissions regional;

    private final MediaProtocolHandler protocol = mock(MediaProtocolHandler.class);
    private final String device = UniqueKeyFactory.deviceId();
    private final String stream = "gb_live_" + device + "_ch";
    private final String nodeA = UniqueKeyFactory.serverId();
    private final String streamLock = "live:lock:" + stream;
    private final String closeLock = "live:close:" + stream;
    private final CompletableFuture<Void> waiter = new CompletableFuture<>();
    private MediaSessionDTO first;

    @BeforeEach
    void startOnA() {
        when(channels.getDtoByDeviceId(device, "ch")).thenReturn(new DeviceChannelDTO());
        when(router.resolveForDevice(device)).thenReturn(protocol);
        when(protocol.establish(any())).thenAnswer(invocation -> {
            registry.completeFuture(stream);
            return MediaEstablishResult.success(UniqueKeyFactory.callId(), "127.0.0.1", 40000);
        });
        first = play(nodeA);
    }

    private MediaSessionDTO play(String serverId) {
        var node = new ZlmNode();
        node.setServerId(serverId);
        when(nodes.selectNode()).thenReturn(node);
        when(nodes.getAvailableNode(serverId)).thenReturn(node);
        var request = new LiveStartDTO();
        request.setDeviceId(device);
        request.setChannelId("ch");
        try (var ignored = mockStatic(ZlmRestService.class)) {
            var started = player.startLive(request);
            assertEquals(stream, started.getStreamId());
            assertNotNull(sessions.onInviteOk(started.getCallId()));
        }
        var row = sessions.getByStreamId(stream);
        assertEquals(serverId, row.getNodeServerId());
        assertActive(row);
        clearInvocations(protocol, bus, sessions);
        return row;
    }

    @AfterEach
    void cleanup() {
        registry.remove(stream);
        redis.delete("live:pending_close:" + stream);
        var row = sessions.getByStreamId(stream);
        if (row != null) assertTrue(sessions.deleteOne(row));
    }

    @Test
    void exitThreadKeepsReplacement() throws Exception {
        replayWhileExitPaused(true, UniqueKeyFactory.serverId());
    }

    @Test
    void delayedExitKeepsSameNodeReplay() throws Exception {
        replayWhileExitPaused(false, nodeA);
        verify(sessions, never()).forceClose(first.getId());
    }

    private void replayWhileExitPaused(boolean afterClose, String nextNode) throws Exception {
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        Answer<Object> pause = invocation -> {
            Object result = invocation.callRealMethod();
            paused.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            return result;
        };
        if (afterClose) {
            doAnswer(pause).doCallRealMethod().when(sessions).forceClose(first.getId());
        } else {
            doAnswer(pause).when(sessions).getActiveSessionsByNode(nodeA);
        }
        var executor = Executors.newSingleThreadExecutor();
        try {
            var exit = executor.submit(this::exitA);
            assertTrue(paused.await(5, TimeUnit.SECONDS));
            assertEquals(afterClose ? CLOSED : ACTIVE, sessions.getByStreamId(stream).getStatus());
            assertEquals(first.getCallId(), registry.getSession(stream).getCallId());
            if (afterClose) {
                // 只让本用例的两把锁提前到期，重放旧线程写库后暂停、重播完成后才恢复的原始窗口。
                lockCache.deleteKey(List.of("DCS_LOCK_" + streamLock, "DCS_LOCK_" + closeLock));
            }
            listener.onStreamOffline(new StreamOfflineEvent(stream, nodeA));
            assertEquals(CLOSED, sessions.getByStreamId(stream).getStatus());
            assertNull(registry.getSession(stream));
            var replacement = play(nextNode);
            assertNotEquals(first.getId(), replacement.getId());
            assertNotEquals(first.getCallId(), replacement.getCallId());
            registry.registerFuture(stream, waiter);
            resume.countDown();
            exit.get(5, TimeUnit.SECONDS);
            assertAll(() -> assertActive(replacement), this::assertWaiterPreserved,
                () -> verifyNoInteractions(protocol, bus));
        } finally {
            resume.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void currentExitCleansOnlyOnce() {
        registry.registerFuture(stream, waiter);
        doAnswer(invocation -> {
            Object closed = invocation.callRealMethod();
            assertTrue(lockCache.hasKey("DCS_LOCK_" + streamLock));
            assertTrue(lockCache.hasKey("DCS_LOCK_" + closeLock));
            return closed;
        }).when(sessions).forceClose(first.getId());
        exitA();
        exitA();
        registry.completeFuture(stream);
        assertFalse(waiter.isDone());
        assertClosed();
    }

    @Test
    void conflictingCacheKeepsNewViewer() {
        var other = registry.getSession(stream);
        other.setCallId(UniqueKeyFactory.callId());
        registry.putSession(stream, other);
        registry.registerFuture(stream, waiter);
        exitA();
        assertAll(() -> assertEquals(other, registry.getSession(stream)),
            () -> assertEquals(1, registry.getRef(stream)),
            () -> assertDetail(other.getCallId()),
            this::assertWaiterPreserved, () -> verifyNoInteractions(protocol, bus));
    }

    @Test
    void exitWithoutCachedSessionClosesRow() {
        assertTrue(redis.delete("live:session:" + stream));
        assertEquals(1, registry.getRef(stream));
        exitA();
        assertClosed();
    }

    @Test
    void busyCloseLockSkipsCleanup() {
        String owner = locks.generateLockValue();
        assertTrue(locks.lock(closeLock, owner, 20));
        try {
            exitA();
            assertActive(first);
            verifyNoInteractions(protocol, bus);
        } finally {
            assertTrue(locks.unLock(closeLock, owner));
        }
        exitA();
        assertClosed();
    }

    private void exitA() {
        listener.onNodeExited(new NodeExitedEvent(nodeA));
    }

    private void assertWaiterPreserved() {
        assertFalse(waiter.isDone());
        registry.completeFuture(stream);
        assertTrue(waiter.isDone());
    }

    private void assertActive(MediaSessionDTO expected) {
        var row = sessions.getByStreamId(stream);
        var cached = registry.getSession(stream);
        assertAll(() -> assertEquals(expected.getId(), row.getId()),
            () -> assertEquals(expected.getCallId(), row.getCallId()),
            () -> assertEquals(expected.getNodeServerId(), row.getNodeServerId()),
            () -> assertEquals(ACTIVE, row.getStatus()),
            () -> assertNotNull(cached), () -> assertEquals(1, registry.getRef(stream)),
            () -> assertDetail(row.getCallId()));
        assertEquals(row.getNodeServerId(), cached.getNodeServerId());
        assertEquals(row.getCallId(), cached.getCallId());
        assertEquals(ACTIVE, cached.getStatus());
    }

    private void assertDetail(String expectedCallId) {
        var result = controller.get(stream);
        assertEquals(0, result.getCode(), result.getMsg());
        var detail = result.getData();
        assertNotNull(detail);
        assertEquals(expectedCallId, detail.getCallId());
        assertEquals(ACTIVE, detail.getStatus());
        assertEquals(1, detail.getRefCount());
    }

    private void assertClosed() {
        var row = sessions.getByStreamId(stream);
        assertEquals(first.getId(), row.getId());
        assertEquals(CLOSED, row.getStatus());
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
        var failure = assertThrows(ServiceException.class, () -> player.getLive(stream));
        assertEquals(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND.getCode(), failure.getCode());
        var result = controller.get(stream);
        assertEquals(failure.getCode(), result.getCode());
        assertNull(result.getData());
        verifyNoInteractions(protocol);
        var event = ArgumentCaptor.forClass(SseEvent.class);
        verify(bus).publish(event.capture());
        assertEquals("live.closed", event.getValue().getTopic());
        assertEquals(Map.of("streamId", stream, "reason", "node_exited"), event.getValue().getData());
    }
}
