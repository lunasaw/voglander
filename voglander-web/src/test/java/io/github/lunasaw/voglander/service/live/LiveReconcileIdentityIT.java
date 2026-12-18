package io.github.lunasaw.voglander.service.live;

import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.ACTIVE;
import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.CLOSED;
import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.INVITING;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.event.StreamOfflineEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.live.protocol.impl.Gb28181MediaProtocolHandler;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.support.UniqueKeyFactory;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.voglander.web.api.live.domain.LivePlayVO;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.MediaOnlineStatus;
import io.github.lunasaw.zlm.node.service.NodeService;

/** #355、#418 真实 SQLite、Redis 和 GB 终止逻辑。建流、ZLM 与信令发送只用内部合成数据。 */
@Execution(ExecutionMode.SAME_THREAD)
class LiveReconcileIdentityIT extends BaseAsyncTest {

    @Autowired private MediaSessionManager sessions;
    @Autowired private LiveStreamRegistry registry;
    @MockitoSpyBean private RedisLockUtil locks;
    @Autowired private LiveStreamEventListener listener;
    @Autowired private StringRedisTemplate redis;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LiveSessionGcService gc;
    @Autowired private MediaPlayService player;
    @Autowired private LivePlayController controller;
    @MockitoBean private TaskScheduler scheduler;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoBean private SseEventBus events;
    @MockitoBean private VoglanderServerMediaCommand commands;
    @MockitoSpyBean private Gb28181MediaProtocolHandler protocol;

    private final String device = UniqueKeyFactory.deviceId();
    private final String channel = UniqueKeyFactory.channelId();
    private final String stream = "gb_live_" + device + "_" + channel;
    private final String pending = "live:pending_close:" + stream;
    private final String streamLock = "live:lock:" + stream;
    private final String closeLock = "live:close:" + stream;
    private MediaSessionDTO original;

    @BeforeEach
    void startOnA() {
        when(channels.getDtoByDeviceId(device, channel)).thenReturn(new DeviceChannelDTO());
        when(router.resolveForDevice(device)).thenReturn(protocol);
        doAnswer(invocation -> {
            registry.completeFuture(stream);
            return MediaEstablishResult.success(UniqueKeyFactory.callId(), "127.0.0.1", 40000);
        }).when(protocol).establish(any());
        original = start("A");
    }

    private MediaSessionDTO start(String server) {
        var node = new ZlmNode();
        node.setServerId(server);
        node.setHost("http://" + server + ".invalid");
        when(nodes.selectNode()).thenReturn(node);
        when(nodes.getAvailableNode(server)).thenReturn(node);
        var request = new LiveStartDTO();
        request.setDeviceId(device);
        request.setChannelId(channel);
        try (var ignored = mockStatic(ZlmRestService.class)) {
            var started = player.startLive(request);
            assertEquals(stream, started.getStreamId());
            assertNotNull(sessions.onInviteOk(started.getCallId()));
            var row = sessions.getByStreamId(stream);
            assertEquals(ACTIVE, row.getStatus());
            assertEquals(server, row.getNodeServerId());
            assertEquals(started.getCallId(), row.getCallId());
            assertEquals(server, registry.getSession(stream).getNodeServerId());
            var detail = controller.get(stream);
            assertTrue(detail.isSuccess());
            assertEquals(row.getCallId(), detail.getData().getCallId());
            assertEquals(ACTIVE, detail.getData().getStatus());
            assertEquals(1, detail.getData().getRefCount());
            assertEquals(1, registry.getRef(stream));
            return row;
        }
    }

    @AfterEach
    void cleanup() {
        var filter = new MediaSessionDTO();
        filter.setStreamId(stream);
        assertAll(() -> registry.remove(stream), () -> redis.delete(pending),
            () -> assertTrue(sessions.deleteOne(filter)));
    }

    @Test
    void offlineAfterSameNodeReplay() throws Exception {
        assertTrue(player.stopLive(stream));
        assertEquals(0, registry.getRef(stream));
        assertTrue(redis.hasKey(pending));
        duringOffline(() -> {
            try (var ignored = mockStatic(ZlmRestService.class)) {
                player.closeIfIdle(stream);
            }
            assertClosed();
            clearInvocations(protocol, commands, events);
            var reopened = start("A");
            assertNotEquals(original.getId(), reopened.getId());
            assertNotEquals(original.getCallId(), reopened.getCallId());
        });
    }

