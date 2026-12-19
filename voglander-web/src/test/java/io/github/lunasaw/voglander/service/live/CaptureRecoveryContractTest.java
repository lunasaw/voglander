package io.github.lunasaw.voglander.service.live;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageCollectionConfigDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionConfigManager;
import io.github.lunasaw.voglander.service.live.CaptureReferences.Receipt;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.service.image.CaptureStreamLeaseService;
import io.github.lunasaw.voglander.service.live.impl.MediaPlayServiceImpl;
import io.github.lunasaw.voglander.web.api.live.assembler.LiveWebAssembler;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.entity.ServerResponse;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.node.service.NodeService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;

/** Replay the live read contract over real acquisition, GC and playback services with external state mocked. */
class CaptureRecoveryContractTest {
    private static final String DEVICE = "34020000001320000458";
    private static final String CHANNEL = "34020000001310000458";
    private static final String STREAM = "gb_live_" + DEVICE + "_" + CHANNEL;
    private static final String DETAIL = "/api/v1/live/" + STREAM;
    private final MediaPlayServiceImpl player = new MediaPlayServiceImpl();
    private final LiveSessionGcService gc = new LiveSessionGcService();
    private final RedisLiveStreamRegistry registry = mock(RedisLiveStreamRegistry.class);
    private final CaptureStreamLeaseService leases = new CaptureStreamLeaseService(player, registry);
    private final MediaSessionManager sessions = mock(MediaSessionManager.class);
    private final RedisLockUtil locks = mock(RedisLockUtil.class);
    private final LiveSessionInfo info = new LiveSessionInfo();
    private final MediaSessionDTO row = new MediaSessionDTO();
    private final AtomicLong refs = new AtomicLong(1);
    private final BizTaskExecutionDTO execution = new BizTaskExecutionDTO();
    private final Map<String, Receipt> receipts = new HashMap<>();
    private final LongTaskContext context = mock(LongTaskContext.class);
    private final BizTaskExecutionManager executions = mock(BizTaskExecutionManager.class);
    private final BizTaskDTO task = new BizTaskDTO();
    private final ImageCollectionConfigDTO config = new ImageCollectionConfigDTO();
    private final CloudRecordingService recording = mock(CloudRecordingService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        JSONObject sample = contract("baseline").getJSONObject("data");
        assertEquals(STREAM, sample.getString("streamId"));
        row.setStreamId(STREAM);
        row.setId(458L);
        row.setDeviceId(DEVICE);
        row.setChannelId(CHANNEL);
        row.setCallId(sample.getString("callId"));
        row.setSessionType(MediaSessionConstant.Type.PLAY);
        row.setStatus(MediaSessionConstant.Status.ACTIVE);
        row.setNodeServerId("node");
        row.setCreateTime(LocalDateTime.MAX);
        info.setNodeServerId("node");
        info.setCallId(row.getCallId());
        info.setStatus(row.getStatus());
        info.setSessionType(row.getSessionType());
        info.setEstablishmentId("first");
        info.setPlayUrlsJson(sample.getString("playUrls"));
        when(sessions.getByStreamId(STREAM)).thenReturn(row);
        when(sessions.getActiveSessions()).thenReturn(List.of(row));
        var channels = mock(DeviceChannelManager.class);
        when(channels.getDtoByDeviceId(DEVICE, CHANNEL)).thenReturn(new DeviceChannelDTO());
        when(locks.generateLockValue()).thenAnswer(inv -> java.util.UUID.randomUUID().toString());
        when(locks.tryLock(anyString(), anyString(), anyInt(), anyInt())).thenReturn(true);
        when(locks.lock(anyString(), anyString(), anyInt())).thenReturn(true);
        when(registry.getSession(STREAM)).thenReturn(info);
        when(registry.getSnapshot(STREAM)).thenAnswer(inv -> new LiveStreamRegistry.Snapshot(info, JSON.toJSONString(info)));
        when(registry.getRef(STREAM)).thenAnswer(inv -> refs.get());
        when(registry.acquire(eq(STREAM), any(), any(), any(), any(), anyLong())).thenAnswer(inv -> refs.incrementAndGet());
        when(registry.decRef(STREAM)).thenAnswer(inv -> {
            long count = refs.decrementAndGet();
            if (count < receipts.size()) receipts.clear();
            return count;
        });
        when(registry.acquireCapture(any(), any(), any(), any(), eq(3600L))).thenAnswer(inv -> {
            Receipt receipt = inv.getArgument(0);
            assertEquals(receipt, JSON.parseObject(JSON.toJSONString(receipt), Receipt.class));
            assertNull(receipts.putIfAbsent(receipt.acquisition(), receipt));
            return refs.incrementAndGet();
        });
        when(registry.captures(STREAM)).thenAnswer(inv -> List.copyOf(receipts.values()));
        when(registry.releaseCapture(any(), any(), any(), eq(3600L), eq(90))).thenAnswer(inv -> {
            Receipt receipt = inv.getArgument(0);
            return receipts.remove(receipt.acquisition(), receipt) ? refs.decrementAndGet() : -1L;
        });
        setField(player, "deviceChannelManager", channels);
        var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        for (Object service : List.of(player, gc)) {
            setField(service, "mediaSessionManager", sessions);
            setField(service, "redisLockUtil", locks);
            setField(service, "stringRedisTemplate", redis);
        }
        setField(player, "liveStreamRegistry", registry);
        setField(gc, "mediaPlayService", player);
        setField(gc, "establishmentRecovery", player);
        var controller = new LivePlayController();
        setField(controller, "mediaPlayService", player);
        setField(controller, "liveWebAssembler", new LiveWebAssembler());
        var auth = mock(AuthService.class);
        var viewer = new UserDTO();
        viewer.setPermissions(List.of("Device:Cmd:Live"));
        when(auth.getUserByToken("viewer")).thenReturn(viewer);
        when(auth.getUserByToken("member")).thenReturn(new UserDTO());
        mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(new JwtAuthInterceptor(auth)).build();
        execution.setExecutionId("execution");
        execution.setTaskId("task");
        execution.setAttemptCount(1);
        execution.setState("RUNNING");
        execution.setClaimToken("owner");
        when(context.taskId()).thenReturn("task");
        when(context.executionId()).thenReturn("execution");
        when(context.attempt()).thenAnswer(inv -> execution.getAttemptCount());
        when(executions.getForClaim("execution")).thenReturn(execution);
        var tasks = mock(BizTaskManager.class);
        task.setTaskId("task");
        task.setTaskType("IMAGE_COLLECTION");
        when(tasks.getForExecution("task")).thenReturn(task);
        var configs = mock(ImageCollectionConfigManager.class);
        config.setTaskId("task");
        config.setDeviceId(DEVICE);
        config.setChannelId(CHANNEL);
        when(configs.getByTaskId("task")).thenReturn(config);
        setField(player, "captureReferences", new CaptureReferences(tasks, executions, configs));
        setField(player, "cloudRecordingService", recording);
    }

