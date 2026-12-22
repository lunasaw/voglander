package io.github.lunasaw.voglander.web.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.luna.common.dto.ResultDTOUtils;

import io.github.lunasaw.gb28181.common.entity.response.DeviceRecord;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ArchiveInfoTransport;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ChannelArchiveCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.alarm.VoglanderServerAlarmCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.config.VoglanderServerConfigCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.device.VoglanderServerDeviceCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.guard.VoglanderServerGuardCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.media.VoglanderServerMediaCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.ptz.VoglanderServerPtzCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command.record.VoglanderServerRecordCommand;
import io.github.lunasaw.voglander.intergration.wrapper.gb28181.talk.GbTalkService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.auth.ZlmHookAuthService;
import io.github.lunasaw.voglander.intergration.wrapper.zlm.impl.VoglanderZlmHookServiceImpl;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaAdmissions;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaHealth;
import io.github.lunasaw.voglander.manager.cluster.RegionalMediaStore;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaNodeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.*;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisCache;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository.AuditRow;
import io.github.lunasaw.voglander.repository.cluster.RegionalMediaRepository;
import io.github.lunasaw.voglander.service.command.impl.GbDeviceCommandService;
import io.github.lunasaw.voglander.service.live.CaptureReferences;
import io.github.lunasaw.voglander.service.live.DeviceRecordingService;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.LiveStreamEventListener;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.MediaPlayService;
import io.github.lunasaw.voglander.service.live.impl.MediaPlayServiceImpl;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.live.assembler.LiveWebAssembler;
import io.github.lunasaw.voglander.web.api.live.controller.GbTalkController;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.voglander.web.api.live.controller.PlaybackController;
import io.github.lunasaw.voglander.web.api.orchestration.RegionalMediaController;
import io.github.lunasaw.voglander.web.api.orchestration.RegionalMediaProperties;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.filter.RepeatableFilter;
import io.github.lunasaw.voglander.web.filter.TraceFilter;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.voglander.web.interceptor.impl.SameUrlDataInterceptor;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.hook.controller.ZlmHookController;
import io.github.lunasaw.zlm.node.NodeSupplier;
import io.github.lunasaw.zlm.node.service.NodeService;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.OverridingClassLoader;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** Media requests and assertions from the pinned private v4 export. */
@SpringJUnitWebConfig(MediaWorkflow.Config.class)
@TestPropertySource(properties = {"token.header=Authorization", "zlm.hook-enable=true", "zlm.enable=true"})
class MediaWorkflow {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({ResourcesConfig.class, JwtAuthInterceptor.class, SameUrlDataInterceptor.class, GlobalExceptionHandler.class,
        RegionalMediaController.class, RegionalMediaProperties.class, RegionalMediaStore.class, RegionalMediaAdmissions.class,
        LivePlayController.class, LiveWebAssembler.class, PlaybackController.class, GbDeviceCommandService.class,
        ZlmHookController.class, ZlmRequestBindingConfig.class, ZlmHookAuthService.class,
        VoglanderZlmHookServiceImpl.class, LiveStreamEventListener.class,
        DeviceRecordingService.class, GbTalkController.class, GbTalkService.class, AuthenticatedUserResolver.class})
    static class Config {
        // Isolate the candidate's static WHEP client, as in MediaStateContractTest.
        @Bean MediaPlayService player(HttpClient transport) throws Exception {
            String type = MediaPlayServiceImpl.class.getName();
            var loader = new OverridingClassLoader(MediaPlayServiceImpl.class.getClassLoader()) {
                @Override protected boolean isEligibleForOverriding(String name) {
                    return name.equals(type) || name.startsWith(type + "$");
                }
            };
            try (var factory = mockStatic(HttpClient.class)) {
                var builder = mock(HttpClient.Builder.class, RETURNS_SELF);
                when(builder.build()).thenReturn(transport);
                factory.when(HttpClient::newBuilder).thenReturn(builder);
                var service = (MediaPlayService) Class.forName(type, true, loader).getConstructor().newInstance();
                assertSame(transport, ReflectionTestUtils.getField(service, "WHEP"));
                return service;
            }
        }

