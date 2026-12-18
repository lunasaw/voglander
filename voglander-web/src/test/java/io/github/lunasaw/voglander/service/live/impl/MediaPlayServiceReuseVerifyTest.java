package io.github.lunasaw.voglander.service.live.impl;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry.Snapshot;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.MediaOnlineStatus;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.node.NodeSupplier;
import io.github.lunasaw.zlm.node.service.NodeService;

/**
 * S3.2：复用分支可选探活开关 {@code live.reuse-verify-enabled}。
 * <ul>
 * <li>开关关闭（默认）→ 命中 ACTIVE 缓存直接复用，不向 ZLM 探活。</li>
 * <li>开关开启 + ZLM 查无 → 清缓存落入首播重建（此处用 selectNode=null 触发可断言的早退证明已离开复用分支）。</li>
 * </ul>
 *
 * @author luna
 */
@DisplayName("S3.2 — 复用前可选探活开关")
@ExtendWith(MockitoExtension.class)
class MediaPlayServiceReuseVerifyTest {

    private static final String STREAM_ID = "gb_live_dev1_ch1";
    private static final String SERVER_ID = "zlm-1";

    @Mock
    private NodeService                 nodeService;
    @Mock
    private NodeSupplier                nodeSupplier;
    @Mock
    private MediaSessionManager         mediaSessionManager;
    @Mock
    private LiveStreamRegistry.Establishment          liveStreamRegistry;
    @Mock
    private MediaProtocolRouter         mediaProtocolRouter;
    @Mock
    private RedisLockUtil               redisLockUtil;
    @Mock
    private SseEventBus                 sseEventBus;
    @Mock
    private StringRedisTemplate         stringRedisTemplate;
    @Mock
    private DeviceChannelManager        deviceChannelManager;

    @InjectMocks
    private MediaPlayServiceImpl        service;

    @BeforeEach
    void setUp() {
        when(deviceChannelManager.getDtoByDeviceId("dev1", "ch1")).thenReturn(new DeviceChannelDTO());
    }

    private LiveStartDTO startDto() {
        LiveStartDTO dto = new LiveStartDTO();
        dto.setDeviceId("dev1");
        dto.setChannelId("ch1");
        return dto;
    }

    private LiveSessionInfo activeInfo() {
        LiveSessionInfo info = new LiveSessionInfo();
        info.setNodeServerId(SERVER_ID);
        info.setStatus(MediaSessionConstant.Status.ACTIVE);
        return info;
    }

    private ZlmNode node() {
        ZlmNode n = new ZlmNode();
        n.setServerId(SERVER_ID);
        n.setHost("http://10.0.0.5:9092");
        n.setSecret("sec");
        return n;
    }

    private MediaOnlineStatus online(Boolean v) {
        MediaOnlineStatus st = new MediaOnlineStatus();
        st.setCode(0);
        st.setOnline(v);
        return st;
    }

    @Test
    @DisplayName("开关关闭 → 直接复用，不探活")
    void reuse_verifyDisabled_reusesWithoutProbe() {
        ReflectionTestUtils.setField(service, "reuseVerifyEnabled", false);
        when(redisLockUtil.generateLockValue()).thenReturn("v1");
        when(redisLockUtil.tryLock(any(), any(), any(), any())).thenReturn(true);
        when(liveStreamRegistry.getSnapshot(STREAM_ID)).thenReturn(new Snapshot(activeInfo(), "snapshot"));

        when(liveStreamRegistry.acquire(eq(STREAM_ID), any(), isNull(), eq("v1"), isNull(), anyLong())).thenReturn(2L);
        try (MockedStatic<ZlmRestService> zlm = mockStatic(ZlmRestService.class)) {
            LivePlayDTO result = service.startLive(startDto());
            Assertions.assertEquals(STREAM_ID, result.getStreamId());
            // 复用分支：不应向 ZLM 探活
            zlm.verifyNoInteractions();
        }
        verify(liveStreamRegistry).acquire(eq(STREAM_ID), any(), isNull(), eq("v1"), isNull(), anyLong());
    }

    @Test
    @DisplayName("恢复请求 + ZLM 查无 → 关闭旧对话后重建")
    void reuse_verifyEnabled_deadStream_fallsThroughToRebuild() {
        when(redisLockUtil.generateLockValue()).thenReturn("v1");
        when(redisLockUtil.tryLock(any(), any(), any(), any())).thenReturn(true);
        when(liveStreamRegistry.getSnapshot(STREAM_ID)).thenReturn(new Snapshot(activeInfo(), "snapshot"), new Snapshot(null, null));
        when(redisLockUtil.lock(any(), any(), any())).thenReturn(true);
        when(nodeService.getAvailableNode(SERVER_ID)).thenReturn(node());
        var old = new MediaSessionDTO();
        old.setId(12L);
        old.setDeviceId("dev1");
        old.setNodeServerId(SERVER_ID);
        old.setCallId("old-dialog");
        when(mediaSessionManager.getByStreamId(STREAM_ID)).thenReturn(old);
        var handler = org.mockito.Mockito.mock(MediaProtocolHandler.class);
        when(mediaProtocolRouter.resolveForDevice("dev1")).thenReturn(handler);
        when(nodeService.selectNode()).thenReturn(null);
        // S6.1：故障转移候选为空 → 首播因无节点抛 LIVE_NODE_UNAVAILABLE，证明已落入重建
        when(nodeSupplier.getNodes()).thenReturn(java.util.Collections.emptyList());

        try (MockedStatic<ZlmRestService> zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.isMediaOnline(any(), any(), any(MediaReq.class)))
                .thenReturn(online(false));

            var recovery = startDto();
            recovery.setRecover(true);
            var error = Assertions.assertThrows(ServiceException.class, () -> service.startLive(recovery));
            Assertions.assertEquals(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE.getCode(), error.getCode());
        }
        // 探活判死后清缓存
        verify(liveStreamRegistry).remove(STREAM_ID);
        verify(mediaSessionManager).forceClose(12L);
        verify(handler).terminate(org.mockito.ArgumentMatchers.argThat(
            ctx -> "old-dialog".equals(ctx.getCallId()) && "stale_media".equals(ctx.getReason())));
    }

    @Test
    void recoveryWhenMediaNodeCannotConfirmStatusDoesNotReuseOrClose() {
        when(redisLockUtil.generateLockValue()).thenReturn("v1");
        when(redisLockUtil.tryLock(any(), any(), any(), any())).thenReturn(true);
        when(liveStreamRegistry.getSnapshot(STREAM_ID)).thenReturn(new Snapshot(activeInfo(), "snapshot"));
        when(nodeService.getAvailableNode(SERVER_ID)).thenReturn(node());
        try (MockedStatic<ZlmRestService> zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.isMediaOnline(any(), any(), any(MediaReq.class)))
                .thenThrow(new IllegalStateException("node unreachable"));
            var recovery = startDto();
            recovery.setRecover(true);
            var error = Assertions.assertThrows(ServiceException.class, () -> service.startLive(recovery));
            Assertions.assertEquals(ServiceExceptionEnum.LIVE_NODE_UNAVAILABLE.getCode(), error.getCode());
        }
        verify(liveStreamRegistry, never()).remove(STREAM_ID);
        verify(liveStreamRegistry, never()).acquire(any(), any(), any(), any(), any(), anyLong());
    }
}
