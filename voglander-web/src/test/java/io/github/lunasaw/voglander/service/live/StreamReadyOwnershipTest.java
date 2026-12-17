package io.github.lunasaw.voglander.service.live;

import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.luna.common.dto.ResultDTOUtils;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.event.NodeExitedEvent;
import io.github.lunasaw.voglander.common.event.StreamReadyEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.impl.VoglanderZlmHookServiceImpl;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.live.protocol.impl.Gb28181MediaProtocolHandler;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.ZlmRtpListeners;
import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import io.github.lunasaw.zlm.entity.rtp.CloseRtpServerResult;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.MediaData;
import io.github.lunasaw.zlm.entity.MediaPlayer;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerResult;
import io.github.lunasaw.zlm.entity.rtp.RtpInfoResult;
import io.github.lunasaw.zlm.hook.param.OnStreamChangedHookParam;
import io.github.lunasaw.zlm.node.service.NodeService;

/** #366 同名流换节点首播。合成回调经过真实 Hook、事件监听器、播放编排、会话表和 Redis。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
@Execution(ExecutionMode.SAME_THREAD)
class StreamReadyOwnershipTest extends BaseAsyncTest {

    @Autowired private MediaPlayService player;
    @Autowired private LiveStreamEventListener listener;
    @Autowired private VoglanderZlmHookServiceImpl hooks;
    @Autowired private Gb28181MediaProtocolHandler handler;
    @Autowired private MediaSessionManager sessions;
    @Autowired private LiveStreamRegistry registry;
    @Autowired private StringRedisTemplate stringRedisTemplate;
    @MockitoBean private ZlmRtpListeners rtpListeners;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoBean private VoglanderServerMediaCommand command;
    @MockitoBean private CloudRecordingService recording;
    @MockitoBean private RegionalMediaAdmissions regional;
    @MockitoBean private SseEventBus bus;
    @MockitoBean(name = "scheduledExecutorService") private ScheduledExecutorService mediaProbeExecutor;

    private final String device = "dev-366-" + UUID.randomUUID();
    private final String stream = "gb_live_" + device + "_ch";
    private final LiveStartDTO request = new LiveStartDTO();
    private MockedStatic<ZlmRestService> zlm;
    private Long firstId;
    private String receivingHost;

    @BeforeEach
    void exitFirstNode() {
        request.setDeviceId(device);
        request.setChannelId("ch");
        when(channels.getDtoByDeviceId(device, "ch")).thenReturn(new DeviceChannelDTO());
        when(nodes.selectNode()).thenReturn(node("A"), node("B"), node("C"));
        when(router.resolveForDevice(device)).thenReturn(handler);
        doAnswer(i -> {
            i.getArgument(0, Runnable.class).run();
            return null;
        }).when(mediaProbeExecutor).execute(any());
        zlm = mockStatic(ZlmRestService.class);
        when(rtpListeners.read(eq("http://B.invalid"), any())).thenReturn(Map.of(stream, 40000));
        var closed = new CloseRtpServerResult();
        closed.setCode("0");
        closed.setHit("1");
        zlm.when(() -> ZlmRestService.closeRtpServer(eq("http://B.invalid"), any(), eq(stream))).thenReturn(closed);
        var dialog = mock(javax.sip.Dialog.class);
        when(dialog.getState()).thenReturn(javax.sip.DialogState.CONFIRMED);
        DialogRegistry.register(device + "-B", dialog);
        doAnswer(invocation -> {
            assertTrue(sessions.confirmEstablishmentDialogEnded(device + "-B"));
            return ResultDTOUtils.success();
        }).when(command).sendBye(device + "-B");
        var rtp = new OpenRtpServerResult();
        rtp.setCode("0");
        rtp.setPort("40000");
        zlm.when(() -> ZlmRestService.openRtpServer(any(), any(), any(OpenRtpServerReq.class))).thenAnswer(i -> {
            receivingHost = null;
            return rtp;
        });
        zlm.when(() -> ZlmRestService.getRtpInfo(any(), any(), eq(stream))).thenAnswer(i -> {
            var info = new RtpInfoResult();
            if (i.getArgument(0, String.class).equals(receivingHost)) {
                info.setExist(true);
                info.setLocalPort(40000);
                info.setLocalIp("127.0.0.1");
                info.setPeerPort(40001);
                info.setPeerIp("127.0.0.1");
            }
            return info;
        });
        zlm.when(() -> ZlmRestService.getMediaList(any(), any(), any(MediaReq.class))).thenAnswer(i -> {
            if (!i.getArgument(0, String.class).equals(receivingHost)) {
                return ServerResponse.success(null);
            }
            var socket = new MediaPlayer();
            socket.setLocalPort(40000);
            socket.setLocalIp("127.0.0.1");
            socket.setPeerPort(40001);
            socket.setPeerIp("127.0.0.1");
            var media = new MediaData();
            media.setOriginType(3);
            media.setOriginSock(socket);
            media.setApp("rtp");
            media.setVhost("__defaultVhost__");
            media.setStream(stream);
            return ServerResponse.success(List.of(media));
        });
        zlm.when(() -> ZlmRestService.getPlaybackUrls(any(), any(), any(MediaReq.class)))
            .thenReturn(ServerResponse.success(new PlayUrl()));

        invite("A", () -> online("A", "rtp"));
        assertStarted("A");
        firstId = sessions.getByStreamId(stream).getId();
        listener.onNodeExited(new NodeExitedEvent("A"));
        assertEquals(CLOSED, sessions.getByStreamId(stream).getStatus());
        assertNoPlayback();
        clearInvocations(bus, command);
        zlm.clearInvocations();
    }

    private ZlmNode node(String serverId) {
        var node = new ZlmNode();
        node.setServerId(serverId);
        node.setHost("http://" + serverId + ".invalid");
        return node;
    }

    @AfterEach
    void cleanup() {
        DialogRegistry.remove(device + "-B");
        if (zlm != null) zlm.close();
        registry.remove(stream);
        stringRedisTemplate.delete("live:pending_close:" + stream);
        var row = sessions.getByStreamId(stream);
        if (row != null) assertTrue(sessions.deleteOne(row));
    }

    private void invite(String serverId, Runnable duringInvite) {
        doAnswer(invocation -> {
            duringInvite.run();
            return ResultDTOUtils.success(device + "-" + serverId);
        }).when(command).inviteRealTimePlayWithCallId(eq(device), eq("ch"), any(), eq(40000), any());
    }

    private void online(String serverId, String app) {
        if (List.of("A", "B", "C").contains(serverId == null ? "" : serverId) && "rtp".equals(app)) {
            receivingHost = node(serverId).getHost();
        }
        var param = new OnStreamChangedHookParam();
        param.setApp(app);
        param.setStream(stream);
        param.setRegist(true);
        param.setMediaServerId(serverId);
        hooks.onStreamChanged(param, null);
    }

    private void assertNoPlayback() {
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
        assertFalse(stringRedisTemplate.hasKey("live:pending_close:" + stream));
    }

    private void assertStarted(String serverId) {
        var result = player.startLive(request);
        assertEquals(stream, result.getStreamId());
        assertEquals(device + "-" + serverId, result.getCallId());
        assertEquals(ACTIVE, result.getStatus());
        var row = sessions.getByStreamId(stream);
        assertNotEquals(firstId, row.getId());
        assertEquals(serverId, row.getNodeServerId());
        assertEquals(result.getCallId(), row.getCallId());
        // 媒体上线不替代信令应答。
        assertEquals(INVITING, row.getStatus());
        assertEquals(row.getId(), sessions.onInviteOk(result.getCallId()));
        assertEquals(ACTIVE, sessions.getByStreamId(stream).getStatus());
        var cache = registry.getSession(stream);
        assertEquals(serverId, cache.getNodeServerId());
        assertEquals(result.getCallId(), cache.getCallId());
        assertEquals(ACTIVE, cache.getStatus());
        assertEquals(40000, cache.getRtpPort());
        assertEquals(1, registry.getRef(stream));
        assertFalse(stringRedisTemplate.hasKey("live:pending_close:" + stream));
        verify(command, never()).sendBye(any());
        zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), any()), never());
        verify(bus).publish(new SseEvent("live.ready", Map.of("streamId", stream)));
        verifyNoMoreInteractions(bus);
    }

    private void assertTimedOutOnB() {
        long start = System.nanoTime();
        var failure = assertThrows(ServiceException.class, () -> player.startLive(request));
        assertEquals(ServiceExceptionEnum.LIVE_NO_RTP.getCode(), failure.getCode());
        assertTrue(System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(14));
        online("B", "rtp");
        var row = sessions.getByStreamId(stream);
        assertNotEquals(firstId, row.getId());
        assertEquals("B", row.getNodeServerId());
        assertEquals(device + "-B", row.getCallId());
        assertEquals(FAILED, row.getStatus());
        assertNoPlayback();
        zlm.verify(() -> ZlmRestService.closeRtpServer(eq("http://B.invalid"), any(), eq(stream)));
        verify(command).sendBye(row.getCallId());
        verify(bus).publish(new SseEvent("live.failed", Map.of("streamId", stream, "reason", "no_rtp")));
        verifyNoMoreInteractions(bus);
    }

    @Test
    void lateNodeAloneTimesOut() {
        invite("B", () -> online("A", "rtp"));
        assertTimedOutOnB();
    }

    @Test
    void otherAppAloneTimesOut() {
        invite("B", () -> online("B", "proxy"));
        assertTimedOutOnB();
    }

    @Test
    void noCallbackTimesOutAndCanReopen() {
        invite("B", () -> {});
        // 超时已决定，但协议清理尚未结束。此时到达的正确来源也不能再发 ready。
        doAnswer(invocation -> {
            online("B", "rtp");
            assertTrue(sessions.confirmEstablishmentDialogEnded(device + "-B"));
            return ResultDTOUtils.success();
        }).when(command).sendBye(device + "-B");
        assertTimedOutOnB();

        clearInvocations(bus, command);
        zlm.clearInvocations();
        invite("C", () -> {
            online("B", "rtp");
            verifyNoInteractions(bus);
            online("C", "rtp");
        });
        assertStarted("C");
    }

    @Test
    void mismatchesPreserveWaiterForCurrentSource() {
        invite("B", () -> {
            online("A", "rtp");
            online("B", "proxy");
            online(null, "rtp");
            online(" ", "rtp");
            listener.onStreamReady(new StreamReadyEvent(stream));
            listener.onStreamReady(new StreamReadyEvent(stream + "-other"));
            var row = sessions.getByStreamId(stream);
            assertEquals("B", row.getNodeServerId());
            assertEquals(INVITING, row.getStatus());
            assertNoPlayback();
            verifyNoInteractions(bus);
            online("B", "rtp");
            online("B", "rtp");
        });
        assertStarted("B");
    }

    @Test
    void currentSourceCompletesDuringEstablish() {
        invite("B", () -> online("B", "rtp"));
        assertStarted("B");
    }
}
