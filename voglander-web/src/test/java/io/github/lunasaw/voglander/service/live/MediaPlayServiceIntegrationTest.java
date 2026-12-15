package io.github.lunasaw.voglander.service.live;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.luna.common.dto.ResultDTOUtils;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.common.enums.DeviceProtocolEnum;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerResult;
import io.github.lunasaw.zlm.entity.rtp.RtpInfoResult;
import io.github.lunasaw.zlm.node.service.NodeService;
import io.github.lunasaw.voglander.test.util.ServiceAvailabilityChecker;

/**
 * MediaPlayService 集成测试（首播、复用、停流、getLive、keepAlive）。
 * 依赖真实 Redis；ZLM / NodeService / GB28181 命令均通过 mock 隔离。
 */
@Execution(ExecutionMode.SAME_THREAD) // 同一隔离库内按顺序重放固定的设备和通道标识
public class MediaPlayServiceIntegrationTest extends BaseAsyncTest {

    private static final String DEVICE_ID  = "dev-mps-test";
    private static final String CHANNEL_ID = "ch-mps-test";
    private static final String STREAM_ID  = "gb_live_" + DEVICE_ID + "_" + CHANNEL_ID;

    @Autowired
    private MediaPlayService         mediaPlayService;
    @Autowired
    private LiveStreamRegistry       liveStreamRegistry;
    @Autowired
    private DeviceManager            deviceManager;
    @Autowired
    private DeviceChannelManager     deviceChannelManager;
    @Autowired
    private MediaSessionManager      mediaSessionManager;
    @Autowired
    private RedisConnectionFactory   connectionFactory;

    @MockitoBean
    private NodeService              nodeService;
    @MockitoBean
    private VoglanderServerMediaCommand voglanderServerMediaCommand;

    // 只清理本用例成功创建的数据。即使初始化中途失败，也按相反顺序逐项清理。
    private final Deque<Executable> cleanup = new ArrayDeque<>();

    @BeforeEach
    public void checkRedis() {
        boolean available;
        try (var connection = connectionFactory.getConnection()) {
            available = "PONG".equals(connection.ping());
        } catch (Exception e) {
            available = false;
        }
        ServiceAvailabilityChecker.requireAvailable(available, "Redis 不可用");
        assertNull(liveStreamRegistry.getSession(STREAM_ID));
        assertEquals(0, liveStreamRegistry.getRef(STREAM_ID));
        cleanup.push(() -> liveStreamRegistry.remove(STREAM_ID));
    }

    private LiveStartDTO prepareLiveRequest() {
        // 首播和复用都要通过真实的设备、通道关联校验。只新增，避免覆盖已有数据。
        assertNull(mediaSessionManager.getByStreamId(STREAM_ID));
        DeviceDTO device = new DeviceDTO();
        device.setDeviceId(DEVICE_ID);
        device.setType(DeviceProtocolEnum.GB28181.getType());
        device.setIp("127.0.0.1");
        device.setPort(5060);
        device.setServerIp("127.0.0.1");
        device.setName("mps-test-device");
        device.setStatus(DeviceConstant.Status.ONLINE);
        deviceManager.add(device);
        cleanup.push(() -> assertTrue(deviceManager.deleteDevice(DEVICE_ID)));

        DeviceChannelDTO channel = new DeviceChannelDTO();
        channel.setDeviceId(DEVICE_ID);
        channel.setChannelId(CHANNEL_ID);
        channel.setStatus(DeviceConstant.Status.ONLINE);
        deviceChannelManager.add(channel);
        cleanup.push(() -> assertTrue(deviceChannelManager.deleteDeviceChannel(DEVICE_ID, CHANNEL_ID)));

        MediaSessionDTO session = new MediaSessionDTO();
        session.setStreamId(STREAM_ID);
        cleanup.push(() -> assertTrue(mediaSessionManager.deleteOne(session)));

        LiveStartDTO req = new LiveStartDTO();
        req.setDeviceId(DEVICE_ID);
        req.setChannelId(CHANNEL_ID);
        return req;
    }

    @AfterEach
    public void cleanup() {
        assertAll(cleanup);
    }

    @Test
    public void testStartLive_FirstPlay_CreatesActiveSession() {
        LiveStartDTO req = prepareLiveRequest();
        ZlmNode mockNode = new ZlmNode();
        mockNode.setServerId("zlm-test");
        mockNode.setHost("http://127.0.0.1:9092");
        mockNode.setSecret("test-secret");
        when(nodeService.selectNode()).thenReturn(mockNode);

        OpenRtpServerResult rtpResult = new OpenRtpServerResult();
        rtpResult.setCode("0");
        rtpResult.setPort("40000");

        PlayUrl playUrl = new PlayUrl();
        playUrl.setHttpFlv("http://127.0.0.1:8080/rtp/" + STREAM_ID + ".flv");
        ServerResponse<PlayUrl> playResp = ServerResponse.success(playUrl);

        when(voglanderServerMediaCommand.inviteRealTimePlayWithCallId(
            eq(DEVICE_ID), eq(CHANNEL_ID), any(), eq(40000), any()))
            .thenAnswer(inv -> {
                // 模拟 ZLM on_stream_changed 延迟触发 future 完成
                CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS)
                    .execute(() -> liveStreamRegistry.completeFuture(STREAM_ID));
                return ResultDTOUtils.success("call-" + STREAM_ID);
            });

