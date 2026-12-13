package io.github.lunasaw.voglander.service.live;

import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.ACTIVE;
import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.CLOSED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishContext;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.live.protocol.impl.Gb28181MediaProtocolHandler;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.node.service.NodeService;

/** #368 合成建流，使用真实 SQLite、Redis、关流编排及 GB 终止处理器，隔离媒体和信令发送。 */
@Execution(ExecutionMode.SAME_THREAD)
class LiveStopIdempotencyIT extends BaseAsyncTest {

    @Autowired private MediaPlayService player;
    @Autowired private LiveSessionGcService gc;
    @Autowired private LiveStreamRegistry registry;
    @Autowired private MediaSessionManager sessions;
    @Autowired private StringRedisTemplate redis;
    @MockitoBean private TaskScheduler scheduler;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoSpyBean private Gb28181MediaProtocolHandler protocol;
    @MockitoBean private VoglanderServerMediaCommand command;
    @MockitoBean private SseEventBus events;

    private final LiveStartDTO request = new LiveStartDTO();
    private final Set<String> streams = new HashSet<>();
    private MockedStatic<ZlmRestService> zlm;

    @BeforeEach
    void setup() {
        zlm = mockStatic(ZlmRestService.class);
        request.setDeviceId("dev-368-" + UUID.randomUUID());
        request.setChannelId("channel");
        when(channels.getDtoByDeviceId(request.getDeviceId(), request.getChannelId())).thenReturn(new DeviceChannelDTO());
        ZlmNode node = new ZlmNode();
        node.setServerId("node");
        when(nodes.selectNode()).thenReturn(node);
        when(nodes.getAvailableNode("node")).thenReturn(node);
        when(router.resolveForDevice(request.getDeviceId())).thenReturn(protocol);
        doAnswer(invocation -> {
            MediaEstablishContext context = invocation.getArgument(0);
            streams.add(context.getStreamId());
            registry.completeFuture(context.getStreamId());
            return MediaEstablishResult.success(UUID.randomUUID().toString(), "127.0.0.1", 40000);
        }).when(protocol).establish(any());
    }

    @AfterEach
    void cleanup() {
        zlm.close();
        for (String stream : streams) {
            registry.remove(stream);
            redis.delete("live:pending_close:" + stream);
            var row = sessions.getByStreamId(stream);
            if (row != null) assertTrue(sessions.deleteOne(row));
        }
    }

    @Test
    void repeatedLiveStopAfterGc() {
        var live = activate(player.startLive(request));
        String stream = live.getStreamId();
        assertEquals(live.getCallId(), player.startLive(request).getCallId());
        assertActive(live, 2, false);
        assertTrue(player.stopLive(stream));
        assertActive(live, 1, false);
        assertTrue(player.stopLive(stream));
        assertActive(live, 0, true);
        verifyNoInteractions(command, events);
        gc.drainPendingClose();
        assertClosedOnce(live, "idle_gc");

        repeatStopAndDrain(live, "idle_gc");
        player.closeStreamFromNode(stream, "node", "stream_offline");
        assertClosedOnce(live, "idle_gc");
    }

    @Test
    void repeatedPlaybackStopIsIsolated() {
        var live = activate(player.startLive(request));
        var a = activate(player.startPlayback(request, "2026-05-30T12:00:00", "2026-05-30T12:11:00"));
        var b = activate(player.startPlayback(request, "2026-05-30T12:00:00", "2026-05-30T12:11:00"));
        assertNotEquals(a.getStreamId(), b.getStreamId());
        assertTrue(player.stopLive(a.getStreamId()));
        assertClosedOnce(a, "playback_stop");
        assertActive(b, 1, false);
        assertActive(live, 1, false);

        repeatStopAndDrain(a, "playback_stop");
        assertActive(b, 1, false);
        assertActive(live, 1, false);
    }

    @Test
    void gcDiscardsResidualKeysForClosedSession() {
        var live = activate(player.startLive(request));
        String stream = live.getStreamId();
        assertTrue(player.stopLive(stream));
        gc.drainPendingClose();
        assertClosedOnce(live, "idle_gc");

        // 旧版本对已关闭会话重复 stop 后可能残留两个键。
        redis.opsForValue().set("live:refcount:" + stream, "0");
        redis.opsForValue().set("live:pending_close:" + stream, "1");
        gc.drainPendingClose();
        assertClosedOnce(live, "idle_gc");
        player.closeStream(stream);
        assertClosedOnce(live, "idle_gc");
    }

    @Test
    void missingCacheDoesNotHideActiveSession() {
        var live = activate(player.startLive(request));
        String stream = live.getStreamId();
        registry.remove(stream);
        assertTrue(player.stopLive(stream));
        assertTrue(redis.hasKey("live:pending_close:" + stream));
        assertEquals(ACTIVE, sessions.getByStreamId(stream).getStatus());
        verifyNoInteractions(command, events);
        gc.drainPendingClose();
        assertClosedOnce(live, "idle_gc");
    }

    private LivePlayDTO activate(LivePlayDTO play) {
        assertNotNull(sessions.onInviteOk(play.getCallId()));
        assertActive(play, 1, false);
        return play;
    }

    private void repeatStopAndDrain(LivePlayDTO play, String reason) {
        String stream = play.getStreamId();
        assertTrue(player.stopLive(stream));
        // 先记录原始键，确保即使 stop 有误也能重放下一轮 GC，核对实际 BYE 和通知次数。
        boolean pending = redis.hasKey("live:pending_close:" + stream);
        boolean ref = redis.hasKey("live:refcount:" + stream);
        gc.drainPendingClose();
        assertAll(() -> assertFalse(pending, "重复停止重建了待回收标记"),
            () -> assertFalse(ref, "重复停止重建了引用键"),
            () -> assertClosedOnce(play, reason));
    }

    private void assertActive(LivePlayDTO play, long refs, boolean pending) {
        String stream = play.getStreamId();
        var row = sessions.getByStreamId(stream);
        var detail = player.getLive(stream);
        assertEquals(ACTIVE, row.getStatus());
        assertEquals(play.getCallId(), row.getCallId());
        assertEquals(ACTIVE, detail.getStatus());
        assertEquals(play.getCallId(), detail.getCallId());
        assertEquals(refs, detail.getRefCount());
        assertEquals(pending, redis.hasKey("live:pending_close:" + stream));
    }

    private void assertClosedOnce(LivePlayDTO play, String reason) {
        String stream = play.getStreamId();
        var row = sessions.getByStreamId(stream);
        assertEquals(CLOSED, row.getStatus());
        assertEquals(play.getCallId(), row.getCallId());
        assertNull(registry.getSession(stream));
        assertFalse(redis.hasKey("live:refcount:" + stream));
        assertFalse(redis.hasKey("live:pending_close:" + stream));
        var missing = assertThrows(ServiceException.class, () -> player.getLive(stream));
        assertEquals(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND.getCode(), missing.getCode());
        assertAll(
            () -> verify(command).sendBye(play.getCallId()),
            () -> zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(stream))),
            () -> verify(events).publish(new SseEvent("live.closed", Map.of("streamId", stream, "reason", reason))),
            () -> verify(events).publish(any()),
            () -> verify(command).sendBye(any()));
    }
}