        @Bean AsyncTaskExecutor zlmTaskExecutor() { return Runnable::run; }
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
        @Bean Executor scheduledExecutorService() { return Runnable::run; }
    }

    @MockitoBean AuthService auth;
    @MockitoBean RedisCache cache;
    @MockitoBean MediaNodeManager nodes;
    @MockitoBean DeviceManager devices;
    @MockitoBean DeviceChannelManager channels;
    @MockitoBean CascadePlatformManager platforms;
    @MockitoBean CascadeChannelManager bindings;
    @MockitoBean MediaSessionManager sessions;
    @MockitoBean RegionalMediaHealth health;
    @MockitoBean RegionalMediaRepository database;
    @MockitoBean CaptureReferences references;
    @MockitoBean NodeService nodeService;
    @MockitoBean NodeSupplier nodeSupplier;
    @MockitoBean LiveStreamRegistry.Establishment registry;
    @MockitoBean MediaProtocolRouter router;
    @MockitoBean RedisLockUtil locks;
    @MockitoBean SseEventBus events;
    @MockitoBean StringRedisTemplate redis;
    @MockitoBean VoglanderServerAlarmCommand alarm;
    @MockitoBean VoglanderServerConfigCommand config;
    @MockitoBean VoglanderServerDeviceCommand device;
    @MockitoBean VoglanderServerPtzCommand ptz;
    @MockitoBean VoglanderServerRecordCommand record;
    @MockitoBean VoglanderServerGuardCommand guard;
    @MockitoBean ArchiveInfoTransport control;
    @MockitoBean StreamProxyManager proxies;
    @MockitoBean HttpClient transport;
    @MockitoBean VoglanderServerMediaCommand sip;
    @MockitoBean ChannelArchiveCommand archive;
    @MockitoBean RecordInfoCacheManager replies;

    private MockMvc mvc;
    private final List<AuditRow> history = new ArrayList<>();
    private String body = "";

    @BeforeEach
    void setUp(@Autowired WebApplicationContext context) {
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setStatus(1);
        admin.setPermissions(List.of("Device:Cmd:Live", "Device:Cmd:Broadcast"));
        when(auth.getUserByToken("synthetic")).thenReturn(admin);
        mvc = MockMvcBuilders.webAppContextSetup(context)
            .addFilters(new TraceFilter(), new RepeatableFilter()).build();
        when(database.policyBody()).thenAnswer(i -> Optional.of(body));
        when(database.incrementEpoch()).thenReturn(true);
        when(database.replacePolicy(anyLong(), anyLong(), anyString())).thenAnswer(i -> {
            assertEquals(history.size(), i.getArgument(0, Long.class).longValue());
            assertEquals(history.size() + 1, i.getArgument(1, Long.class).longValue());
            body = i.getArgument(2);
            return true;
        });
        doAnswer(i -> {
            assertEquals("1", i.getArgument(1));
            history.add(0, new AuditRow(i.getArgument(0), i.getArgument(1), Instant.ofEpochMilli(i.getArgument(2)),
                i.getArgument(3)));
            return null;
        }).when(database).appendAudit(anyLong(), anyString(), anyLong(), anyString());
        when(database.audit(anyInt())).thenAnswer(i -> List.copyOf(history));
    }

    void topologyConflict() throws Exception {
        var replay = new MediaReplay(mvc);
        for (int step = 2; step <= 10; step++) {
            var response = replay.run(9147918, step);
            if (step == 8) replay.bind("prevPolicy", JSON.toJSONString(response.get("data")));
        }
        assertTrue(history.isEmpty());
        verify(database, never()).replacePolicy(anyLong(), anyLong(), anyString());
        replay.verify(9, 8, 28);
    }

    void planAndRestoreTopology() throws Exception {
        var replay = new MediaReplay(mvc);
        var node = replay.body(9148038, 2).toJavaObject(MediaNodeDTO.class);
        node.setStatus(1);
        when(nodes.getDTOByServerId(node.getServerId())).thenReturn(node);
        var device = replay.body(9148038, 5).toJavaObject(DeviceDTO.class);
        when(devices.getDtoByDeviceId(device.getDeviceId())).thenReturn(device);
        for (int step = 6; step <= 17; step++) replay.run(9148038, step);
        assertEquals(4, history.size());
        verify(database, never()).claim(any(), anyLong());
        verify(database, times(4)).replacePolicy(anyLong(), anyLong(), anyString());
        replay.verify(12, 6, 36);
    }

