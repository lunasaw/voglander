package io.github.lunasaw.voglander.service.live.impl;

import static io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.luna.common.dto.ResultDTOUtils;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.common.enums.DeviceProtocolEnum;
import io.github.lunasaw.voglander.common.event.StreamReadyEvent;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.manager.assembler.MediaSessionAssembler;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.manager.service.impl.MediaSessionServiceImpl;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.mapper.MediaSessionMapper;
import io.github.lunasaw.voglander.service.live.LiveStreamEventListener;
import io.github.lunasaw.voglander.service.live.RedisLiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishContext;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.live.protocol.MediaTerminateContext;
import io.github.lunasaw.voglander.service.live.protocol.impl.Gb28181MediaProtocolHandler;
import io.github.lunasaw.voglander.service.sse.SseEvent;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.web.api.live.assembler.LiveWebAssembler;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.voglander.web.api.live.controller.PlaybackController;
import io.github.lunasaw.voglander.web.api.live.domain.LiveStartReq;
import io.github.lunasaw.voglander.web.api.live.domain.PlaybackStartReq;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerResult;
import io.github.lunasaw.zlm.node.service.NodeService;
import org.apache.ibatis.mapping.Environment;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Exercises the actual wait, hook listener, HTTP adaptation and local session stores without sending media commands. */
class MediaPlayEstablishmentTest {
    private static final String LIVE = "/api/v1/live/start";
    private static final String PLAYBACK = "/api/v1/playback/start";
    private static final String ALIAS = "/api/v1/playback/session";
    private static final String START = "2026-05-30T12:00:00";
    private static final String END = "2026-05-30T12:11:00";
    private static final String NODE = "node-a";
    private static final String CHANNEL = "ch";

    @TempDir Path directory;
    private static LettuceConnectionFactory connection;
    private static StringRedisTemplate redis;
    private final String device = "media-" + UUID.randomUUID();
    private final String live = "gb_live_" + device + "_" + CHANNEL;
    private final String callId = "call-" + UUID.randomUUID();
    private final MediaPlayServiceImpl player = new MediaPlayServiceImpl();
    private final RedisLiveStreamRegistry registry = spy(new RedisLiveStreamRegistry());
    private final MediaSessionManager sessions = spy(new MediaSessionManager());
    private final RedisLockUtil locks = spy(new RedisLockUtil());
    private final RegionalMediaAdmissions regional = mock(RegionalMediaAdmissions.class);
    private final DeviceManager devices = mock(DeviceManager.class);
    private final DeviceDTO camera = new DeviceDTO();
    private final ChannelArchiveCommand archive = mock(ChannelArchiveCommand.class);
    private final VoglanderServerMediaCommand commands = mock(VoglanderServerMediaCommand.class);
    private final Gb28181MediaProtocolHandler gb = new Gb28181MediaProtocolHandler();
    private final LiveStreamEventListener listener = new LiveStreamEventListener();
    private final SseEventBus bus = mock(SseEventBus.class);
    private final List<String> order = new ArrayList<>();
    private final AtomicReference<CompletableFuture<Void>> waiting = new AtomicReference<>();
    private final AtomicReference<String> stream = new AtomicReference<>();
    private MockMvc mvc;
    private boolean ready = true;

