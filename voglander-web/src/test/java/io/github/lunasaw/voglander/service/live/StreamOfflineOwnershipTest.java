package io.github.lunasaw.voglander.service.live;

import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.ACTIVE;
import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.CLOSED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.event.NodeExitedEvent;
import io.github.lunasaw.voglander.common.event.StreamOfflineEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.impl.VoglanderZlmHookServiceImpl;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.StreamProxyDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.manager.StreamProxyManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishContext;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.live.protocol.MediaTerminateContext;
import io.github.lunasaw.voglander.service.live.protocol.impl.Gb28181MediaProtocolHandler;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.hook.param.OnRtpServerTimeoutHookParam;
import io.github.lunasaw.zlm.hook.param.OnStreamChangedHookParam;
import io.github.lunasaw.zlm.hook.param.OnStreamNoneReaderHookParam;
import io.github.lunasaw.zlm.hook.param.OnStreamNotFoundHookParam;
import io.github.lunasaw.zlm.node.service.NodeService;

/** #343、#356 同名流下线时的节点和应用归属。真实会话表、Redis 注册表与锁，隔离外部设备和媒体服务。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
@Execution(ExecutionMode.SAME_THREAD)
@RecordApplicationEvents
@TestPropertySource(properties = "live.none-reader.grace-sec=0")
class StreamOfflineOwnershipTest extends BaseAsyncTest {

    @Autowired private MediaPlayService player;
    @Autowired private LiveStreamEventListener listener;
    @Autowired private VoglanderZlmHookServiceImpl hooks;
    @Autowired private MediaSessionManager sessions;
    @Autowired private StreamProxyManager proxies;
    @Autowired private Gb28181MediaProtocolHandler gb;
    @Autowired private LiveStreamRegistry registry;
    @Autowired private StringRedisTemplate stringRedisTemplate;
    @Autowired private ApplicationEvents events;
    @MockitoSpyBean private RedisLockUtil locks;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoBean private VoglanderServerMediaCommand command;
    @MockitoBean private SseEventBus bus;
    @MockitoBean private CloudRecordingService recording;
    @MockitoBean private RegionalMediaAdmissions regional;

    private final MediaProtocolHandler protocol = mock(MediaProtocolHandler.class);
    private final String device = "dev-343-" + UUID.randomUUID();
    private final String stream = "gb_live_" + device + "_ch";
    private final String pending = "live:pending_close:" + stream;

    @BeforeEach
    void startOnA() {
        ZlmNode a = new ZlmNode();
        ZlmNode b = new ZlmNode();
        a.setServerId("A");
        a.setHost("http://a.invalid");
        b.setServerId("B");
        when(nodes.selectNode()).thenReturn(a, b);
        when(nodes.getAvailableNode("A")).thenReturn(a);
        when(nodes.getAvailableNode("B")).thenReturn(b);
        when(channels.getDtoByDeviceId(device, "ch")).thenReturn(new DeviceChannelDTO());
        when(router.resolveForDevice(device)).thenReturn(protocol);
        when(protocol.establish(any())).thenAnswer(invocation -> {
            MediaEstablishContext context = invocation.getArgument(0);
            registry.completeFuture(context.getStreamId());
            return MediaEstablishResult.success(device + "-" + context.getNode().getServerId(), "127.0.0.1", 40000);
        });
        play("A");
    }

    private void play(String node) {
        LiveStartDTO request = new LiveStartDTO();
        request.setDeviceId(device);
        request.setChannelId("ch");
        try (var ignored = mockStatic(ZlmRestService.class)) {
            var started = player.startLive(request);
            assertEquals(stream, started.getStreamId());
            assertEquals(device + "-" + node, started.getCallId());
            assertNotNull(sessions.onInviteOk(started.getCallId()));
        }
        assertActive(node, 1);
    }

    private void switchToB() {
        listener.onNodeExited(new NodeExitedEvent("A"));
        assertEquals(CLOSED, sessions.getByStreamId(stream).getStatus());
        assertNull(registry.getSession(stream));
        play("B");
        clearInvocations(bus, recording, regional, protocol);
    }

    @AfterEach
    void cleanup() {
        registry.remove(stream);
        stringRedisTemplate.delete(pending);
        var row = sessions.getByStreamId(stream);
        if (row != null) assertTrue(sessions.deleteOne(row));
    }

    private void offline(String node) {
        offline(node, "rtp");
    }

    private void offline(String node, String app) {
        var param = new OnStreamChangedHookParam();
        param.setApp(app);
        param.setStream(stream);
        param.setRegist(false);
        param.setMediaServerId(node);
        hooks.onStreamChanged(param, null);
    }

    private void noneReader(String node) {
        noneReader(node, "rtp");
    }

    private void noneReader(String node, String app) {
        var param = new OnStreamNoneReaderHookParam();
        param.setApp(app);
        param.setStream(stream);
        param.setMediaServerId(node);
        var result = hooks.onStreamNoneReader(param, null);
        assertEquals(0, result.getCode());
        assertTrue(result.isClose());
    }

    private void assertActive(String node, long refs) {
        var row = sessions.getByStreamId(stream);
        var cache = registry.getSession(stream);
        assertAll(
            () -> assertEquals(node, row.getNodeServerId()),
            () -> assertEquals(device + "-" + node, row.getCallId()),
            () -> assertEquals(ACTIVE, row.getStatus()),
            () -> assertNotNull(cache),
            () -> assertEquals(refs, registry.getRef(stream)));
        assertEquals(node, cache.getNodeServerId());
        assertEquals(row.getCallId(), cache.getCallId());
        assertEquals(ACTIVE, cache.getStatus());
    }

    private void assertClosed(String reason) {
        var termination = ArgumentCaptor.forClass(MediaTerminateContext.class);
        verify(protocol).terminate(termination.capture());
        assertEquals("B", termination.getValue().getNode().getServerId());
        assertEquals(stream, termination.getValue().getStreamId());
        assertEquals(device + "-B", termination.getValue().getCallId());
        assertEquals(reason, termination.getValue().getReason());
        assertClosedState("B", reason);
    }

    private void assertClosedState(String node, String reason) {
        var row = sessions.getByStreamId(stream);
        assertEquals(CLOSED, row.getStatus());
        assertEquals(device + "-" + node, row.getCallId());
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
        assertFalse(stringRedisTemplate.hasKey(pending));
        var missing = assertThrows(ServiceException.class, () -> player.getLive(stream));
        assertEquals(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND.getCode(), missing.getCode());
        verify(recording).stop(node, stream);
        verify(regional).release(stream);
        var closed = ArgumentCaptor.forClass(SseEvent.class);
        verify(bus).publish(closed.capture());
        assertEquals("live.closed", closed.getValue().getTopic());
        assertEquals(Map.of("streamId", stream, "reason", reason), closed.getValue().getData());
    }

    private void assertLiveUnchanged(Runnable callback) {
        var row = sessions.getByStreamId(stream);
        var cached = registry.getSession(stream);
        var detail = player.getLive(stream);
        var pendingValue = stringRedisTemplate.opsForValue().get(pending);
        events.clear();
        clearInvocations(protocol, recording, regional, command, bus);

        callback.run();

        assertAll(
            () -> assertEquals(1, events.stream(StreamOfflineEvent.class).filter(e -> stream.equals(e.getStreamId())).count()),
            () -> assertEquals(row, sessions.getByStreamId(stream)),
            () -> assertEquals(cached, registry.getSession(stream)),
            () -> assertEquals(detail.getRefCount(), registry.getRef(stream)),
            () -> assertEquals(detail, player.getLive(stream)),
            () -> assertEquals(pendingValue, stringRedisTemplate.opsForValue().get(pending)),
            () -> verifyNoInteractions(protocol, recording, regional, command, bus));
    }

    @Test
    void onlyMatchingAppAndNodeTerminateLive() {
        // 建流用替身，关流走真实 GB 处理器，截获媒体及信令发送。
        when(router.resolveForDevice(device)).thenReturn(gb);
        try (var media = mockStatic(ZlmRestService.class)) {
            assertLiveUnchanged(() -> offline("A", "proxy"));
            assertLiveUnchanged(() -> offline("B", "rtp"));
            media.verifyNoInteractions();

            offline("A", "rtp");
            media.verify(() -> ZlmRestService.closeRtpServer(eq("http://a.invalid"), any(), eq(stream)));
            verify(command).sendBye(device + "-A");
            verifyNoMoreInteractions(command);
            assertClosedState("A", "stream_offline");
        }
    }

    @Test
    void otherAppOfflineUpdatesProxyOnly() {
        var proxy = new StreamProxyDTO();
        proxy.setApp("proxy");
        proxy.setStream(stream);
        proxy.setServerId("A");
        proxy.setUrl("rtsp://camera.invalid/source");
        proxy.setOnlineStatus(1);
        Long id = proxies.createStreamProxy(proxy);
        try {
            assertEquals(1, proxies.getById(id).getOnlineStatus());
            assertLiveUnchanged(() -> offline("A", "proxy"));
            assertEquals(0, proxies.getById(id).getOnlineStatus());
        } finally {
            assertTrue(proxies.deleteStreamProxyById(id, "清理同名代理"));
        }
    }

    @Test
    void otherAppNoneReaderKeepsPendingLive() {
        switchToB();
        player.stopLive(stream);
        assertActive("B", 0);
        assertTrue(stringRedisTemplate.hasKey(pending));
        assertLiveUnchanged(() -> noneReader("B", "proxy"));
        noneReader("B");
        assertClosed("none_reader");
    }

    @Test
    void otherAppNotFoundKeepsLive() {
        switchToB();
        var param = new OnStreamNotFoundHookParam();
        param.setStream(stream);
        param.setMediaServerId("B");
        param.setApp("live");
        assertLiveUnchanged(() -> hooks.onStreamNotFound(param, null));
        param.setApp("rtp");
        hooks.onStreamNotFound(param, null);
        assertClosed("stream_offline");
    }

    @Test
    void rtpTimeoutWithoutAppChecksNode() {
        switchToB();
        var param = new OnRtpServerTimeoutHookParam();
        param.setStreamId(stream);
        param.setMediaServerId("A");
        assertLiveUnchanged(() -> hooks.onRtpServerTimeout(param, null));
        param.setMediaServerId("B");
        hooks.onRtpServerTimeout(param, null);
        assertClosed("stream_offline");
    }

    @Test
    void lateOfflineKeepsReplacement() {
        switchToB();
        offline("A");
        assertEquals(1, events.stream(StreamOfflineEvent.class).filter(e -> stream.equals(e.getStreamId())).count());
        assertAll(() -> assertActive("B", 1), () -> verifyNoInteractions(protocol, recording, regional, bus));
    }

    @Test
    void lateNoneReaderKeepsPendingReplacement() {
        switchToB();
        player.stopLive(stream);
        assertTrue(stringRedisTemplate.hasKey(pending));
        clearInvocations(recording);
        noneReader("A");
        assertTrue(events.stream(StreamOfflineEvent.class).anyMatch(e -> stream.equals(e.getStreamId())
            && "A".equals(e.getServerId()) && "none_reader".equals(e.getReason())));
        assertActive("B", 0);
        assertTrue(stringRedisTemplate.hasKey(pending));
        verifyNoInteractions(protocol, recording, regional, bus);
    }

    @Test
    void currentOfflineClosesOnlyReplacement() {
        switchToB();
        AtomicBoolean lockAcquired = new AtomicBoolean();
        doAnswer(invocation -> {
            // 在协议终止处尝试抢占建流锁，避免校验通过后另一节点替换同名流。
            String token = locks.generateLockValue();
            if (Boolean.TRUE.equals(locks.lock("live:lock:" + stream, token, 5))) {
                locks.unLock("live:lock:" + stream, token);
                lockAcquired.set(true);
            }
            return null;
        }).when(protocol).terminate(any());
        offline("B");
        assertFalse(lockAcquired.get(), "关流期间仍允许其他节点建流");
        offline("B");
        assertClosed("stream_offline");
    }

    @Test
    void currentNoneReaderClosesReplacement() {
        switchToB();
        player.stopLive(stream);
        assertTrue(stringRedisTemplate.hasKey(pending));
        noneReader("B");
        assertClosed("none_reader");
    }

    @Test
    void switchBeforeLockRechecksTarget() throws Exception {
        var paused = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(invocation -> {
            paused.countDown();
            assertTrue(resume.await(10, TimeUnit.SECONDS));
            return invocation.callRealMethod();
        }).doCallRealMethod().when(locks).lock(endsWith(":" + stream), anyString(), anyInt());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var callback = executor.submit(() -> listener.onStreamOffline(new StreamOfflineEvent(stream, "A")));
            assertTrue(paused.await(5, TimeUnit.SECONDS));
            switchToB();
            resume.countDown();
            callback.get(5, TimeUnit.SECONDS);
            assertActive("B", 1);
            verifyNoInteractions(protocol, recording, regional, bus);
        } finally {
            resume.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void redisOnlySessionChecksOwner() {
        switchToB();
        assertTrue(sessions.deleteOne(sessions.getByStreamId(stream)));
        assertNull(sessions.getByStreamId(stream));
        offline("A");
        assertNotNull(registry.getSession(stream));
        assertEquals(device + "-B", registry.getSession(stream).getCallId());
        assertEquals(1, registry.getRef(stream));
        verifyNoInteractions(protocol, recording, regional, bus);
        offline("B");
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
        verify(protocol, never()).terminate(any());
        verify(regional).release(stream);
        verify(bus).publish(any());
    }

    @Test
    void conflictingOwnersPreventTeardown() {
        LiveSessionInfo old = registry.getSession(stream);
        switchToB();
        registry.putSession(stream, old);
        offline("B");
        offline("A");
        assertEquals(ACTIVE, sessions.getByStreamId(stream).getStatus());
        assertEquals(device + "-B", sessions.getByStreamId(stream).getCallId());
        assertEquals(old, registry.getSession(stream));
        assertEquals(1, registry.getRef(stream));
        verifyNoInteractions(protocol, recording, regional, bus);
    }

    @Test
    void databaseOnlySessionChecksOwner() {
        switchToB();
        registry.remove(stream);
        offline("A");
        assertEquals(ACTIVE, sessions.getByStreamId(stream).getStatus());
        verifyNoInteractions(protocol, recording, regional, bus);
        offline("B");
        assertClosed("stream_offline");
    }

    @Test
    void busyEstablishLockPreventsTeardown() {
        switchToB();
        String key = "live:lock:" + stream;
        String token = locks.generateLockValue();
        assertTrue(locks.lock(key, token, 20));
        try {
            listener.onStreamOffline(new StreamOfflineEvent(stream, "B"));
            assertActive("B", 1);
            verifyNoInteractions(protocol, recording, regional, bus);
        } finally {
            assertTrue(locks.unLock(key, token));
        }
        offline("B");
        assertClosed("stream_offline");
    }

    @Test
    void missingSourceRetainsLegacyClose() {
        switchToB();
        listener.onStreamOffline(new StreamOfflineEvent(stream, null));
        assertClosed("stream_offline");
    }

    @Test
    void lateInviteFailureKeepsClosedSession() {
        switchToB();
        offline("B");
        assertClosed("stream_offline");
        var closed = sessions.getByStreamId(stream);
        String callId = closed.getCallId();

        assertEquals(closed.getId(), sessions.onInviteOk(callId));
        assertEquals(closed, sessions.getByCallId(callId));
        assertEquals(closed.getId(), sessions.onAck(callId));
        assertEquals(closed, sessions.getByCallId(callId));
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(closed.getId(), sessions.onInviteFailure(callId, 408));
            assertEquals(closed, sessions.getByStreamId(stream));
        }
        assertClosed("stream_offline");
    }

    @Test
    void blankSourceRetainsLegacyClose() {
        switchToB();
        listener.onStreamOffline(new StreamOfflineEvent(stream, "  ", "none_reader"));
        assertClosed("none_reader");
    }
}