    void invalidPlayback() throws Exception {
        var replay = new MediaReplay(mvc);
        for (int step = 2; step <= 6; step++) replay.run(9147927, step);
        verifyNoInteractions(registry, control, sip, archive, locks);
        replay.verify(5, 5, 15);
    }

    void liveAndTalkBoundaries() throws Exception {
        var replay = new MediaReplay(mvc);
        for (int step = 2; step <= 13; step++) replay.run(9147917, step);
        verify(registry).getSession("910027");
        verify(sessions).getActiveSessions();
        verifyNoInteractions(control, sip, archive, locks);
        replay.verify(12, 12, 36);
    }

    private final MediaProtocolHandler peer = mock(MediaProtocolHandler.class);
    private MediaSessionDTO row;
    private LiveSessionInfo cached;
    private LiveStreamRegistry.ReadyFuture ready;
    private long refs;
    private long serial;

    @SuppressWarnings("unchecked")
    private void prepare(MediaReplay replay, JSONObject source) {
        var channel = source.toJavaObject(DeviceChannelDTO.class);
        when(channels.getDtoByDeviceId(channel.getDeviceId(), channel.getChannelId())).thenReturn(channel);
        var node = replay.body(9148038, 2).toJavaObject(ZlmNode.class);
        when(nodeService.selectNode()).thenReturn(node);
        when(nodeService.getAvailableNode(node.getServerId())).thenReturn(node);
        when(router.resolveForDevice(channel.getDeviceId())).thenReturn(peer);
        when(peer.supportsPlayback()).thenReturn(true);
        when(locks.generateLockValue()).thenReturn("lock");
        when(locks.tryLock(anyString(), eq("lock"), anyInt(), anyInt())).thenReturn(true);
        when(locks.lock(anyString(), eq("lock"), anyInt())).thenReturn(true);
        when(locks.renew(anyString(), eq("lock"), anyInt())).thenReturn(true);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));

        when(sessions.getByStreamId(anyString())).thenAnswer(i ->
            row != null && row.getStreamId().equals(i.getArgument(0)) ? row : null);
        when(sessions.add(any())).thenAnswer(i -> {
            assertNull(cached);
            row = i.getArgument(0);
            row.setId(++serial);
            return serial;
        });
        doAnswer(i -> {
            assertEquals(row.getStreamId(), i.getArgument(0));
            ready = i.getArgument(3);
            return null;
        }).when(registry).registerFuture(anyString(), eq(node.getServerId()), eq("rtp"), any());
        when(peer.establish(any())).thenAnswer(i -> {
            assertTrue(ready.confirmFromHook());
            return MediaEstablishResult.success("call-" + serial, "127.0.0.1", 21001);
        });
        when(sessions.backfillCallIdByStreamId(anyString(), anyString(), anyLong())).thenAnswer(i -> {
            assertEquals(row.getStreamId(), i.getArgument(0));
            assertEquals(row.getId(), i.getArgument(2, Long.class));
            row.setCallId(i.getArgument(1));
            return row.getId();
        });
        when(registry.getSnapshot(anyString())).thenAnswer(i ->
            new LiveStreamRegistry.Snapshot(cached, cached == null ? null : JSON.toJSONString(cached)));
        when(registry.acquire(anyString(), any(), any(), anyString(), any(), eq(3600L))).thenAnswer(i -> {
            assertEquals(row.getStreamId(), i.getArgument(0));
            assertSame(cached, i.getArgument(1, LiveStreamRegistry.Snapshot.class).info());
            if (cached == null) cached = i.getArgument(2);
            assertEquals(cached.getCallId(), row.getCallId());
            return ++refs;
        });
        when(registry.getSession(anyString())).thenAnswer(i ->
            row != null && row.getStreamId().equals(i.getArgument(0)) ? cached : null);
        when(registry.getRef(anyString())).thenAnswer(i -> refs);
        when(registry.decRef(anyString())).thenAnswer(i -> {
            assertTrue(refs > 0);
            assertEquals(row.getStreamId(), i.getArgument(0));
            return --refs;
        });
        when(sessions.forceClose(anyLong())).thenAnswer(i -> {
            assertEquals(row.getId(), i.getArgument(0, Long.class));
            row.setStatus(MediaSessionConstant.Status.CLOSED);
            return row.getId();
        });
        doAnswer(i -> {
            assertEquals(row.getStreamId(), i.getArgument(0));
            assertEquals(MediaSessionConstant.Status.CLOSED, row.getStatus());
            assertEquals(0, refs);
            cached = null;
            return null;
        }).when(registry).remove(anyString());
    }

    private Object urls(org.mockito.invocation.InvocationOnMock call) {
        assertEquals("getPlaybackUrls", call.getMethod().getName());
        var req = call.getArgument(2, MediaReq.class);
        var host = java.net.URI.create(call.getArgument(0));
        String path = "/" + req.getApp() + "/" + req.getStream();
        var urls = new PlayUrl();
        urls.setRtsp("rtsp://" + host.getHost() + ":554" + path);
        urls.setHttpFlv(host + path + ".live.flv");
        return ServerResponse.success(urls);
    }

    private void bindSession(MediaReplay replay, JSONObject response) {
        assertEquals(0, response.get("code"));
        var data = response.getJSONObject("data");
        replay.bind("gbStream", data.getString("streamId"));
        replay.bind("gbCall", data.getString("callId"));
        replay.bind("lastPlayback", data.getString("streamId"));
        assertEquals(row.getCallId(), data.getString("callId"));
    }

    @SuppressWarnings("unchecked")
    void liveReferencesAndOfflineHook() throws Exception {
        var replay = new MediaReplay(mvc);
        prepare(replay, replay.body(9148021, 2));
        var answer = mock(HttpResponse.class);
        when(answer.statusCode()).thenReturn(201);
        when(answer.body()).thenReturn("v=0\r\ns=synthetic-answer\r\n");
        doReturn(answer).when(transport).send(any(), any());
        try (var sdk = mockStatic(ZlmRestService.class, this::urls)) {
            bindSession(replay, replay.run(9148021, 2));
            for (int n : List.of(3, 4, 5, 6, 7, 8, 13, 14, 15, 16)) replay.run(9148021, n);
        }
        verify(peer).establish(any());
        verify(peer).terminate(argThat(t -> row.getCallId().equals(t.getCallId())));
        verify(transport).send(argThat(r -> r.uri().getQuery().equals("app=rtp&stream=" + row.getStreamId())), any());
        assertNull(cached);
        replay.verify(11, 6, 33);
    }

    void playbackSessionAndControls() throws Exception {
        var replay = new MediaReplay(mvc);
        var target = replay.body(9148022, 2);
        prepare(replay, target);
        var item = new DeviceRecord.RecordItem();
        item.setDeviceId(target.getString("channelId"));
        item.setName("Lab-Record-1");
        item.setStartTime(target.getString("startTime"));
        item.setEndTime(target.getString("endTime"));
        var report = new DeviceRecord();
        report.setSumNum(1);
        report.setRecordList(List.of(item));
        String device = target.getString("deviceId");
        when(archive.query(device, item.getDeviceId(), item.getStartTime(), item.getEndTime())).thenReturn("sn");
        when(replies.get(device, "sn")).thenReturn(JSON.toJSONString(report));
        var observed = new ArrayList<String>();
        when(control.send(anyString(), anyString(), eq(7))).thenAnswer(i -> {
            assertEquals(row.getCallId(), i.getArgument(0));
            observed.add(i.getArgument(1));
            return CompletableFuture.completedFuture(200);
        });
        try (var sdk = mockStatic(ZlmRestService.class, this::urls)) {
            for (int n : List.of(2, 3, 4, 5, 7, 9, 10, 11, 12, 13, 15, 17, 18)) {
                var response = replay.run(9148022, n);
                if (n == 3 || n == 11) bindSession(replay, response);
            }
        }
        assertEquals(4, observed.size());
        assertTrue(observed.get(0).startsWith("PAUSE"));
        assertTrue(observed.get(1).startsWith("PLAY"));
        assertTrue(observed.get(2).contains("12"));
        assertTrue(observed.get(3).contains("2.0"));
        verify(peer, times(2)).terminate(any());
        assertNull(cached);
        replay.verify(13, 6, 39);
    }

    void talkAdmissionAudioAndRelease() throws Exception {
        var source = new MediaReplay(mvc);
        var camera = source.body(9148023, 3).toJavaObject(DeviceDTO.class);
        var channel = source.body(9148023, 5).toJavaObject(DeviceChannelDTO.class);
        String deviceId = camera.getDeviceId();
        String channelId = channel.getChannelId();
        camera.setStatus(0);
        when(devices.getDtoByDeviceId(deviceId)).thenReturn(camera);
        when(channels.getDtoByDeviceId(deviceId, channelId)).thenReturn(channel);
        when(sip.inviteTalk(eq(deviceId), eq(channelId), eq(camera.getIp()), eq(21001), anyString(), eq(true)))
            .thenReturn(ResultDTOUtils.success("mock-call"));

        // Drive the actual encoder/decoder on explicit ticks. The peer answers each frame with one PCMA silence packet.
        var udp = mock(DatagramChannel.class, RETURNS_SELF);
        var socket = mock(DatagramSocket.class);
        when(udp.socket()).thenReturn(socket);
        when(socket.getLocalPort()).thenReturn(21001);
        var packet = new AtomicReference<byte[]>();
        var peerAddress = new InetSocketAddress(camera.getIp(), 21002);
        when(udp.send(any(), eq(peerAddress))).thenAnswer(i -> {
            ByteBuffer frame = i.getArgument(0);
            assertEquals(172, frame.remaining());
            byte[] reply = new byte[frame.remaining()];
            frame.get(reply);
            assertEquals(8, reply[1] & 127);
            Arrays.fill(reply, 12, reply.length, (byte) 0xd5);
            assertNull(packet.getAndSet(reply));
            return reply.length;
        });
        when(udp.receive(any())).thenAnswer(i -> {
            byte[] frame = packet.getAndSet(null);
            if (frame == null) return null;
            i.getArgument(0, ByteBuffer.class).put(frame);
            return peerAddress;
        });
        var talk = new GbTalkService(sip, devices, channels, deviceId + "/" + channelId, camera.getIp(), camera.getIp());
        try (var sockets = mockStatic(DatagramChannel.class)) {
            sockets.when(() -> DatagramChannel.open(StandardProtocolFamily.INET)).thenReturn(udp);
            var controller = new GbTalkController(talk, new AuthenticatedUserResolver(auth));
            var replay = new MediaReplay(MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(new JwtAuthInterceptor(auth))
                .addFilters(new TraceFilter(), new RepeatableFilter()).build());
            replay.run(9148023, 6);
            verifyNoInteractions(sip, udp);
            source.bind("talkDev", "1");
            camera.setStatus(source.body(9148023, 7).getInteger("status"));
            replay.run(9148023, 10);
            var opened = replay.run(9148023, 11);
            assertEquals(0, opened.get("code"));
            replay.bind("gbTalk", opened.getJSONObject("data").getString("id"));
            assertTrue(talk.inviteOk("mock-call", channelId,
                "v=0\r\nc=IN IP4 " + camera.getIp() + "\r\nm=audio 21002 RTP/AVP 8\r\na=sendrecv\r\n"));
            for (int step = 12; step <= 14; step++) replay.run(9148023, step);
            ReflectionTestUtils.invokeMethod(talk, "tick");
            assertNotNull(packet.get());
            ReflectionTestUtils.invokeMethod(talk, "tick");
            for (int step = 15; step <= 18; step++) replay.run(9148023, step);
            verify(udp).close();
            verify(sip).sendBye("mock-call");
            replay.verify(10, 6, 25);
        } finally {
            ReflectionTestUtils.invokeMethod(talk, "shutdown");
        }
    }
}
