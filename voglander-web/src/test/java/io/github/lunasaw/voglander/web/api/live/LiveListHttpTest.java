package io.github.lunasaw.voglander.web.api.live;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Type;
import io.github.lunasaw.voglander.common.event.StreamOfflineEvent;
import io.github.lunasaw.voglander.common.util.JwtUtils;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.service.live.CloudRecordingService;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.LiveStreamEventListener;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.node.service.NodeService;

/** #367 L5：应用 HTTP、鉴权、SQLite 和 Redis，内部合成建流及下线事件。 */
@DirtiesContext
@Execution(ExecutionMode.SAME_THREAD)
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
class LiveListHttpTest extends BaseAsyncTest {

    // Apifox 468952938、468952936，9147836/vgl-2、9147917/vgl-3、9148021/vgl4-step-3、14、16。
    private static final String LIST = "/api/v1/live/list";
    private static final String BY_DEVICE = "/api/v1/live/list?deviceId={deviceId}";
    private static final String DETAIL = "/api/v1/live/{streamId}";
    private static final String RTSP = "rtsp://127.0.0.1:554/rtp/";

    @TempDir static Path directory;
    @Autowired private JdbcTemplate db;
    @Autowired private TestRestTemplate client;
    @Autowired private MediaSessionManager sessions;
    @Autowired private LiveStreamRegistry registry;
    @Autowired private StringRedisTemplate redis;
    @Autowired private MediaPlayService player;
    @Autowired private LiveStreamEventListener listener;
    @MockitoBean private TaskScheduler scheduler;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoBean private CloudRecordingService recording;

