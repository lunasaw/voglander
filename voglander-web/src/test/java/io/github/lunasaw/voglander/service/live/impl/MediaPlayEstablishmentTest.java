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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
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
import io.github.lunasaw.voglander.repository.config.RedisConfig;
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
import io.github.lunasaw.zlm.entity.MediaData;
import io.github.lunasaw.zlm.entity.MediaPlayer;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerReq;
import io.github.lunasaw.zlm.entity.rtp.CloseRtpServerResult;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.service.ZlmRtpListeners;
import io.github.lunasaw.sip.common.transmit.DialogRegistry;
import io.github.lunasaw.voglander.manager.domaon.media.MediaEstablishmentRecovery;
import io.github.lunasaw.zlm.entity.rtp.OpenRtpServerResult;
import io.github.lunasaw.zlm.entity.rtp.RtpInfoResult;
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
    private DriverManagerDataSource database;
    private boolean ready = true;
    private boolean receiving;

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
        DialogRegistry.remove(callId);
        DialogRegistry.remove(callId + "-alias");
        if (stream.get() != null) {
            registry.remove(stream.get());
            redis.delete("live:pending_close:" + stream.get());
        }
    }

    @BeforeEach
    void setup() {
        var source = new DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("media.db"));
        database = source;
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
        cache.redisTemplate = new RedisConfig().redisTemplate(connection);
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
        var listeners = mock(ZlmRtpListeners.class);
        when(listeners.read(any(), any())).thenAnswer(i -> Map.of(stream.get(), 40000));
        setField(gb, "rtpListeners", listeners);
        setField(gb, "archive", archive);
        setField(gb, "voglanderServerMediaCommand", commands);
        setField(gb, "mediaNodeManager", mock(io.github.lunasaw.voglander.manager.manager.MediaNodeManager.class));
        when(archive.invite(eq(device), eq(CHANNEL), anyString(), eq(40000), any(), eq(START), eq(END)))
            .thenReturn(callId);
        when(commands.inviteRealTimePlayWithCallId(eq(device), eq(CHANNEL), anyString(), eq(40000), any()))
            .thenReturn(ResultDTOUtils.success(callId));
        var confirmed = mock(javax.sip.Dialog.class);
        when(confirmed.getState()).thenReturn(javax.sip.DialogState.CONFIRMED);
        DialogRegistry.register(callId, confirmed);
        DialogRegistry.register(callId + "-alias", confirmed);
        when(commands.sendBye(anyString())).thenAnswer(i -> {
            sessions.confirmEstablishmentDialogEnded(i.getArgument(0));
            return ResultDTOUtils.success();
        });
        route(gb);
        setField(player, "deviceChannelManager", channels);
        setField(player, "mediaSessionManager", sessions);
        setField(player, "liveStreamRegistry", registry);
        setField(player, "nodeService", nodes);
        setField(player, "regional", regional);
        setField(player, "redisLockUtil", locks);
        setField(player, "stringRedisTemplate", redis);
        setField(player, "sseEventBus", bus);
        setField(player, "mediaProbeExecutor", (Executor) Runnable::run);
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
                verify(bus, never()).publish(any(SseEvent.class));
            }
            return result;
        }).when(sessions).backfillCallIdByStreamId(anyString(), anyString(), anyLong());
        setupHttp();
    }

    private void route(MediaProtocolHandler handler) {
        setField(player, "mediaProtocolRouter", new MediaProtocolRouter(List.of(handler), devices));
    }

    private void online() {
        receiving = true;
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
        zlm.when(() -> ZlmRestService.openRtpServer(any(), any(), any(OpenRtpServerReq.class))).thenAnswer(i -> {
            receiving = false;
            return rtp;
        });
        zlm.when(() -> ZlmRestService.getRtpInfo(any(), any(), anyString())).thenAnswer(i -> {
            var info = new RtpInfoResult();
            if (receiving) {
                info.setExist(true);
                info.setLocalPort(40000);
                info.setLocalIp("127.0.0.1");
                info.setPeerPort(40001);
                info.setPeerIp("127.0.0.1");
            }
            return info;
        });
        zlm.when(() -> ZlmRestService.getMediaList(any(), any(), any(MediaReq.class))).thenAnswer(i -> {
            if (!receiving) {
                return ServerResponse.success(null);
            }
            var socket = new MediaPlayer();
            socket.setLocalPort(40000);
            socket.setLocalIp("127.0.0.1");
            socket.setPeerPort(40001);
            socket.setPeerIp("127.0.0.1");
            var source = new MediaData();
            source.setOriginType(3);
            source.setOriginSock(socket);
            source.setApp("rtp");
            source.setVhost("__defaultVhost__");
            source.setStream(stream.get());
            return ServerResponse.success(List.of(source));
        });
        zlm.when(() -> ZlmRestService.closeRtpServer(any(), any(), anyString())).thenReturn(rtpClosed());
        zlm.when(() -> ZlmRestService.getPlaybackUrls(any(), any(), any(MediaReq.class)))
            .thenReturn(ServerResponse.success(new PlayUrl()));
        return zlm;
    }

    private static CloseRtpServerResult rtpClosed() {
        var closed = new CloseRtpServerResult();
        closed.setCode("0");
        closed.setHit("1");
        return closed;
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
    void delayedSameSourceHookCannotConfirmAnUnreadyRetry() throws Exception {
        ready = false;
        listener.onStreamReady(new StreamReadyEvent(live, NODE, "rtp"));
        when(commands.inviteRealTimePlayWithCallId(eq(device), eq(CHANNEL), anyString(), eq(40000), any()))
            .thenAnswer(i -> {
                // A new object models a retry of the same callback body.
                listener.onStreamReady(new StreamReadyEvent(live, NODE, "rtp"));
                assertFalse(waiting.get().isDone());
                verifyNoInteractions(bus);
                return ResultDTOUtils.success(callId);
            });
        try (var ignored = media()) {
            var response = request(LIVE, "viewer", 200);
            assertEquals(700008, response.getInteger("code"));
            verify(bus).publish(new SseEvent("live.failed", Map.of("streamId", live, "reason", "no_rtp")));
            verifyNoMoreInteractions(bus);
            assertFailedOnce(live);
        }
    }

    @Test
    void singleCurrentHookBeforeInviteReturnsConfirmsVerifiedReceiver() throws Exception {
        ready = false;
        when(commands.inviteRealTimePlayWithCallId(eq(device), eq(CHANNEL), anyString(), eq(40000), any()))
            .thenAnswer(i -> {
                online();
                assertFalse(waiting.get().isDone());
                verifyNoInteractions(bus);
                return ResultDTOUtils.success(callId);
            });
        try (var ignored = media()) {
            assertEquals(live, assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY));
            assertEquals(callId, registry.getSession(live).getCallId());
            assertEquals(1, registry.getRef(live));
            verify(bus).publish(new SseEvent("live.ready", Map.of("streamId", live)));
            verifyNoMoreInteractions(bus);
        }
    }

    @Test
    void oldHookDoesNotConsumeTheOnlyCurrentHook() throws Exception {
        ready = false;
        var stale = new StreamReadyEvent(live, NODE, "rtp");
        when(commands.inviteRealTimePlayWithCallId(eq(device), eq(CHANNEL), anyString(), eq(40000), any()))
            .thenAnswer(i -> {
                listener.onStreamReady(stale);
                assertFalse(waiting.get().isDone());
                verifyNoInteractions(bus);
                return ResultDTOUtils.success(callId);
            });
        try (var zlm = media()) {
            var empty = new RtpInfoResult();
            var current = new RtpInfoResult();
            current.setExist(true);
            current.setLocalPort(40000);
            current.setLocalIp("127.0.0.1");
            current.setPeerPort(40001);
            current.setPeerIp("127.0.0.1");
            zlm.when(() -> ZlmRestService.getRtpInfo(any(), any(), eq(live)))
                .thenReturn(empty, empty)
                .thenAnswer(i -> {
                    online();
                    return current;
                });
            assertEquals(live, assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY));
            verify(bus).publish(new SseEvent("live.ready", Map.of("streamId", live)));
            verifyNoMoreInteractions(bus);
        }
    }

    @Test
    void sourceProbeCannotExtendTheMediaDeadline() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        setField(player, "mediaProbeExecutor", executor);
        var slowGb = spy(gb);
        doAnswer(invocation -> {
            entered.countDown();
            try {
                TimeUnit.SECONDS.sleep(40);
                return true;
            } catch (InterruptedException e) {
                cancelled.countDown();
                Thread.currentThread().interrupt();
                return false;
            }
        }).when(slowGb).isSourceReady(any(), any());
        route(slowGb);
        try (var ignored = media()) {
            long start = System.nanoTime();
            var response = request(LIVE, "viewer", 200);
            long elapsed = System.nanoTime() - start;
            assertEquals(700008, response.getInteger("code"));
            assertTrue(elapsed >= TimeUnit.SECONDS.toNanos(14));
            assertTrue(elapsed < TimeUnit.SECONDS.toNanos(23));
            assertEquals(0, entered.getCount());
            assertTrue(cancelled.await(2, TimeUnit.SECONDS));
            verify(bus).publish(new SseEvent("live.failed", Map.of("streamId", live, "reason", "no_rtp")));
            verifyNoMoreInteractions(bus);
            assertFailedOnce(live);
        } finally {
            executor.shutdownNow();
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
    void cascadeLiveRelaysTheSelectedChannelViaItsEstablishedNode() {
        var dto = new LiveStartDTO();
        dto.setDeviceId(device);
        dto.setChannelId(CHANNEL);
        try (var ignored = media()) {
            var relay = player.startGbCascadeLive(dto);
            assertEquals("http://media.invalid", relay.host());
            assertNull(relay.archiveCallId());
            assertEquals(stream.get(), relay.stream());
            assertEquals(callId, sessions.getByStreamId(relay.stream()).getCallId());
            relay.release().run();
            verify(commands).sendBye(callId);
            assertNoStream(relay.stream());
        }
    }

    @Test
    void cascadeDownloadKeepsSessionAndPassesTheRequestedFileTypeAndSpeed() {
        var dto = new LiveStartDTO();
        dto.setDeviceId(device);
        dto.setChannelId(CHANNEL);
        var options = new io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade.CascadeLiveSource.ArchiveOptions(2, true, 4);
        when(archive.invite(eq(device), eq(CHANNEL), anyString(), eq(40000), any(), eq(START), eq(END), eq(options)))
            .thenReturn(callId);
        try (var ignored = media()) {
            var relay = player.startGbCascadeArchive(dto, START, END, options);
            assertEquals(callId, relay.archiveCallId());
            verify(archive).invite(eq(device), eq(CHANNEL), anyString(), eq(40000), any(), eq(START), eq(END), eq(options));
            verify(archive, never()).invite(any(), any(), any(), anyInt(), any(), any(), any());
            relay.release().run();
            verify(commands).sendBye(callId);
            assertNoStream(relay.stream());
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

            // A late ready event is not a BYE confirmation. Keep the lease until the original dialog ends.
            var pending = sessions.getByStreamId(live);
            assertTrue(MediaEstablishmentRecovery.pending(pending.getExtend()));
            assertFalse(sessions.confirmEstablishmentDialogEnded("another-call"));
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
            verify(locks).unLock(eq("live:lock:" + live), anyString());

            assertTrue(sessions.confirmEstablishmentDialogEnded(callId));
            player.reconcileEstablishmentRecovery(sessions.getByStreamId(live));
            assertNull(sessions.getByStreamId(live).getExtend());
            assertFailedOnce(live, 2);
            verifyNoMoreInteractions(bus);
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
            assertTrue(sessions.confirmEstablishmentDialogEnded(callId));
            return ResultDTOUtils.success();
        });
        doAnswer(i -> {
            step("cancel");
            return i.callRealMethod();
        }).when(registry).cancelFuture(anyString(), any());
        doAnswer(i -> {
            step("release");
            if (releaseFails) throw new IllegalStateException("lease storage unavailable");
            return null;
        }).when(regional).releaseEstablishment(anyString(), anyLong(), anyString());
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
                        return rtpClosed();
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
            assertEquals(releaseFails ? 500 : 700003, result.getInteger("code"));
            assertEquals(releaseFails ? "系统异常，请稍后重试" : "流尚未就绪", result.getString("msg"));
            assertFalse(result.containsKey("data"));
            if (!releaseFails) assertFailedOnce(id);
            else assertTrue(MediaEstablishmentRecovery.pending(sessions.getByStreamId(id).getExtend()));
            assertAll(
                () -> assertTrue(waiting.get().isCompletedExceptionally()),
                () -> verifyNoInteractions(bus),
                () -> assertEquals(List.of("cancel", "close:terminal=true", "bye:terminal=true", "release", "unlock:true", "returned:interrupted=true"), order));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private void step(String name) {
        order.add(Thread.currentThread().isInterrupted() ? name + ":interrupted" : name);
    }

    private void assertFailedOnce(String id) {
        assertFailedOnce(id, 1);
    }

    private void assertFailedOnce(String id, int expectedUnlocks) {
        verify(commands).sendBye(callId);
        verify(registry).cancelFuture(eq(id), same(waiting.get()));
        verify(regional).releaseEstablishment(eq(id), anyLong(), anyString());
        verify(regional, never()).activate(any());
        verify(locks, times(expectedUnlocks)).unLock(eq("live:lock:" + id), anyString());
        assertEquals(callId, sessions.getByStreamId(id).getCallId());
        assertEquals(FAILED, sessions.getByCallId(callId).getStatus());
        sessions.onInviteOk(callId);
        assertEquals(FAILED, sessions.getByStreamId(id).getStatus());
        assertNoStream(id);
    }
    @Test
    void failedWaiterRegistrationDoesNotTerminateUnrequestedSource() throws Exception {
        try (var zlm = media()) {
            doThrow(new IllegalStateException("waiter unavailable"))
                .when(registry).registerFuture(eq(live), eq(NODE), eq("rtp"), any());
            assertInternalError(request(LIVE, "viewer", 200));
            verifyNoInteractions(commands, bus);
            zlm.verifyNoInteractions();
            assertEquals(FAILED, sessions.getByStreamId(live).getStatus());
            verify(regional).releaseEstablishment(eq(live), anyLong(), anyString());
            verify(regional, never()).activate(any());
            assertNoStream(live);
        }
    }

    @Test
    void sipFailureBeforeConfirmationStillClosesTheReservedRtpSource() throws Exception {
        try (var zlm = media()) {
            doAnswer(i -> {
                sessions.onInviteFailure(callId, 486);
                return null;
            }).when(regional).activate(any());
            var failure = request(LIVE, "viewer", 200);
            assertEquals(700003, failure.getIntValue("code"));
            assertEquals("流尚未就绪", failure.getString("msg"));
            assertFalse(failure.containsKey("data"));
            verify(commands, never()).sendBye(anyString());
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)));
            verify(regional).releaseEstablishment(eq(live), anyLong(), anyString());
            assertEquals(FAILED, sessions.getByStreamId(live).getStatus());
            assertNoStream(live);
            verifyNoInteractions(bus);
        }
    }

    @Test
    void firstPlayFailureBeforeRedisConfirmationClosesOwnSource() throws Exception {
        failFirstAcquire(false);
    }

    @Test
    void firstPlayLostRedisReplyRetractsCacheAndRetryStartsFresh() throws Exception {
        failFirstAcquire(true);
    }

    private void failFirstAcquire(boolean after) throws Exception {
        try (var zlm = media()) {
            failAcquire(after);
            assertInternalError(request(LIVE, "viewer", 200));
            assertFailedFirstPlay(live, zlm);
            online();
            verifyNoInteractions(bus);
            verify(regional).activate(any());

            var retryCall = callId + "-retry";
            when(commands.inviteRealTimePlayWithCallId(any(), any(), any(), anyInt(), any()))
                .thenReturn(ResultDTOUtils.success(retryCall));
            doAnswer(i -> {
                assertEquals(1, registry.getRef(live));
                assertTrue(redis.getExpire("live:session:" + live) > 0);
                assertTrue(redis.getExpire("live:refcount:" + live) > 0);
                assertFalse(redis.hasKey("live:pending_close:" + live));
                assertEquals(retryCall, sessions.getByStreamId(live).getCallId());
                return null;
            }).when(bus).publish(new SseEvent("live.ready", Map.of("streamId", live)));
            var result = request(LIVE, "viewer", 200);
            assertEquals(0, result.getIntValue("code"));
            assertEquals(retryCall, result.getJSONObject("data").getString("callId"));
            assertEquals(1, registry.getRef(live));
            verify(bus).publish(new SseEvent("live.ready", Map.of("streamId", live)));
            verify(commands, times(2)).inviteRealTimePlayWithCallId(any(), any(), any(), anyInt(), any());
        }
    }

    @Test
    void transientRollbackFailureStillReleasesFirstSource() throws Exception {
        try (var zlm = media()) {
            failAcquire(true);
            doThrow(new org.springframework.data.redis.RedisConnectionFailureException("rollback disconnected"))
                .doCallRealMethod().when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            assertInternalError(request(LIVE, "viewer", 200));
            assertFailedFirstPlay(live, zlm);
            verifyNoInteractions(bus);
        }
    }

    @Test
    void lostRollbackReplyCannotReleaseAnotherViewer() throws Exception {
        try (var zlm = media()) {
            doAnswer(i -> {
                assertEquals(1L, i.callRealMethod());
                assertEquals(2L, registry.incRef(live));
                throw new IllegalStateException("lost acquisition response");
            }).when(registry).acquire(anyString(), any(), notNull(), anyString(), any(), anyLong());
            doAnswer(i -> {
                assertEquals(false, i.callRealMethod());
                throw new org.springframework.data.redis.RedisConnectionFailureException("lost rollback response");
            }).doCallRealMethod().when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            assertInternalError(request(LIVE, "viewer", 200));
            verify(registry, times(2)).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            assertEquals(1, registry.getRef(live));
            assertEquals(callId, registry.getSession(live).getCallId());
            verify(commands, never()).sendBye(any());
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)), never());
            verifyNoInteractions(bus);
        }
    }

    @Test
    void reuseLostRedisReplyRetractsOnlyItsOwnReference() throws Exception {
        try (var zlm = media()) {
            assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY);
            String sessionKey = "live:session:" + live;
            String refKey = "live:refcount:" + live;
            redis.expire(sessionKey, 40, TimeUnit.SECONDS);
            redis.expire(refKey, 30, TimeUnit.SECONDS);
            failAcquire(true);
            assertInternalError(request(LIVE, "viewer", 200));
            assertEquals(ACTIVE, sessions.getByStreamId(live).getStatus());
            assertEquals(callId, registry.getSession(live).getCallId());
            assertEquals(1, registry.getRef(live));
            assertExpiration(sessionKey, 40);
            assertExpiration(refKey, 30);
            verifyNoMoreInteractions(bus);
            verify(commands, never()).sendBye(any());
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)), never());

            assertEquals(2, request(LIVE, "viewer", 200).getJSONObject("data").getLongValue("refCount"));
            assertTrue(redis.getExpire(sessionKey) > 3_500);
            assertTrue(redis.getExpire(refKey) > 3_500);
            verify(commands).inviteRealTimePlayWithCallId(any(), any(), any(), anyInt(), any());
            verifyNoMoreInteractions(bus);
        }
    }

    @Test
    void reuseLostRedisReplyRestoresIdleMarkerAndItsDeadline() throws Exception {
        try (var ignored = media()) {
            assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY);
            player.stopLive(live);
            String pending = "live:pending_close:" + live;
            redis.expire(pending, 20, TimeUnit.SECONDS);
            failAcquire(true);
            assertInternalError(request(LIVE, "viewer", 200));
            assertEquals(0, registry.getRef(live));
            assertEquals("1", redis.opsForValue().get(pending));
            assertExpiration(pending, 20);
            verifyNoMoreInteractions(bus);
            player.closeIfIdle(live);
            assertClosed(live, "idle_gc");
        }
    }

    @Test
    void reuseReplyLossAfterLeaseExpiryKeepsOtherViewers() throws Exception {
        try (var ignored = media()) {
            assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY);
            doAnswer(i -> {
                assertEquals(2L, i.callRealMethod());
                redis.delete("DCS_LOCK_live:lock:" + live);
                assertTrue(locks.lock("live:lock:" + live, "successor", 20));
                assertEquals(3L, registry.incRef(live));
                throw new IllegalStateException("Redis reply lost");
            }).when(registry).acquire(anyString(), any(), isNull(), anyString(), any(), anyLong());
            try {
                assertInternalError(request(LIVE, "viewer", 200));
                assertEquals(2, registry.getRef(live));
                assertEquals(callId, registry.getSession(live).getCallId());
                assertTrue(redis.hasKey("DCS_LOCK_live:lock:" + live));
                verifyNoMoreInteractions(bus);
                verify(commands, never()).sendBye(any());
            } finally {
                locks.unLock("live:lock:" + live, "successor");
            }
        }
    }

    @Test
    void replacementIsPreservedWhenFirstPlayLeaseExpiresDuringFailure() throws Exception {
        try (var zlm = media()) {
            var replacement = new io.github.lunasaw.voglander.service.live.LiveSessionInfo();
            replacement.setCallId("next-call");
            replacement.setNodeServerId(NODE);
            replacement.setStatus(ACTIVE);
            doAnswer(i -> {
                assertEquals(1L, i.callRealMethod());
                redis.delete("DCS_LOCK_live:lock:" + live);
                assertTrue(locks.lock("live:lock:" + live, "successor", 20));
                var row = sessions.getByStreamId(live);
                sessions.deleteOne(row);
                row.setId(null);
                row.setCallId(replacement.getCallId());
                row.setStatus(ACTIVE);
                sessions.add(row);
                registry.putSession(live, replacement);
                throw new IllegalStateException("Redis reply lost");
            }).when(registry).acquire(anyString(), any(), notNull(), anyString(), any(), anyLong());
            try {
                assertInternalError(request(LIVE, "viewer", 200));
                online();
                assertEquals(replacement, registry.getSession(live));
                assertEquals(1, registry.getRef(live));
                assertEquals(replacement.getCallId(), sessions.getByStreamId(live).getCallId());
                assertEquals(ACTIVE, sessions.getByStreamId(live).getStatus());
                verifyNoInteractions(bus);
                verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
                verify(commands, never()).sendBye(any());
                zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)), never());
            } finally {
                locks.unLock("live:lock:" + live, "successor");
            }
        }
    }

    @Test
    void playbackCommitFailurePreservesBothHttpAliases() throws Exception {
        for (String path : List.of(PLAYBACK, ALIAS)) {
            try (var zlm = media()) {
                failAcquire(true);
                assertInternalError(request(path, "viewer", 200));
                assertFailedFirstPlay(stream.get(), zlm);
                assertTrue(stream.get().startsWith("gb_back_"));
                verifyNoInteractions(bus);
            }
            clearInvocations(commands, regional);
            // Playbacks have distinct stream and SIP call IDs.
            when(archive.invite(any(), any(), any(), anyInt(), any(), any(), any()))
                .thenReturn(callId + "-alias");
        }
    }

    @Test
    void regionalCascadeCommitFailureReleasesBothOperationsAndNeverAnnouncesReady() {
        var dto = new LiveStartDTO();
        dto.setDeviceId(device);
        dto.setChannelId(CHANNEL);
        try (var zlm = media()) {
            failAcquire(true);
            assertThrows(IllegalStateException.class, () -> player.startRegionalGbCascade(dto, null, null));
            assertFailedFirstPlay(stream.get(), zlm);
            assertTrue(stream.get().startsWith("gb_cascade_"));
            verify(regional).reserve(eq(stream.get()), eq(device), eq(Set.of(
                io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation.GB_RECEIVE,
                io.github.lunasaw.voglander.manager.cluster.RegionalMediaPlanner.Operation.GB_SEND)));
            verifyNoInteractions(bus);
        }
    }

    @Test
    void sustainedFirstRollbackFailureRetainsOwnershipForGc() throws Exception {
        try (var zlm = media()) {
            failAcquire(true);
            doThrow(new org.springframework.data.redis.RedisConnectionFailureException("rollback unavailable"))
                .when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            assertInternalError(request(LIVE, "viewer", 200));
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
            assertEquals(1, registry.getRef(live));
            var pending = sessions.getByStreamId(live);
            assertTrue(MediaEstablishmentRecovery.pending(pending.getExtend()));
            redis.expire("live:session:" + live, 40, TimeUnit.SECONDS);
            player.stopLive(live);
            player.keepAlive(live);
            assertEquals(1, registry.getRef(live));
            assertExpiration("live:session:" + live, 40);
            assertFalse(redis.hasKey("live:pending_close:" + live));
            doCallRealMethod().when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            player.reconcileEstablishmentRecovery(pending);
            assertFailedFirstPlay(live, zlm);
            assertNull(sessions.getByStreamId(live).getExtend());
            player.reconcileEstablishmentRecovery(pending);
            verifyNoInteractions(bus);
        }
    }

    @Test
    void sustainedReuseRollbackFailureRetainsOwnershipForGc() throws Exception {
        try (var zlm = media()) {
            assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY);
            failAcquire(true);
            doThrow(new org.springframework.data.redis.RedisConnectionFailureException("rollback unavailable"))
                .when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            assertInternalError(request(LIVE, "viewer", 200));
            assertEquals(2, registry.getRef(live));
            var pending = sessions.getByStreamId(live);
            assertTrue(MediaEstablishmentRecovery.pending(pending.getExtend()));
            doCallRealMethod().when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            player.reconcileEstablishmentRecovery(pending);
            player.reconcileEstablishmentRecovery(pending);
            assertEquals(1, registry.getRef(live));
            assertEquals(callId, registry.getSession(live).getCallId());
            assertEquals(ACTIVE, sessions.getByStreamId(live).getStatus());
            assertNull(sessions.getByStreamId(live).getExtend());
            verify(commands, never()).sendBye(any());
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
        }
    }

    @Test
    void anExistingViewerCanStillReleaseDuringReuseRecovery() throws Exception {
        try (var zlm = media()) {
            assertStarted(request(LIVE, "viewer", 200), MediaSessionConstant.Type.PLAY);
            failAcquire(true);
            doThrow(new org.springframework.data.redis.RedisConnectionFailureException("rollback unavailable"))
                .when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            assertInternalError(request(LIVE, "viewer", 200));
            assertEquals(2, registry.getRef(live));
            player.stopLive(live);
            assertEquals(1, registry.getRef(live));
            doCallRealMethod().when(registry).rollbackAcquire(anyString(), anyString(), any(), anyInt());
            player.reconcileEstablishmentRecovery(sessions.getByStreamId(live));
            assertEquals(0, registry.getRef(live));
            assertTrue(redis.hasKey("live:pending_close:" + live));
            verify(commands, never()).sendBye(anyString());
        }
    }

    @Test
    void unconfirmedRtpCloseKeepsQuotaAndRetryState() throws Exception {
        try (var zlm = media()) {
            failAcquire(true);
            zlm.when(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)))
                .thenThrow(new IllegalStateException("close response unavailable"));
            assertInternalError(request(LIVE, "viewer", 200));
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
            assertNotEquals(FAILED, sessions.getByStreamId(live).getStatus());
            var pending = sessions.getByStreamId(live);
            assertTrue(MediaEstablishmentRecovery.pending(pending.getExtend()));
            player.reconcileEstablishmentRecovery(pending);
            assertEquals(700003, request(LIVE, "viewer", 200).getIntValue("code"));
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)));
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
            assertTrue(MediaEstablishmentRecovery.pending(sessions.getByStreamId(live).getExtend()));
            verifyNoInteractions(bus);
        }
    }

    @Test
    void expiredRedisLeaseCannotReplaceTheSourceWhileRtpCloseIsInFlight() throws Exception {
        try (var zlm = media()) {
            failAcquire(true);
            zlm.when(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live))).thenAnswer(i -> {
                assertTrue(redis.delete("DCS_LOCK_live:lock:" + live));
                var row = sessions.getByStreamId(live);
                assertEquals(700003, request(LIVE, "viewer", 200).getIntValue("code"));
                assertEquals(row.getId(), sessions.getByStreamId(live).getId());
                return rtpClosed();
            });
            assertInternalError(request(LIVE, "viewer", 200));
            assertFailedFirstPlay(live, zlm);
            verify(commands).inviteRealTimePlayWithCallId(anyString(), anyString(), anyString(), anyInt(), any());
        }
    }

    @Test
    void explicitRtpRejectionRetriesAndWaitsForExactSipConfirmation() throws Exception {
        try (var zlm = media()) {
            failAcquire(true);
            when(commands.sendBye(callId)).thenReturn(ResultDTOUtils.success());
            var rejected = new CloseRtpServerResult();
            rejected.setCode("-1");
            zlm.when(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)))
                .thenReturn(rejected, rtpClosed());
            assertInternalError(request(LIVE, "viewer", 200));
            var pending = sessions.getByStreamId(live);
            assertTrue(MediaEstablishmentRecovery.pending(pending.getExtend()));
            assertEquals(700003, request(LIVE, "viewer", 200).getIntValue("code"));
            assertFalse(sessions.confirmEstablishmentDialogEnded("another-call"));
            player.reconcileEstablishmentRecovery(pending);
            verify(regional, never()).releaseEstablishment(anyString(), anyLong(), anyString());
            assertTrue(sessions.confirmEstablishmentDialogEnded(callId));
            player.reconcileEstablishmentRecovery(sessions.getByStreamId(live));
            verify(commands).sendBye(callId);
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), eq(live)), times(2));
            verify(regional).releaseEstablishment(eq(live), eq(pending.getId()), anyString());
            assertEquals(FAILED, sessions.getByStreamId(live).getStatus());
            assertNull(sessions.getByStreamId(live).getExtend());
            verifyNoInteractions(bus);
        }
    }

    @Test
    void rejectedOpenNeverClosesAnExistingUnownedRtpListener() throws Exception {
        try (var zlm = media()) {
            var collision = new OpenRtpServerResult();
            collision.setCode("-300");
            zlm.when(() -> ZlmRestService.openRtpServer(any(), any(), any(OpenRtpServerReq.class))).thenReturn(collision);
            assertEquals(700001, request(LIVE, "viewer", 200).getIntValue("code"));
            zlm.verify(() -> ZlmRestService.closeRtpServer(any(), any(), anyString()), never());
            verifyNoInteractions(commands, bus);
            verify(regional).releaseEstablishment(eq(live), anyLong(), anyString());
            assertEquals(FAILED, sessions.getByStreamId(live).getStatus());
        }
    }

    @Test
    void sqliteQuotaGuardPreservesLeaseUntilExactRecoveryCompletes() throws Exception {
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(database);
        new io.github.lunasaw.voglander.repository.config.SqliteRegionalMediaSchemaMigrator(jdbc, database).migrate();
        var store = new io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository(jdbc);
        store.claim(new io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository.LeaseRow(
            live, device, NODE, "east", "GB_RECEIVE", "test", java.time.Instant.now()), 1);
        doAnswer(invocation -> {
            store.releaseEstablishment(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(regional).releaseEstablishment(anyString(), anyLong(), anyString());
        try (var zlm = media()) {
            failAcquire(true);
            when(commands.sendBye(callId)).thenReturn(ResultDTOUtils.success());
            assertInternalError(request(LIVE, "viewer", 200));
            var pending = sessions.getByStreamId(live);
            store.clearStalePending(2);
            store.releaseEstablishment(live, pending.getId() + 1, pending.getExtend());
            store.releaseEstablishment(live, pending.getId(), pending.getExtend() + "stale");
            assertEquals(1, store.allocations(10).size());
            assertTrue(sessions.confirmEstablishmentDialogEnded(callId));
            player.reconcileEstablishmentRecovery(sessions.getByStreamId(live));
            assertTrue(store.allocations(10).isEmpty());
            assertEquals(FAILED, sessions.getByStreamId(live).getStatus());
            verify(commands).sendBye(callId);
        }
    }

    private void failAcquire(boolean after) {
        doAnswer(new org.mockito.stubbing.Answer<Object>() {
            private boolean injected;

            @Override
            public Object answer(org.mockito.invocation.InvocationOnMock call) throws Throwable {
                if (injected) return call.callRealMethod();
                injected = true;
                if (after) call.callRealMethod();
                throw new IllegalStateException("Redis confirmation failed");
            }
        }).when(registry).acquire(anyString(), any(), any(), anyString(), any(), anyLong());
    }

    private void assertExpiration(String key, long limitSeconds) {
        long remaining = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertTrue(remaining > 0 && remaining <= TimeUnit.SECONDS.toMillis(limitSeconds));
    }

    private void assertInternalError(JSONObject result) {
        assertEquals(500, result.getIntValue("code"));
        assertEquals("系统异常，请稍后重试", result.getString("msg"));
        assertFalse(result.containsKey("data"));
    }

    private void assertFailedFirstPlay(String id, MockedStatic<ZlmRestService> zlm) {
        var row = sessions.getByStreamId(id);
        verify(commands).sendBye(row.getCallId());
        zlm.verify(() -> ZlmRestService.closeRtpServer(eq("http://media.invalid"), any(), eq(id)));
        verify(regional).releaseEstablishment(eq(id), anyLong(), anyString());
        assertEquals(FAILED, row.getStatus());
        sessions.onInviteOk(row.getCallId());
        assertEquals(FAILED, sessions.getByStreamId(id).getStatus());
        assertNoStream(id);
    }
}