        try (MockedStatic<ZlmRestService> zlmMock = mockStatic(ZlmRestService.class)) {
            zlmMock.when(() -> ZlmRestService.openRtpServer(any(), any(), any(OpenRtpServerReq.class)))
                .thenReturn(rtpResult);
            zlmMock.when(() -> ZlmRestService.getRtpInfo(any(), any(), eq(STREAM_ID))).thenReturn(new RtpInfoResult());
            zlmMock.when(() -> ZlmRestService.getMediaList(any(), any(), any(MediaReq.class)))
                .thenReturn(ServerResponse.success(null));
            zlmMock.when(() -> ZlmRestService.getPlaybackUrls(any(), any(), any(MediaReq.class)))
                .thenReturn(playResp);

            LivePlayDTO result = mediaPlayService.startLive(req);

            assertActiveSession(result, "call-" + STREAM_ID, 1);
            assertNotNull(result.getPlayUrls());
            assertEquals(playUrl.getHttpFlv(), result.getPlayUrls().getHttpFlv());
            verify(nodeService).selectNode();
            verify(voglanderServerMediaCommand).inviteRealTimePlayWithCallId(any(), any(), any(), any(), any());
            zlmMock.verify(() -> ZlmRestService.openRtpServer(any(), any(), any(OpenRtpServerReq.class)));
        }
    }

    @Test
    public void testStartLive_Reuse_IncrementsRefCount() {
        LiveStartDTO req = prepareLiveRequest();
        // 预置 ACTIVE 会话（跳过首播路径）
        LiveSessionInfo info = new LiveSessionInfo();
        info.setStatus(MediaSessionConstant.Status.ACTIVE);
        info.setCallId("call-reuse");
        info.setNodeServerId("zlm-test");
        info.setPlayUrlsJson("{\"httpFlv\":\"http://x/live.flv\"}");
        liveStreamRegistry.putSession(STREAM_ID, info);
        assertEquals(1, liveStreamRegistry.incRef(STREAM_ID));

        assertActiveSession(mediaPlayService.startLive(req), info.getCallId(), 2);
        assertActiveSession(mediaPlayService.startLive(req), info.getCallId(), 3);

        // NodeService 和 INVITE 未被调用
        verify(nodeService, never()).selectNode();
        verify(voglanderServerMediaCommand, never()).inviteRealTimePlayWithCallId(any(), any(), any(), any(), any());
    }

    private void assertActiveSession(LivePlayDTO result, String callId, long refCount) {
        assertNotNull(result);
        assertEquals(STREAM_ID, result.getStreamId());
        assertEquals(MediaSessionConstant.Status.ACTIVE, result.getStatus());
        assertEquals(callId, result.getCallId());
        assertEquals(refCount, result.getRefCount());

        LiveSessionInfo stored = liveStreamRegistry.getSession(STREAM_ID);
        assertNotNull(stored);
        assertEquals(MediaSessionConstant.Status.ACTIVE, stored.getStatus());
        assertEquals(callId, stored.getCallId());
        assertEquals("zlm-test", stored.getNodeServerId());
        assertEquals(refCount, liveStreamRegistry.getRef(STREAM_ID));
    }

    @Test
    public void testStopLive_DecrementsRefCount() {
        LiveSessionInfo info = new LiveSessionInfo();
        info.setStatus(MediaSessionConstant.Status.ACTIVE);
        liveStreamRegistry.putSession(STREAM_ID, info);
        liveStreamRegistry.incRef(STREAM_ID);
        liveStreamRegistry.incRef(STREAM_ID); // ref=2
        // 引用归零会留下延迟关流标记，先取消标记，再由通用清理移除会话和计数。
        cleanup.push(() -> mediaPlayService.keepAlive(STREAM_ID));

        boolean r1 = mediaPlayService.stopLive(STREAM_ID);
        assertTrue(r1);
        assertEquals(1, liveStreamRegistry.getRef(STREAM_ID), "stop 1 → ref=1");

        boolean r2 = mediaPlayService.stopLive(STREAM_ID);
        assertTrue(r2);
        assertEquals(0, liveStreamRegistry.getRef(STREAM_ID), "stop 2 → ref=0");
    }

    @Test
    public void testGetLive_NotFound_Throws() {
        ServiceException ex = assertThrows(ServiceException.class,
            () -> mediaPlayService.getLive(STREAM_ID));
        assertEquals(ServiceExceptionEnum.LIVE_STREAM_NOT_FOUND.getCode(), ex.getCode());
    }

    @Test
    public void testGetLive_Found_ReturnsDTO() {
        LiveSessionInfo info = new LiveSessionInfo();
        info.setStatus(MediaSessionConstant.Status.ACTIVE);
        info.setCallId("call-get");
        liveStreamRegistry.putSession(STREAM_ID, info);

        LivePlayDTO dto = mediaPlayService.getLive(STREAM_ID);
        assertEquals(STREAM_ID, dto.getStreamId());
        assertEquals("call-get", dto.getCallId());
    }

    @Test
    public void testKeepAlive_DoesNotThrow() {
        LiveSessionInfo info = new LiveSessionInfo();
        info.setStatus(MediaSessionConstant.Status.ACTIVE);
        liveStreamRegistry.putSession(STREAM_ID, info);

        assertDoesNotThrow(() -> mediaPlayService.keepAlive(STREAM_ID));
    }
}