    @Test
    void offlineAfterRowChanged() throws Exception {
        duringOffline(this::replaceRow);
    }

    @Test
    void offlineAfterCallChanged() throws Exception {
        duringOffline(this::replaceCall);
    }

    @Test
    void offlineAfterCachedEstablishmentChanged() throws Exception {
        duringOffline(() -> {
            var cached = registry.getSession(stream);
            cached.setEstablishmentId(UniqueKeyFactory.callId());
            registry.putSession(stream, cached);
        });
    }

    @Test
    void offlineWhileCacheExpiresClosesSameCall() throws Exception {
        duringOffline(() -> {
            registry.remove(stream);
            assertNull(registry.getSession(stream));
        }, true);
    }

    @Test
    void offlineWhileCachePublishesClosesSameCall() throws Exception {
        // Call-ID 已回填，首播确认尚未写入 Redis。
        var cached = registry.getSession(stream);
        registry.remove(stream);
        assertNull(registry.getSession(stream));
        assertEquals(cached.getCallId(), sessions.getByStreamId(stream).getCallId());
        duringOffline(() -> {
            registry.putSession(stream, cached);
            assertEquals(1, registry.incRef(stream));
            assertEquals(cached, registry.getSession(stream));
        }, true);
    }

    @Test
    void offlineWithConflictingCall() {
        var cache = registry.getSession(stream);
        cache.setCallId(UniqueKeyFactory.callId());
        registry.putSession(stream, cache);
        var before = state();
        try (var zlm = mockStatic(ZlmRestService.class)) {
            offline();
            assertKept(before);
            zlm.verifyNoInteractions();
        }
    }

    @Test
    void offlineInvitingRowClosesSession() {
        assertEquals(1, jdbc.update("UPDATE tb_media_session SET status = ? WHERE id = ?", INVITING, original.getId()));
        assertEquals(ACTIVE, registry.getSession(stream).getStatus());
        try (var zlm = mockStatic(ZlmRestService.class)) {
            offline();
            zlm.verify(() -> ZlmRestService.closeRtpServer(eq("http://A.invalid"), any(), eq(stream)));
        }
        assertClosed("stream_offline");
    }

    private void offline() {
        listener.onStreamOffline(new StreamOfflineEvent(stream, "A", "stream_offline", "rtp"));
    }

    private void duringOffline(Runnable change) throws Exception {
        duringOffline(change, false);
    }

