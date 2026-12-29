package io.github.lunasaw.voglander.service.live;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import io.github.lunasaw.voglander.BaseAsyncTest;
import io.github.lunasaw.voglander.common.constant.media.MediaSessionConstant.Status;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MediaSessionDTO;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.MediaSessionManager;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.voglander.service.live.dto.LiveStartDTO;
import io.github.lunasaw.voglander.service.live.protocol.MediaEstablishResult;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolHandler;
import io.github.lunasaw.voglander.service.live.protocol.MediaProtocolRouter;
import io.github.lunasaw.voglander.web.api.live.controller.LivePlayController;
import io.github.lunasaw.zlm.api.ZlmRestService;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.node.service.NodeService;

/** #369 仅替换外部信令与媒体，按生产单参回调核对首播占位行、Redis 和详情。 */
@EnabledIfSystemProperty(named = "voglander.test.mock-redis", matches = "false")
@Execution(ExecutionMode.SAME_THREAD)
class LiveInviteOkTimingTest extends BaseAsyncTest {

    @Autowired private MediaPlayService player;
    @Autowired private LivePlayController controller;
    @Autowired private LiveStreamRegistry registry;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private StringRedisTemplate redis;
    @MockitoSpyBean private MediaSessionManager sessions;
    @MockitoBean private TaskScheduler scheduler;
    @MockitoBean private DeviceChannelManager channels;
    @MockitoBean private NodeService nodes;
    @MockitoBean private MediaProtocolRouter router;
    @MockitoBean private CloudRecordingService recording;

    private final String device = "dev-369-" + UUID.randomUUID();
    private final String stream = "gb_live_" + device + "_ch";
    private final String call = "call-" + device;
    private final String other = "other-" + device;
    private final MediaProtocolHandler protocol = mock(MediaProtocolHandler.class);
    private final MediaEstablishResult result = spy(MediaEstablishResult.success(call, "127.0.0.1", 40000));
    private Long placeholderId;

    @BeforeEach
    void prepare() {
        ZlmNode node = new ZlmNode();
        node.setServerId("node-369");
        when(nodes.selectNode()).thenReturn(node);
        when(channels.getDtoByDeviceId(device, "ch")).thenReturn(new DeviceChannelDTO());
        when(router.resolveForDevice(device)).thenReturn(protocol);
    }

    @AfterEach
    void cleanup() {
        registry.remove(stream);
        redis.delete(List.of("live:invite_ok:" + call, "live:invite_ok:" + other, "live:invite_ok:" + stream));
        jdbc.update("DELETE FROM tb_media_session WHERE stream_id = ? OR call_id IN (?, ?)", stream, call, other);
    }

    private void start(Runnable duringCommand) {
        var started = requestStart(duringCommand);
        assertEquals(stream, started.getStreamId());
        assertEquals(call, started.getCallId());
        assertEquals(Status.ACTIVE, started.getStatus());
    }

    private LivePlayDTO requestStart(Runnable duringCommand) {
        when(protocol.establish(any())).thenAnswer(invocation -> {
            var row = sessions.getByStreamId(stream);
            assertEquals(Status.INVITING, row.getStatus());
            assertEquals(stream, row.getCallId());
            placeholderId = row.getId();
            duringCommand.run();
            registry.completeFuture(stream);
            return result;
        });
        LiveStartDTO request = new LiveStartDTO();
        request.setDeviceId(device);
        request.setChannelId("ch");
        try (var ignored = mockStatic(ZlmRestService.class)) {
            return player.startLive(request);
        }
    }

    @Test
    void okBeforeCommandReturns() {
        start(() -> sessions.onInviteOk(call));
        assertSurvivesGc();
    }

    @Test
    void okBeforeBackfill() {
        // 命令已返回，编排刚拿到真实 Call-ID，尚未开始回填。
        doAnswer(invocation -> {
            String real = (String) invocation.callRealMethod();
            assertEquals(stream, sessions.getByStreamId(stream).getCallId());
            sessions.onInviteOk(real);
            return real;
        }).when(result).getCallId();
        start(() -> {});
        assertSurvivesGc();
    }

    @Test
    void okAfterBackfill() {
        start(() -> {});
        assertEquals(Status.INVITING, sessions.getByCallId(call).getStatus());
        assertEquals(placeholderId, sessions.onInviteOk(call));
        assertEquals(placeholderId, sessions.onInviteOk(call));
        assertSurvivesGc();
    }