    @Test
    void reclaimsOnlyAfterConfirmedLossAndLateCloseIsIdempotent() throws Exception {
        detail("baseline");
        var abandoned = leases.acquireForTask(DEVICE, CHANNEL, context);
        task.setState("CANCELLING");
        execution.setLeaseUntil(LocalDateTime.MIN);
        gc.gc();
        detail("active");
        execution.setLeaseUntil(null);
        gc.gc();
        detail("active");
        execution.setState("RETRY_WAIT");
        execution.setClaimToken(null);
        gc.gc();
        detail("recovered");
        gc.gc();
        abandoned.close();
        detail("recovered");
        verify(registry, never()).decRef(any());
        verify(recording, times(1)).reconcile(eq("node"), eq(STREAM), any());
        var path = "/api/v1/live/stop";
        var response = mvc.perform(post(path).servletPath(path).contentType("application/json")
            .header("Authorization", "Bearer viewer").content(bytes("stop-request")))
            .andExpect(status().isOk()).andReturn().getResponse();
        assertEquals(contract("stop-ok"), JSON.parseObject(response.getContentAsByteArray()));
        detail("zero");
    }

    @Test
    void retryReclaimsOnlyPreviousAttemptBeforeReusingTheViewer() throws Exception {
        var old = leases.acquireForTask(DEVICE, CHANNEL, context);
        execution.setAttemptCount(2);
        try (var next = leases.acquireForTask(DEVICE, CHANNEL, context)) {
            detail("active");
            old.close();
            gc.gc();
            detail("active");
            assertEquals(2, receipts.values().iterator().next().owner().attempt());
        }
        detail("recovered");
        assertTrue(receipts.isEmpty());
    }

    @Test
    void replacementAndUnknownOwnershipNeverAuthorizeReclamation() throws Exception {
        var old = leases.acquireForTask(DEVICE, CHANNEL, context);
        execution.setState("FAILED");
        execution.setClaimToken(null);
        for (String unknown : List.of("PENDING", "MISSED", "UNKNOWN")) {
            execution.setState(unknown);
            gc.gc();
        }
        execution.setState("FAILED");
        task.setTaskType("OTHER");
        gc.gc();
        task.setTaskType("IMAGE_COLLECTION");
        config.setChannelId("elsewhere");
        gc.gc();
        config.setChannelId(CHANNEL);
        execution.setTaskId("different");
        gc.gc();
        execution.setTaskId("task");
        row.setId(459L);
        gc.gc();
        row.setId(458L);
        row.setNodeServerId("new-node");
        gc.gc();
        row.setNodeServerId("node");
        row.setCallId("different");
        gc.gc();
        row.setCallId(info.getCallId());
        info.setEstablishmentId("another-generation");
        gc.gc();
        old.close();
        detail("active");
        verify(registry, never()).releaseCapture(any(), any(), any(), anyLong(), anyInt());
        verify(registry, never()).decRef(any());
    }