    private void duringOffline(Runnable change, boolean expectClose) throws Exception {
        var waiting = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        // 只暂停旧回调的第一次建流锁请求，其他线程仍用真实 Redis 锁完成回收和重播。
        doAnswer(invocation -> {
            waiting.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).doCallRealMethod().when(locks).tryLock(eq(streamLock), anyString(), anyInt(), anyInt());
        var rtpClosed = new AtomicBoolean();
        var worker = new FutureTask<Void>(() -> {
            try (var zlm = mockStatic(ZlmRestService.class)) {
                zlm.when(() -> ZlmRestService.closeRtpServer(any(), any(), eq(stream))).thenAnswer(invocation -> {
                    rtpClosed.set(true);
                    return null;
                });
                offline();
            }
            return null;
        });
        new Thread(worker, "offline-callback").start();
        State reopened;
        try {
            assertTrue(waiting.await(5, TimeUnit.SECONDS), "旧回调未进入建流锁");
            change.run();
            reopened = expectClose ? null : state();
        } finally {
            resume.countDown();
            worker.get(10, TimeUnit.SECONDS);
        }
        if (expectClose) {
            assertAll(() -> assertClosed("stream_offline"), () -> assertTrue(rtpClosed.get(), "原会话 RTP 端口未关闭"));
        } else {
            assertAll(() -> assertKept(reopened), () -> assertFalse(rtpClosed.get(), "旧回调关闭了当前 RTP 端口"));
        }
    }

    @Test
    void gcThread() throws Exception {
        duringProbe(() -> restart("B"));
    }

    @Test
    void gcSame() throws Exception {
        duringProbe(() -> restart("A"));
    }

    private void restart(String server) {
        try (var ignored = mockStatic(ZlmRestService.class)) {
            player.closeStream(stream);
        }
        assertClosed();
        clearInvocations(protocol, commands, events);
        var current = start(server);
        assertNotEquals(original.getId(), current.getId());
        assertNotEquals(original.getCallId(), current.getCallId());
    }

    @Test
    void replacedRowKeepsSession() throws Exception {
        duringProbe(this::replaceRow);
    }

    private void replaceRow() {
        var row = sessions.getByStreamId(stream);
        assertTrue(sessions.deleteOne(row));
        row.setId(null);
        assertNotEquals(original.getId(), sessions.add(row));
    }

    @Test
    void changedCallKeepsSession() throws Exception {
        duringProbe(this::replaceCall);
    }

    private void replaceCall() {
        var cache = registry.getSession(stream);
        cache.setCallId(UniqueKeyFactory.callId());
        assertNotEquals(original.getCallId(), cache.getCallId());
        // #369 只允许回填 INVITING 占位行。这里只替换原 ACTIVE 行的 Call-ID。
        assertEquals(1, jdbc.update("""
            UPDATE tb_media_session SET call_id = ?
            WHERE id = ? AND stream_id = ? AND node_server_id = ? AND call_id = ? AND status = ?
            """, cache.getCallId(), original.getId(), stream, original.getNodeServerId(), original.getCallId(), ACTIVE));
        registry.putSession(stream, cache);
        var row = sessions.getByStreamId(stream);
        assertEquals(cache.getCallId(), row.getCallId());
        assertEquals(original.getId(), row.getId());
        assertEquals(original.getNodeServerId(), row.getNodeServerId());
        assertEquals(ACTIVE, row.getStatus());
        assertEquals(cache, registry.getSession(stream));
        assertEquals(cache.getCallId(), controller.get(stream).getData().getCallId());
        assertEquals(1, registry.getRef(stream));
    }

    @Test
    void changedNodeKeepsSession() throws Exception {
        duringProbe(() -> {
            var update = new MediaSessionDTO();
            update.setNodeServerId("B");
            sessions.updateById(original.getId(), update);
            var cache = registry.getSession(stream);
            cache.setNodeServerId("B");
            registry.putSession(stream, cache);
            assertEquals("B", sessions.getByStreamId(stream).getNodeServerId());
        });
    }

    @Test
    void inactiveRowSkipsClose() throws Exception {
        duringProbe(() -> {
            sessions.forceClose(original.getId());
            assertEquals(CLOSED, sessions.getByStreamId(stream).getStatus());
        });
    }

    @Test
    void missingRowSkipsClose() throws Exception {
        duringProbe(() -> {
            assertTrue(sessions.deleteOne(original));
            assertNull(sessions.getByStreamId(stream));
        });
    }

    @Test
    void conflictingCacheKeepsSession() throws Exception {
        duringProbe(() -> {
            var cache = registry.getSession(stream);
            cache.setCallId(UniqueKeyFactory.callId());
            registry.putSession(stream, cache);
            assertNotEquals(original.getCallId(), registry.getSession(stream).getCallId());
        });
    }

    private void duringProbe(Runnable change) throws Exception {
        age();
        var queried = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var worker = new FutureTask<Void>(() -> {
            probe(false, () -> {
                queried.countDown();
                assertTrue(resume.await(15, TimeUnit.SECONDS), "等待重播超时");
            });
            return null;
        });
        new Thread(worker, "reconcile-probe").start();
        State beforeReply;
        try {
            assertTrue(queried.await(10, TimeUnit.SECONDS), "未命中 A 探活");
            change.run();
            beforeReply = state();
        } finally {
            resume.countDown();
            worker.get(10, TimeUnit.SECONDS);
        }
        assertKept(beforeReply);
    }

    @Test
    void gcDead() {
        age();
        doAnswer(invocation -> {
            assertFalse(locks.lock(streamLock, locks.generateLockValue(), 1), "终止时应持有建流锁");
            assertFalse(locks.lock(closeLock, locks.generateLockValue(), 1), "终止时应持有关流锁");
            return invocation.callRealMethod();
        }).when(protocol).terminate(any());
        probe(false, null);
        try (var zlm = mockStatic(ZlmRestService.class)) {
            gc.reconcileActiveSessions();
            zlm.verifyNoInteractions();
        }
        assertClosed();
    }

    @Test
    void expiredCacheClosesOriginal() {
        age();
        registry.remove(stream);
        probe(false, null);
        assertClosed();
    }

    @Test
    void gcOnline() {
        age();
        var before = state();
        probe(true, null);
        assertKept(before);
    }

    @Test
    void gcFresh() {
        var before = state();
        try (var zlm = mockStatic(ZlmRestService.class)) {
            gc.reconcileActiveSessions();
            zlm.verifyNoInteractions();
        }
        assertKept(before);
    }

    @Test
    void busyStreamSkipsClose() {
        retryAfterUnlock(streamLock);
    }

    @Test
    void busyCloseSkipsClose() {
        retryAfterUnlock(closeLock);
    }

    private void retryAfterUnlock(String key) {
        age();
        var before = state();
        String token = locks.generateLockValue();
        assertTrue(locks.lock(key, token, 20));
        try {
            probe(false, null);
            assertKept(before);
        } finally {
            assertTrue(locks.unLock(key, token));
        }
        probe(false, null);
        assertClosed();
    }

    private void age() {
        String old = LocalDateTime.now().minusMinutes(2).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertEquals(1, jdbc.update("UPDATE tb_media_session SET create_time = ? WHERE id = ?", old, original.getId()));
    }

    private void probe(boolean online, Executable onQuery) {
        var node = nodes.getAvailableNode("A");
        var params = gc.buildMediaOnlineParams(stream);
        try (var zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.isMediaOnline(node.getHost(), node.getSecret(), params))
                .thenAnswer(invocation -> {
                    if (onQuery != null) onQuery.execute();
                    var status = new MediaOnlineStatus();
                    status.setCode(0);
                    status.setOnline(online);
                    return status;
                });
            gc.reconcileActiveSessions();
            zlm.verify(() -> ZlmRestService.isMediaOnline(node.getHost(), node.getSecret(), params));
        }
    }