    private final MediaProtocolHandler protocol = mock(MediaProtocolHandler.class);
    private final String device = "device-" + UUID.randomUUID();
    private final String call = "call-" + device;
    private final String stream = "gb_live_" + device + "_channel";
    private final String pending = "live:pending_close:" + stream;
    private final List<String> streams = new ArrayList<>();
    private String token;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.dynamic.datasource.master.url",
            () -> "jdbc:sqlite:" + directory.resolve("live.db") + "?busy_timeout=10000");
        properties.add("server.address", () -> "127.0.0.1");
        properties.add("local.sip.server.enabled", () -> false);
        properties.add("local.sip.client.enabled", () -> false);
    }

    @BeforeEach
    void start() throws Exception {
        String file = db.queryForObject("SELECT file FROM pragma_database_list WHERE name='main'", String.class);
        assertTrue(Files.isSameFile(directory.resolve("live.db"), Path.of(file)));
        token = JwtUtils.generateAccessToken(1L, "admin");
        streams.add(stream);
        LiveStartDTO request = new LiveStartDTO();
        request.setDeviceId(device);
        request.setChannelId("channel");
        when(channels.getDtoByDeviceId(device, request.getChannelId())).thenReturn(new DeviceChannelDTO());
        ZlmNode node = new ZlmNode();
        node.setServerId("local");
        when(nodes.selectNode()).thenReturn(node);
        when(nodes.getAvailableNode("local")).thenReturn(node);
        when(router.resolveForDevice(device)).thenReturn(protocol);
        when(protocol.establish(any())).thenAnswer(invocation -> {
            registry.completeFuture(stream);
            return MediaEstablishResult.success(call, "127.0.0.1", 40000);
        });
        PlayUrl urls = new PlayUrl();
        urls.setRtsp(RTSP + stream);
        try (var zlm = mockStatic(ZlmRestService.class)) {
            zlm.when(() -> ZlmRestService.getPlaybackUrls(any(), any(), any(MediaReq.class)))
                .thenReturn(ServerResponse.success(urls));
            assertEquals(call, player.startLive(request).getCallId());
        }
        assertNotNull(sessions.onInviteOk(call));
        assertActive();
    }

    @AfterEach
    void cleanup() {
        if (streams.isEmpty()) return;
        for (String id : streams) {
            registry.remove(id);
            MediaSessionDTO filter = new MediaSessionDTO();
            filter.setStreamId(id);
            assertTrue(sessions.deleteOne(filter));
        }
        redis.delete(pending);
        db.update("DELETE FROM tb_user WHERE username=?", device);
    }

    @Test
    void listsMatchingLiveUntilClosed() {
        JSONObject active = detail(1);
        assertAll(
            () -> assertEquals(List.of(active), list(LIST)),
            () -> assertEquals(List.of(active), list(BY_DEVICE, device)),
            () -> assertTrue(list(BY_DEVICE, "other-" + device).isEmpty()));
        assertActive();

        assertTrue(player.stopLive(stream));
        assertTrue(redis.hasKey(pending));
        assertEquals(0, registry.getRef(stream));
        assertEquals(List.of(detail(0)), list(BY_DEVICE, device));

        listener.onStreamOffline(new StreamOfflineEvent(stream, "local"));
        assertEquals(Status.CLOSED, sessions.getByStreamId(stream).getStatus());
        assertTrue(sessions.getActiveSessions().isEmpty());
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
        assertFalse(redis.hasKey(pending));
        verify(protocol).terminate(argThat(ctx -> call.equals(ctx.getCallId()) && stream.equals(ctx.getStreamId())));
        assertTrue(list(LIST).isEmpty());
        assertTrue(list(BY_DEVICE, device).isEmpty());
        assertNull(get(DETAIL, token, 200, 700004, stream).get("data"));
    }

    @Test
    void deniesUnauthorizedListWithoutChangingSession() {
        assertNull(get(LIST, null, 401, 401).get("data"));
        assertActive();
        db.update("INSERT INTO tb_user(username, password) VALUES (?, ?)", device, UUID.randomUUID().toString());
        Long userId = db.queryForObject("SELECT id FROM tb_user WHERE username=?", Long.class, device);
        String member = JwtUtils.generateAccessToken(userId, device);
        assertNull(get(LIST, member, 403, 403).get("data"));
        assertActive();
        detail(1);
    }

    @Test
    void skipsUnrelatedAndStaleSessions() {
        // 数据库扫描后，缓存可能已被回收或已属于同名流的新一轮播放。
        addSession("playback", Type.PLAYBACK, Status.ACTIVE, false);
        addSession("expired", Type.PLAY, null, false);
        addSession("closed", Type.PLAY, Status.CLOSED, false);
        addSession("replaced", Type.PLAY, Status.ACTIVE, true);
        assertEquals(5, sessions.getActiveSessionsByDevice(device).size());
        JSONObject active = detail(1);
        assertEquals(List.of(active), list(LIST));
        assertEquals(List.of(active), list(BY_DEVICE, device));
        assertEquals(5, sessions.getActiveSessionsByDevice(device).size());
        assertEquals(call, registry.getSession(stream).getCallId());
        assertEquals(1, registry.getRef(stream));
    }

    private void addSession(String name, String type, Integer cachedStatus, boolean replaced) {
        String id = name + "-" + device;
        streams.add(id);
        MediaSessionDTO row = new MediaSessionDTO();
        row.setDeviceId(device);
        row.setStreamId(id);
        row.setSessionType(type);
        row.setCallId(id);
        row.setStatus(Status.ACTIVE);
        sessions.add(row);
        if (cachedStatus != null) {
            LiveSessionInfo info = new LiveSessionInfo();
            info.setCallId(replaced ? "new-" + id : id);
            info.setStatus(cachedStatus);
            info.setSessionType(type);
            registry.putSession(id, info);
        }
    }

    private void assertActive() {
        assertEquals(1, sessions.getActiveSessions().size());
        var rows = sessions.getActiveSessionsByDevice(device);
        assertEquals(1, rows.size());
        assertEquals(call, rows.get(0).getCallId());
        assertEquals(stream, rows.get(0).getStreamId());
        assertEquals(call, registry.getSession(stream).getCallId());
        assertEquals(Status.ACTIVE, registry.getSession(stream).getStatus());
        assertEquals(1, registry.getRef(stream));
        assertFalse(redis.hasKey(pending));
        verify(protocol, never()).terminate(any());
    }

    private JSONObject detail(long refs) {
        var data = get(DETAIL, token, 200, 0, stream).getJSONObject("data");
        assertEquals(stream, data.getString("streamId"));
        assertEquals(call, data.getString("callId"));
        assertEquals(Status.ACTIVE, data.getInteger("status"));
        assertEquals(RTSP + stream, data.getJSONObject("playUrls").getString("rtsp"));
        assertEquals(refs, data.getLong("refCount"));
        return data;
    }

    private JSONArray list(String path, Object... args) {
        return assertInstanceOf(JSONArray.class, get(path, token, 200, 0, args).get("data"));
    }

    private JSONObject get(String path, String bearer, int status, int code, Object... args) {
        HttpHeaders headers = new HttpHeaders();
        if (bearer != null) headers.setBearerAuth(bearer);
        var response = client.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class, args);
        assertEquals(status, response.getStatusCode().value(), path);
        assertTrue(MediaType.APPLICATION_JSON.isCompatibleWith(response.getHeaders().getContentType()));
        JSONObject body = JSON.parseObject(response.getBody());
        assertEquals(code, body.get("code"), path);
        return body;
    }
}