    @BeforeAll
    static void connect() {
        connection = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("spring.data.redis.port", 6379));
        connection.setDatabase(15);
        connection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        try (var client = connection.getConnection()) {
            assertEquals("PONG", client.ping());
        }
    }

    @AfterAll
    static void disconnect() {
        if (connection != null) connection.destroy();
    }

    @AfterEach
    void cleanOwnStream() {
        if (stream.get() != null) {
            registry.remove(stream.get());
            redis.delete("live:pending_close:" + stream.get());
        }
    }

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("media.db"));
        new ResourceDatabasePopulator(new ClassPathResource("db/voglander-sqlite.sql")).execute(source);
        var cfg = new MybatisConfiguration(new Environment("media", new SpringManagedTransactionFactory(), source));
        cfg.addMapper(MediaSessionMapper.class);
        var sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var service = new MediaSessionServiceImpl();
        setField(service, "baseMapper", sql.getMapper(MediaSessionMapper.class));
        setField(sessions, "mediaSessionService", service);
        setField(sessions, "mediaSessionAssembler", new MediaSessionAssembler());
        setField(sessions, "cacheManager", new ConcurrentMapCacheManager());
        setField(sessions, "stringRedisTemplate", redis);
        setField(registry, "stringRedisTemplate", redis);
        var cache = new RedisCache();
        cache.redisTemplate = redis;
        setField(locks, "redisCache", cache);

        var node = new MediaNodeDTO();
        node.setHost("http://media.invalid");
        node.setServerId(NODE);
        node.setEnabled(true);
        when(regional.governed(device)).thenReturn(true);
        when(regional.reserve(anyString(), eq(device), anySet())).thenAnswer(i ->
            new RegionalMediaAdmissions.Claim(i.getArgument(0), NODE, node, null));
        var nodes = mock(NodeService.class);
        when(nodes.getAvailableNode(NODE)).thenReturn(RegionalMediaAdmissions.asZlmNode(node));
        var channels = mock(DeviceChannelManager.class);
        when(channels.getDtoByDeviceId(device, CHANNEL)).thenReturn(new DeviceChannelDTO());
        camera.setType(DeviceAgreementEnum.GB28181_IPC.getType());
        when(devices.getDtoByDeviceId(device)).thenReturn(camera);
        setField(gb, "archive", archive);
        setField(gb, "voglanderServerMediaCommand", commands);
        setField(gb, "mediaNodeManager", mock(io.github.lunasaw.voglander.manager.manager.MediaNodeManager.class));
        when(archive.invite(eq(device), eq(CHANNEL), anyString(), eq(40000), any(), eq(START), eq(END)))
            .thenReturn(callId);
        when(commands.inviteRealTimePlayWithCallId(eq(device), eq(CHANNEL), anyString(), eq(40000), any()))
            .thenReturn(ResultDTOUtils.success(callId));
        route(gb);
        setField(player, "deviceChannelManager", channels);
        setField(player, "mediaSessionManager", sessions);
        setField(player, "liveStreamRegistry", registry);
        setField(player, "nodeService", nodes);
        setField(player, "regional", regional);
        setField(player, "redisLockUtil", locks);
        setField(player, "stringRedisTemplate", redis);
        setField(player, "sseEventBus", bus);
        setField(listener, "liveStreamRegistry", registry);
        setField(listener, "sseEventBus", bus);

        doAnswer(i -> {
            stream.set(i.getArgument(0));
            CompletableFuture<Void> future = i.getArgument(3);
            i.callRealMethod();
            waiting.set(future);
            return null;
        }).when(registry).registerFuture(anyString(), eq(NODE), eq("rtp"), any());
        doAnswer(i -> {
            Object result = i.callRealMethod();
            assertNotNull(result);
            if (ready) {
                listener.onStreamReady(new StreamReadyEvent(stream.get(), "other", "rtp"));
                listener.onStreamReady(new StreamReadyEvent(stream.get(), NODE, "other"));
                assertFalse(waiting.get().isDone());
                online();
                online();
            }
            return result;
        }).when(sessions).backfillCallIdByStreamId(anyString(), anyString(), anyLong());
        setupHttp();
    }

    private void route(MediaProtocolHandler handler) {
        setField(player, "mediaProtocolRouter", new MediaProtocolRouter(List.of(handler), devices));
    }

    private void online() {
        listener.onStreamReady(new StreamReadyEvent(stream.get(), NODE, "rtp"));
    }

    private void setupHttp() {
        var controller = new LivePlayController();
        var playback = new PlaybackController();
        var assembler = new LiveWebAssembler();
        setField(controller, "mediaPlayService", player);
        setField(controller, "liveWebAssembler", assembler);
        setField(playback, "mediaPlay", player);
        setField(playback, "liveAssembler", assembler);
        var auth = mock(AuthService.class);
        var user = new UserDTO();
        user.setPermissions(List.of("Device:Cmd:Live"));
        when(auth.getUserByToken("viewer")).thenReturn(user);
        when(auth.getUserByToken("other")).thenReturn(new UserDTO());
        mvc = MockMvcBuilders.standaloneSetup(controller, playback)
            .addInterceptors(new JwtAuthInterceptor(auth))
            .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private JSONObject request(String path, String actor, int status) throws Exception {
        var start = new LiveStartReq();
        start.setDeviceId(device);
        start.setChannelId(CHANNEL);
        var playback = new PlaybackStartReq();
        playback.setDeviceId(device);
        playback.setChannelId(CHANNEL);
        playback.setStartTime(START);
        playback.setEndTime(END);
        var post = post(path).servletPath(path).contentType(MediaType.APPLICATION_JSON)
            .content(JSON.toJSONBytes(path.equals(LIVE) ? start : playback));
        if (actor != null) post.header("Authorization", "Bearer " + actor);
        var response = mvc.perform(post).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertEquals(status, response.getStatus(), body);
        return JSON.parseObject(body);
    }

    private MockedStatic<ZlmRestService> media() {
        var zlm = mockStatic(ZlmRestService.class);
        var rtp = new OpenRtpServerResult();
        rtp.setCode("0");
        rtp.setPort("40000");
        zlm.when(() -> ZlmRestService.openRtpServer(any(), any(), any(OpenRtpServerReq.class))).thenReturn(rtp);
        zlm.when(() -> ZlmRestService.getPlaybackUrls(any(), any(), any(MediaReq.class)))
            .thenReturn(ServerResponse.success(new PlayUrl()));
        return zlm;
    }

    @Test
    void checksIdentityBeforeResolvingOrReserving() throws Exception {
        for (String path : List.of(LIVE, PLAYBACK, ALIAS)) {
            assertEquals(401, request(path, null, 401).getInteger("code"));
            assertEquals(403, request(path, "other", 403).getInteger("code"));
        }
        verifyNoInteractions(devices, regional, commands, archive, bus);
        assertNull(sessions.getByStreamId(live));
    }

    @Test
    void gbPlaybackUsesArchiveAndClosesOnlyOnce() throws Exception {
        verifyPlayback(PLAYBACK);
    }

    @Test
    void proxiedGbPlaybackUsesTheSameProtocolCapability() throws Exception {
        camera.setType(DeviceAgreementEnum.GB28181_NVR.getType());
        var proxy = new ProxyFactory(gb);
        proxy.setInterfaces(MediaProtocolHandler.class);
        route((MediaProtocolHandler) proxy.getProxy());
        verifyPlayback(ALIAS);
    }

    private void verifyPlayback(String path) throws Exception {
        try (var zlm = media()) {
            var id = assertStarted(request(path, "viewer", 200), MediaSessionConstant.Type.PLAYBACK);
            assertTrue(id.startsWith("gb_back_"));
            verify(archive).invite(eq(device), eq(CHANNEL), anyString(), eq(40000), any(), eq(START), eq(END));
            verify(commands, never()).inviteRealTimePlayWithCallId(any(), any(), any(), anyInt(), any());
            player.stopLive(id);
            player.stopLive(id);
            assertClosed(id, "playback_stop");
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(id)));
            verify(commands).sendBye(callId);
        }
    }

    @Test
    void liveOnlyProtocolRejectsPlaybackButCanStartLive() throws Exception {
        camera.setType(DeviceAgreementEnum.ONVIF_IPC.getType());
        var liveOnly = new MediaProtocolHandler() {
            public Set<Integer> supportProtocols() { return Set.of(DeviceProtocolEnum.ONVIF.getType()); }
            public MediaEstablishResult establish(MediaEstablishContext ctx) {
                assertFalse(ctx.isPlayback());
                return MediaEstablishResult.success(callId, "127.0.0.1", 40000);
            }
            public void terminate(MediaTerminateContext ctx) { assertEquals(callId, ctx.getCallId()); }
        };
        route(liveOnly);
        try (var ignored = media()) {
            assertRejected(ALIAS);
            var id = assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY);
            assertEquals(live, id);
            player.stopLive(id);
            assertTrue(redis.hasKey("live:pending_close:" + id));
            player.closeIfIdle(id);
            assertClosed(id, "idle_gc");
            verifyNoInteractions(commands, archive);
        }
    }

    @Test
    void unknownProtocolAndDuplicateRegistrationFailClosed() throws Exception {
        assertThrows(IllegalStateException.class, () -> new MediaProtocolRouter(List.of(gb, gb), devices));
        camera.setType(-1);
        assertRejected(PLAYBACK);
        assertRejected(LIVE);
        verifyNoInteractions(commands, archive, bus);
    }

    private void assertRejected(String path) throws Exception {
        var response = request(path, "viewer", 400);
        assertEquals(600001, response.getInteger("code"));
        assertEquals("参数错误", response.getString("msg"));
        assertFalse(response.containsKey("data"));
        assertNull(waiting.get());
        verify(sessions, never()).add(any());
        verify(regional, never()).activate(any());
    }

    private String assertStarted(JSONObject result, String type) {
        assertEquals(0, result.getInteger("code"));
        var data = result.getJSONObject("data");
        String id = data.getString("streamId");
        assertEquals(stream.get(), id);
        assertEquals(callId, data.getString("callId"));
        assertEquals(ACTIVE, data.getInteger("status"));
        assertEquals(1L, data.getLong("refCount"));
        assertEquals(type, registry.getSession(id).getSessionType());
        assertEquals(1L, registry.getRef(id));
        assertEquals(callId, sessions.getByStreamId(id).getCallId());
        assertEquals(INVITING, sessions.getByCallId(callId).getStatus());
        sessions.onInviteOk(callId);
        assertEquals(ACTIVE, sessions.getByStreamId(id).getStatus());
        verify(bus).publish(new SseEvent("live.ready", Map.of("streamId", id)));
        verifyNoMoreInteractions(bus);
        return id;
    }

    private void assertClosed(String id, String reason) {
        assertEquals(CLOSED, sessions.getByStreamId(id).getStatus());
        assertNoStream(id);
        verify(bus).publish(new SseEvent("live.closed", Map.of("streamId", id, "reason", reason)));
        verifyNoMoreInteractions(bus);
    }

    private void assertNoStream(String id) {
        assertNull(registry.getSession(id));
        assertEquals(0, registry.getRef(id));
        for (String prefix : List.of("live:session:", "live:refcount:", "live:pending_close:", "DCS_LOCK_live:lock:")) {
            assertFalse(redis.hasKey(prefix + id), prefix);
        }
    }

    @Test
    void liveReuseAndIdleCloseKeepTheOriginalCallId() throws Exception {
        try (var zlm = media()) {
            assertEquals(live, assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY));
            var reuse = request(LIVE, "viewer", 200).getJSONObject("data");
            assertEquals(2, reuse.getLong("refCount"));
            assertEquals(callId, reuse.getString("callId"));
            verify(commands).inviteRealTimePlayWithCallId(any(), any(), any(), anyInt(), any());
            player.stopLive(live);
            player.closeIfIdle(live);
            assertEquals(1, registry.getRef(live));
            player.stopLive(live);
            player.closeIfIdle(live);
            assertClosed(live, "idle_gc");
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)));
            verify(commands).sendBye(callId);
        }
    }

    @Test
    void cascadeArchiveKeepsNodeAndCallId() {
        var dto = new LiveStartDTO();
        dto.setDeviceId(device);
        dto.setChannelId(CHANNEL);
        try (var ignored = media()) {
            var relay = player.startGbCascadeArchive(dto, START, END);
            assertEquals("http://media.invalid", relay.host());
            assertEquals(callId, relay.archiveCallId());
            assertEquals(stream.get(), relay.stream());
            assertEquals(callId, sessions.getByStreamId(relay.stream()).getCallId());
            relay.release().run();
            verify(commands).sendBye(callId);
            assertNoStream(relay.stream());
        }
    }

    @Test
    void timeoutRemainsNoRtpAndRejectsLateReady() throws Exception {
        ready = false;
        try (var ignored = media()) {
            when(commands.sendBye(callId)).thenAnswer(i -> {
                online();
                return null;
            });
            long start = System.nanoTime();
            var response = request(LIVE, "viewer", 200);
            assertTrue(System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(14));
            assertEquals(700008, response.getInteger("code"));
            assertEquals("信令已应答，但没有收到设备媒体", response.getString("msg"));
            assertFalse(Thread.currentThread().isInterrupted());
            online();
            verify(bus).publish(new SseEvent("live.failed", Map.of("streamId", live, "reason", "no_rtp")));
            verifyNoMoreInteractions(bus);
            assertFailedOnce(live);
        }
    }

    @Test
    void interruptedWaitRejectsLateReadyAndRestoresFlagAfterUnlock() throws Exception {
        interruptWait(LIVE, false);
    }

    @Test
    void interruptedPlaybackUsesTheSameCleanup() throws Exception {
        interruptWait(PLAYBACK, false);
    }

    @Test
    void interruptedWaitStillUnlocksIfLeaseReleaseFails() throws Exception {
        interruptWait(LIVE, true);
    }

    private void interruptWait(String path, boolean releaseFails) throws Exception {
        ready = false;
        when(commands.sendBye(callId)).thenAnswer(i -> {
            step("bye:terminal=" + waiting.get().isCompletedExceptionally());
            online();
            return null;
        });
        doAnswer(i -> {
            step("failure");
            return i.callRealMethod();
        }).when(sessions).onInviteFailure(callId, 408);
        doAnswer(i -> {
            step("remove");
            return i.callRealMethod();
        }).when(registry).remove(anyString());
        doAnswer(i -> {
            step("release");
            if (releaseFails) throw new IllegalStateException("lease storage unavailable");
            return null;
        }).when(regional).release(any(RegionalMediaAdmissions.Claim.class));
        doAnswer(i -> {
            Object result = i.callRealMethod();
            step("unlock:" + result);
            return result;
        }).when(locks).unLock(anyString(), anyString());

        var thread = new AtomicReference<Thread>();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var response = executor.submit(() -> {
                thread.set(Thread.currentThread());
                try (var zlm = media()) {
                    zlm.when(() -> ZlmRestService.closeRtpServer(any(), any(), any())).thenAnswer(i -> {
                        step("close:terminal=" + waiting.get().isCompletedExceptionally());
                        return null;
                    });
                    var result = request(path, "viewer", 200);
                    order.add("returned:interrupted=" + Thread.currentThread().isInterrupted());
                    zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(stream.get())));
                    return result;
                }
            });
            // Wait for the real blocking get, after the placeholder has been updated and before a hook.
            Awaitility.await().atMost(Duration.ofSeconds(8)).until(() -> response.isDone() ||
                waiting.get() != null && java.util.Arrays.stream(thread.get().getStackTrace())
                    .anyMatch(frame -> frame.getClassName().equals(CompletableFuture.class.getName())
                        && frame.getMethodName().equals("get")));
            assertFalse(response.isDone());
            String id = stream.get();
            assertEquals(callId, sessions.getByStreamId(id).getCallId());
            assertTrue(redis.hasKey("DCS_LOCK_live:lock:" + id));
            executor.shutdownNow();
            var result = response.get(5, TimeUnit.SECONDS);
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            online();
            System.out.println("wait shutdown " + path + " releaseFails=" + releaseFails + " " + order + " result=" + result
                + " SSE=" + mockingDetails(bus).getInvocations().size());
            // An independent failure in the outer finally retains its existing exception mapping.
            assertEquals(releaseFails ? 500 : 700003, result.getInteger("code"));
            assertEquals(releaseFails ? "系统异常，请稍后重试" : "流尚未就绪", result.getString("msg"));
            assertFalse(result.containsKey("data"));
            assertFailedOnce(id);
            assertAll(
                () -> assertTrue(waiting.get().isCompletedExceptionally()),
                () -> verifyNoInteractions(bus),
                () -> assertEquals(List.of("close:terminal=true", "bye:terminal=true", "failure", "remove",
                    "release", "unlock:true", "returned:interrupted=true"), order));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private void step(String name) {
        order.add(Thread.currentThread().isInterrupted() ? name + ":interrupted" : name);
    }

    private void assertFailedOnce(String id) {
        verify(commands).sendBye(callId);
        verify(sessions).onInviteFailure(callId, 408);
        verify(registry).remove(id);
        verify(regional).release(argThat((RegionalMediaAdmissions.Claim claim) -> claim.leaseId().equals(id)));
        verify(regional, never()).activate(any());
        verify(locks).unLock(eq("live:lock:" + id), anyString());
        assertEquals(callId, sessions.getByStreamId(id).getCallId());
        assertEquals(FAILED, sessions.getByCallId(callId).getStatus());
        sessions.onInviteOk(callId);
        assertEquals(FAILED, sessions.getByStreamId(id).getStatus());
        assertNoStream(id);
    }
}