    @Test
    void backfillDuringMiss() throws Exception {
        CountDownLatch missed = new CountDownLatch(1);
        CountDownLatch written = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertNull(invocation.callRealMethod());
            missed.countDown();
            assertTrue(written.await(10, TimeUnit.SECONDS));
            return null;
        }).doCallRealMethod().when(sessions).getByCallId(call);
        FutureTask<Long> ok = new FutureTask<>(() -> sessions.onInviteOk(call));
        try {
            start(() -> {
                new Thread(ok, "invite-ok-369").start();
                try {
                    assertTrue(missed.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            });
        } finally {
            written.countDown();
        }
        ok.get(10, TimeUnit.SECONDS);
        assertSurvivesGc();
    }

    @Test
    void mediaReadyWithoutOkTimesOut() {
        start(() -> {});
        assertEquals(Status.INVITING, sessions.getByCallId(call).getStatus());
        assertEquals(1, ageAndScan());
        assertEquals(Status.FAILED, sessions.getByCallId(call).getStatus());
        sessions.onInviteOk(call);
        assertEquals(Status.FAILED, sessions.getByStreamId(stream).getStatus());
        assertTrue(activeRows().isEmpty());
    }

    @Test
    void unrelatedOkDoesNotActivateStream() {
        start(() -> {
            assertNull(sessions.onInviteOk(other));
            sessions.onInviteOk(stream);
        });
        assertNull(sessions.getByCallId(other));
        assertEquals(Status.INVITING, sessions.getByCallId(call).getStatus());
        assertEquals(1, ageAndScan());
        assertEquals(Status.FAILED, sessions.getByStreamId(stream).getStatus());
        long ttl = redis.getExpire("live:invite_ok:" + other);
        assertTrue(ttl > 0 && ttl <= 120);
    }

    @Test
    void replacedPlaceholderRejectsOldBackfill() {
        // 同名流已换成新的占位行，旧请求即使收到媒体就绪也不能获取播放引用。
        var replacementId = new AtomicReference<Long>();
        var error = assertThrows(ServiceException.class, () -> requestStart(() -> {
            assertNull(sessions.onInviteOk(call));
            var replacement = sessions.getByStreamId(stream);
            assertTrue(sessions.deleteOne(replacement));
            replacement.setId(null);
            replacementId.set(sessions.add(replacement));
        }));
        assertEquals(ServiceExceptionEnum.STREAM_NOT_READY.getCode(), error.getCode());
        verify(sessions).backfillCallIdByStreamId(stream, call, placeholderId);
        var row = sessions.getByStreamId(stream);
        assertEquals(replacementId.get(), row.getId());
        assertNotEquals(placeholderId, row.getId());
        assertEquals(stream, row.getCallId());
        assertEquals(Status.INVITING, row.getStatus());
        assertNull(sessions.getByCallId(call));
        assertNull(registry.getSession(stream));
        assertEquals(0, registry.getRef(stream));
    }

    @Test
    void closeDuringOkCannotReviveSession() {
        start(() -> {});
        doAnswer(invocation -> {
            var row = (MediaSessionDTO) invocation.callRealMethod();
            assertEquals(Status.INVITING, row.getStatus());
            sessions.forceClose(row.getId());
            return row;
        }).doCallRealMethod().when(sessions).getByCallId(call);
        sessions.onInviteOk(call);
        assertEquals(Status.CLOSED, sessions.getByCallId(call).getStatus());
        assertTrue(activeRows().isEmpty());
    }

    private int ageAndScan() {
        assertEquals(1, jdbc.update("UPDATE tb_media_session SET create_time = ? WHERE id = ?",
            LocalDateTime.now().minusMinutes(4), placeholderId));
        return sessions.markTimeoutInvitingAsFailed(LocalDateTime.now().minusMinutes(2));
    }

    private List<Long> activeRows() {
        return sessions.getActiveSessions().stream().filter(row -> stream.equals(row.getStreamId()))
            .map(MediaSessionDTO::getId).toList();
    }

    private void assertSurvivesGc() {
        var before = sessions.getByCallId(call);
        int expired = ageAndScan();
        var row = sessions.getByStreamId(stream);
        var cache = registry.getSession(stream);
        var detail = controller.get(stream).getData();
        assertAll(
            () -> assertEquals(Status.ACTIVE, before.getStatus()),
            () -> assertEquals(0, expired),
            () -> assertEquals(placeholderId, row.getId()),
            () -> assertEquals(call, row.getCallId()),
            () -> assertEquals(device, row.getDeviceId()),
            () -> assertEquals("ch", row.getChannelId()),
            () -> assertEquals(Status.ACTIVE, row.getStatus()),
            () -> assertEquals(List.of(placeholderId), activeRows()),
            () -> assertEquals(Status.ACTIVE, cache.getStatus()),
            () -> assertEquals(call, cache.getCallId()),
            () -> assertEquals(1, registry.getRef(stream)),
            () -> assertEquals(Status.ACTIVE, detail.getStatus()),
            () -> assertEquals(call, detail.getCallId()),
            () -> assertEquals(1, detail.getRefCount()),
            () -> assertFalse(redis.hasKey("live:invite_ok:" + call)));
    }
}