    private record State(MediaSessionDTO row, LiveSessionInfo cache, LivePlayVO detail, long refs, boolean pending) {}

    private State state() {
        return new State(sessions.getByStreamId(stream), registry.getSession(stream), controller.get(stream).getData(),
            registry.getRef(stream), Boolean.TRUE.equals(redis.hasKey(pending)));
    }

    private void assertKept(State before) {
        assertAll(
            () -> assertEquals(before.row(), sessions.getByStreamId(stream)),
            () -> assertEquals(before.cache(), registry.getSession(stream)),
            () -> assertEquals(before.detail(), controller.get(stream).getData()),
            () -> assertEquals(before.refs(), registry.getRef(stream)),
            () -> assertEquals(before.pending(), redis.hasKey(pending)),
            () -> verify(protocol, never()).terminate(any()),
            () -> verify(commands, never()).sendBye(any()),
            () -> verify(events, never()).publish(argThat(e -> "live.closed".equals(e.getTopic()))));
    }

    private void assertClosed() {
        assertClosed("idle_gc");
    }

    private void assertClosed(String reason) {
        var row = sessions.getByStreamId(stream);
        assertEquals(original.getId(), row.getId());
        assertEquals(original.getCallId(), row.getCallId());
        assertEquals(CLOSED, row.getStatus());
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
        assertFalse(redis.hasKey(pending));
        var error = assertThrows(ServiceException.class, () -> player.getLive(stream));
        var detail = controller.get(stream);
        assertEquals(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND.getCode(), detail.getCode());
        assertNull(detail.getData());
        assertEquals(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND.getCode(), error.getCode());
        verify(protocol).terminate(any());
        verify(commands).sendBye(original.getCallId());
        verify(commands).sendBye(any());
        verify(events).publish(new SseEvent("live.closed", Map.of("streamId", stream, "reason", reason)));
        verify(events).publish(any());
    }
}
