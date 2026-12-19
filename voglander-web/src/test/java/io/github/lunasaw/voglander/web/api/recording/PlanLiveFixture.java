package io.github.lunasaw.voglander.web.api.recording;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.live.CaptureReferences.Receipt;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.RedisLiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.impl.MediaPlayServiceImpl;
import io.github.lunasaw.zlm.entity.PlayUrl;
import java.util.HashMap;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/** One pre-existing viewer. Keep the real GB service and replace the registry, lock and session store. */
final class PlanLiveFixture {
    final MediaPlayServiceImpl player = spy(new MediaPlayServiceImpl());
    final CloudRecordingService manual = mock(CloudRecordingService.class);
    final Map<String, Receipt> receipts = new HashMap<>();
    final MediaSessionDTO row = new MediaSessionDTO();
    final LiveSessionInfo info = new LiveSessionInfo();
    int refs = 1;
    String stream;

    interface Observer { void starting() throws Exception; }

    void setup(DeviceChannelManager channels, DeviceChannelDTO channel, Observer observer) {
        var sessions = mock(MediaSessionManager.class);
        var registry = mock(RedisLiveStreamRegistry.class);
        var locks = mock(RedisLockUtil.class);
        stream = "gb_live_" + channel.getDeviceId() + "_" + channel.getChannelId();
        row.setId(88L);
        row.setStreamId(stream);
        row.setDeviceId(channel.getDeviceId());
        row.setChannelId(channel.getChannelId());
        row.setCallId("call");
        row.setSessionType(MediaSessionConstant.Type.PLAY);
        row.setStatus(MediaSessionConstant.Status.ACTIVE);
        row.setNodeServerId("node");
        info.setNodeServerId(row.getNodeServerId());
        info.setCallId(row.getCallId());
        info.setStatus(row.getStatus());
        info.setSessionType(row.getSessionType());
        info.setEstablishmentId("generation");
        var urls = new PlayUrl();
        urls.setRtsp("rtsp://media.invalid/rtp/viewer");
        info.setPlayUrlsJson(JSON.toJSONString(urls));
        when(sessions.getByStreamId(stream)).thenReturn(row);
        when(locks.generateLockValue()).thenReturn("receipt");
        when(locks.tryLock(anyString(), anyString(), anyInt(), anyInt())).thenReturn(true);
        when(registry.getSession(stream)).thenReturn(info);
        when(registry.getSnapshot(stream)).thenAnswer(call -> new LiveStreamRegistry.Snapshot(info, JSON.toJSONString(info)));
        when(registry.acquireCapture(any(), any(), any(), any(), anyLong())).thenAnswer(call -> {
            observer.starting();
            Receipt receipt = call.getArgument(0);
            assertNull(receipts.putIfAbsent(receipt.acquisition(), receipt));
            return (long) ++refs;
        });
        when(registry.findReceipt(eq(stream), anyString())).thenAnswer(call -> receipts.get(call.getArgument(1)));
        when(registry.releaseCapture(any(), any(), any(), anyLong(), anyInt())).thenAnswer(call -> {
            Receipt receipt = call.getArgument(0);
            return receipts.remove(receipt.acquisition(), receipt) ? (long) --refs : -1L;
        });
        setField(player, "deviceChannelManager", channels);
        setField(player, "mediaSessionManager", sessions);
        setField(player, "redisLockUtil", locks);
        setField(player, "stringRedisTemplate", mock(StringRedisTemplate.class));
        setField(player, "liveStreamRegistry", registry);
        setField(player, "cloudRecordingService", manual);
    }
}