    @Test
    void lookupFailureOrMissingTaskPreservesBothUntilRecheck() throws Exception {
        leases.acquireForTask(DEVICE, CHANNEL, context);
        execution.setState("CANCELLED");
        execution.setClaimToken(null);
        when(executions.getForClaim("execution")).thenThrow(new IllegalStateException()).thenReturn(null).thenReturn(execution);
        gc.gc();
        detail("active");
        gc.gc();
        detail("active");
        gc.gc();
        detail("recovered");
    }

    @Test
    void normalCloseAndAnonymousStopCannotChargeANewViewer() throws Exception {
        var current = leases.acquireForTask(DEVICE, CHANNEL, context);
        current.close();
        current.close();
        detail("recovered");
        var old = leases.acquireForTask(DEVICE, CHANNEL, context);
        player.stopLive(STREAM);
        player.stopLive(STREAM);
        detail("zero");
        LiveStartDTO viewer = new LiveStartDTO();
        viewer.setDeviceId(DEVICE);
        viewer.setChannelId(CHANNEL);
        player.startLive(viewer);
        old.close();
        execution.setState("SUCCEEDED");
        execution.setClaimToken(null);
        gc.gc();
        detail("baseline");
    }

    @Test
    void noTaskOrHistoricalSnapshotIsSweptWithoutEvidence() throws Exception {
        info.setEstablishmentId(null);
        try (var lease = leases.acquireForTask(DEVICE, CHANNEL, context)) {
            execution.setState("FAILED");
            execution.setClaimToken(null);
            gc.gc();
            detail("active");
            verify(registry, never()).acquireCapture(any(), any(), any(), any(), anyLong());
        }
        detail("baseline");
    }

    @Test
    void invalidUrlsReleaseOnlyTheirOwnCapture() throws Exception {
        String urls = info.getPlayUrlsJson();
        info.setPlayUrlsJson(null);
        assertThrows(ServiceException.class, () -> leases.acquireForTask(DEVICE, CHANNEL, context));
        info.setPlayUrlsJson(urls);
        detail("baseline");
        assertTrue(receipts.isEmpty());
        verify(registry, never()).decRef(any());
    }

    @Test
    void deniedReadersCannotMutateAReference() throws Exception {
        var anonymous = mvc.perform(get(DETAIL).servletPath(DETAIL)).andExpect(status().isUnauthorized())
            .andReturn().getResponse();
        assertEquals(contract("unauth"), JSON.parseObject(anonymous.getContentAsByteArray()));
        var denied = mvc.perform(get(DETAIL).servletPath(DETAIL).header("Authorization", "Bearer member"))
            .andExpect(status().isForbidden()).andReturn().getResponse();
        assertEquals(contract("forbidden"), JSON.parseObject(denied.getContentAsByteArray()));
        verify(registry, never()).getSession(any());
        detail("baseline");
    }

    @Test
    void firstCaptureAbandonedBeforeAnyViewerReturnsToZeroAndAwaitsIdleGc() throws Exception {
        refs.set(0);
        when(registry.getSnapshot(STREAM)).thenReturn(new LiveStreamRegistry.Snapshot(null, null))
            .thenAnswer(inv -> new LiveStreamRegistry.Snapshot(info, JSON.toJSONString(info)));
        when(sessions.getByStreamId(STREAM)).thenReturn(null, null, row);
        when(sessions.add(any())).thenReturn(row.getId());
        when(locks.renew(anyString(), anyString(), anyInt())).thenReturn(true);
        var nodes = mock(NodeService.class);
        var node = new ZlmNode();
        node.setServerId("node");
        when(nodes.selectNode()).thenReturn(node);
        setField(player, "nodeService", nodes);
        var router = mock(MediaProtocolRouter.class);
        var protocol = mock(MediaProtocolHandler.class);
        when(router.resolveForDevice(DEVICE)).thenReturn(protocol);
        setField(player, "mediaProtocolRouter", router);
        doAnswer(inv -> {
            ((LiveStreamRegistry.ReadyFuture) inv.getArgument(3)).complete(null);
            return null;
        }).when(registry).registerFuture(eq(STREAM), any(), any(), any());
        when(protocol.establish(any())).thenReturn(MediaEstablishResult.success(row.getCallId(), "127.0.0.1", 40000));
        try (var media = mockStatic(ZlmRestService.class)) {
            var urls = JSON.parseObject(info.getPlayUrlsJson(), PlayUrl.class);
            media.when(() -> ZlmRestService.getPlaybackUrls(any(), any(), any(MediaReq.class)))
                .thenReturn(ServerResponse.success(urls));
            leases.acquireForTask(DEVICE, CHANNEL, context);
        }
        Receipt captured = receipts.values().iterator().next();
        assertEquals(captured.generation(), captured.acquisition());
        info.setEstablishmentId(captured.generation());
        detail("baseline");
        execution.setState("FAILED");
        execution.setClaimToken(null);
        gc.gc();
        gc.gc();
        detail("zero");
        verify(registry).releaseCapture(eq(captured), any(), any(), eq(3600L), eq(90));
        verify(protocol, never()).terminate(any());
    }

    @Test
    void twoDifferentCapturesDoNotDisplaceAnActiveBorrower() throws Exception {
        var original = leases.acquireForTask(DEVICE, CHANNEL, context);
        var peer = new BizTaskExecutionDTO();
        peer.setTaskId("task");
        peer.setExecutionId("peer");
        peer.setAttemptCount(1);
        peer.setState("RUNNING");
        when(context.executionId()).thenReturn("peer");
        when(executions.getForClaim("peer")).thenReturn(peer);
        var active = leases.acquireForTask(DEVICE, CHANNEL, context);
        assertEquals(3, refs.get());
        execution.setState("SUCCEEDED");
        execution.setClaimToken(null);
        gc.gc();
        original.close();
        detail("active");
        assertEquals("peer", receipts.values().iterator().next().owner().executionId());
        active.close();
        detail("baseline");
    }

    @Test
    void busyStreamAndInterruptedReleaseDoNotCompensateTwice() throws Exception {
        var original = leases.acquireForTask(DEVICE, CHANNEL, context);
        execution.setClaimToken(null);
        execution.setState("FAILED");
        when(locks.lock(eq("live:lock:" + STREAM), anyString(), anyInt())).thenReturn(false, true);
        gc.gc();
        detail("active");
        doAnswer(inv -> {
            Receipt received = inv.getArgument(0);
            assertTrue(receipts.remove(received.acquisition(), received));
            refs.decrementAndGet();
            throw new IllegalStateException("reply lost");
        }).doReturn(-1L).when(registry).releaseCapture(any(), any(), any(), anyLong(), anyInt());
        gc.gc();
        detail("recovered");
        original.close();
        gc.gc();
        detail("recovered");
        verify(registry, never()).decRef(any());
    }

    @Test
    void registryProcessesEntireCompactPageAndRejectsMismatchedKeys() {
        var redis = mock(StringRedisTemplate.class);
        var real = new RedisLiveStreamRegistry();
        setField(real, "stringRedisTemplate", redis);
        var owner = new CaptureReferences.Owner("task", "execution", 1);
        var data = new java.util.ArrayList<String>();
        for (int i = 1; i <= 41; i++) {
            String id = "a" + i;
            data.add(id);
            data.add(JSON.toJSONString(new Receipt(owner, STREAM, 458L, "call-458", "node", "gen", id)));
        }
        data.addAll(List.of("malformed", "invalid", "mismatch", data.get(3)));
        when(redis.execute(any(org.springframework.data.redis.core.script.RedisScript.class), anyList())).thenReturn(data);
        var page = real.captures(STREAM);
        assertEquals(41, page.size());
        assertEquals("a41", page.get(40).acquisition());
    }

    private void detail(String name) throws Exception {
        var response = mvc.perform(get(DETAIL).servletPath(DETAIL).header("Authorization", "Bearer viewer"))
            .andExpect(status().isOk()).andReturn().getResponse();
        JSONObject actual = JSON.parseObject(response.getContentAsByteArray());
        JSONObject expected = contract(name);
        assertEquals(expected.getInteger("code"), actual.getInteger("code"));
        assertEquals(expected.getString("msg"), actual.getString("msg"));
        JSONObject data = actual.getJSONObject("data");
        JSONObject fields = expected.getJSONObject("data");
        for (String field : List.of("streamId", "callId", "status", "refCount")) {
            assertEquals(fields.get(field), data.get(field), name + " " + field);
        }
        assertEquals(expected, actual);
    }

    private static byte[] bytes(String name) throws Exception {
        Path path = Path.of("scripts/backend-regression/capture-458");
        if (!Files.isDirectory(path)) path = Path.of("..").resolve(path);
        return Files.readAllBytes(path.resolve(name + ".json"));
    }

    private static JSONObject contract(String name) throws Exception {
        return JSON.parseObject(bytes(name));
    }
}
