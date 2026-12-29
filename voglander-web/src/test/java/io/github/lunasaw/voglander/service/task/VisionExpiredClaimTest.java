package io.github.lunasaw.voglander.service.task;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.alibaba.fastjson2.JSON;

import io.github.lunasaw.voglander.BaseTest;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.service.task.TaskCompletionParticipant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskEventDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskProgressDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.BusinessTaskSseEventPublisher;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPersonNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionReleaseService;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionImageAssetStoreNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionZlmSnapshotNodeExecutor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercise the interval between lease expiry and the next recovery scan on the production SQLite schema. */
@TestPropertySource(properties = {
    "voglander.vision-runtime.enabled=true", "voglander.vision-runtime.python.enabled=true",
    "voglander.task.runtime-enabled=false",
    "voglander.vision-runtime.python.bundle-sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "voglander.vision-runtime.python.manifest-sha256=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "voglander.vision-runtime.python.model-asset-sha256=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
})
class VisionExpiredClaimTest extends BaseTest {
    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"presence","revision":1,
         "displayName":"Presence","entryNode":"snap","exitNodes":["report"],
         "nodes":[{"id":"report","kind":"event.reporter"},{"id":"person","kind":"yolo.person"},
         {"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
         {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
         {"from":"person","to":"report","fromPort":"result","toPort":"result"}]}
        """;
    private static final String STALE = "VISION_FENCING_TOKEN_STALE";
    private static final String ASSET = "asset_pending";
    private final Clock clock = Clock.systemDefaultZone();
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private VisionReleaseService releases;
    @Autowired private VisionPipelineTaskService pipelines;
    @Autowired private VisionPipelineExecutionManager vision;
    @Autowired private BizTaskManager tasks;
    @Autowired private BizTaskExecutionManager executions;
    @Autowired private BizTaskExecutionMapper mapper;
    @Autowired private BizTaskCompletionManager completions;
    @Autowired private LongTaskHandlerRegistry handlers;
    @MockitoBean private BusinessTaskSseEventPublisher events;
    @MockitoSpyBean private VisionZlmSnapshotNodeExecutor capture;
    @MockitoSpyBean private VisionImageAssetStoreNodeExecutor storage;
    @MockitoSpyBean private VisionPythonPersonNodeExecutor inference;
    private String taskId;
    private String executionId;
    private String frame;
    private int initialEvents;

    @BeforeEach
    void createPipeline() {
        jdbc.update("INSERT INTO tb_user(id,username,password) VALUES (17,'vision-observer',?)", UUID.randomUUID().toString());
        jdbc.update("INSERT INTO tb_role(id,role_name) VALUES (17,'vision-capture')");
        jdbc.update("INSERT INTO tb_user_role(user_id,role_id) VALUES (17,17)");
        assertEquals(3, jdbc.update("""
            INSERT INTO tb_role_menu(role_id,menu_id)
            SELECT 17,min(id) FROM tb_menu WHERE status=1 AND permission IN
                ('Device:Device:Query','Device:Cmd:Live','Image:Collection:Create') GROUP BY permission
            """));
        jdbc.update("""
            INSERT INTO tb_device(device_id,name,status,ip,port,server_ip)
            VALUES ('front','Front',1,'127.0.0.1',5060,'127.0.0.1')
            """);
        jdbc.update("INSERT INTO tb_device_channel(device_id,channel_id,status,name) VALUES ('front','door',1,'Door')");
        var release = releases.publish(17, 0, GRAPH);
        taskId = pipelines.create(17, "vision-expired-claim-01",
            new VisionPipelineTaskService.Request(release.releaseId(), "front", "door", 5, 900, 1));
        executionId = jdbc.queryForObject("SELECT execution_id FROM tb_biz_task_execution WHERE task_id=?", String.class, taskId);
        initialEvents = eventCount();
    }

    private BizTaskWorker worker(String token, Clock time) {
        var locks = mock(RedisLockUtil.class);
        when(locks.generateLockValue()).thenReturn("lock");
        when(locks.lock(anyString(), eq("lock"), eq(5))).thenReturn(true);
        return new BizTaskWorker(executions, tasks, handlers, completions, locks,
            new TransactionTemplate(transactions), time, "worker-" + token, 90, 5, () -> token);
    }

    private void storeFrame(String frameId) {
        frame = frameId;
        jdbc.update("""
            INSERT INTO tb_image_asset(asset_id,asset_name,storage_provider,storage_key,content_type,image_format,file_size,
                width,height,checksum,captured_at,ingested_at,owner_type,owner_id,retention_policy)
            VALUES(?,?,'LOCAL',?,'image/jpeg','JPEG',100,10,10,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'VISION_PIPELINE',?,'FRAME')
            """, ASSET, frame, frame, "d".repeat(64), taskId);
        jdbc.update("""
            INSERT INTO tb_image_asset_source(asset_id,source_type,source_system,source_entity_type,source_entity_id,source_task_id)
            VALUES(?,'VISION_FRAME','TEST','VISION_FRAME',?,?)
            """, ASSET, frame, taskId);
    }

    private void expire() {
        assertEquals(1, jdbc.update("""
            UPDATE tb_biz_task_execution SET lease_until=?
            WHERE execution_id=? AND claim_token='first' AND state='RUNNING' AND attempt_count=1 AND max_attempts=3
            """, LocalDateTime.now(clock).minusSeconds(5).toString(), executionId));
        clearInvocations(events);
    }

    private BizTaskExecutionDTO expiredClaim() {
        var command = worker("first", clock).claim(executionId);
        assertNotNull(command);
        var claim = new Claim(taskId, executionId, 1, command.getScheduleVersion(), command.getClaimToken());
        var session = vision.start(claim);
        storeFrame("frame_pending");
        vision.ready(claim, frame, "asset", ASSET, session.binding().planSha());
        expire();
        command.setUpdateTime(LocalDateTime.now(clock));
        return command;
    }

    @Test
    void delayedHeartbeatAndProgressCannotUseTheTimestampFromBeforeExpiry() {
        var claim = expiredClaim();
        var staleTime = LocalDateTime.now(clock).minusSeconds(30);
        claim.setHeartbeatAt(staleTime);
        claim.setUpdateTime(staleTime);
        claim.setLeaseUntil(staleTime.plusMinutes(1));
        assertFalse(executions.heartbeat(claim));
        assertEquals(0, mapper.updateProgress(executionId, claim.getClaimToken(), 1, 1, "late", 1,
            staleTime, taskId));
        assertEquals(0, mapper.markTerminal(executionId, claim.getClaimToken(), "FAILED", staleTime,
            null, null, null, STALE, "late frame", false, staleTime));
        assertStillRecoverable();
    }

    @Test
    void expiredProgressCannotAdvanceExecutionOrParent() {
        var claim = expiredClaim();
        var progress = new BizTaskProgressDTO();
        progress.setExecutionId(executionId);
        progress.setTaskId(taskId);
        progress.setClaimToken(claim.getClaimToken());
        progress.setCurrent(1L);
        progress.setTotal(1L);
        progress.setRevision(1L);
        progress.setReportedAt(claim.getUpdateTime());
        assertAll(() -> assertFalse(executions.updateProgress(progress)), this::assertStillRecoverable);
    }

    @Test
    void expiredAttemptCannotScheduleItsOwnRetry() {
        var command = expiredClaim();
        command.setNextAttemptTime(command.getUpdateTime().plusMinutes(1));
        command.setFailureCode("VISION_PYTHON_WORKER_TIMEOUT");
        assertAll(() -> assertFalse(executions.markRetryWait(command)), this::assertStillRecoverable);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "CANCELLED", "SUCCEEDED"})
    void markTerminalCannotReleaseAnExpiredClaim(String state) {
        var command = expiredClaim();
        var now = command.getUpdateTime();
        assertAll(() -> assertEquals(0, mapper.markTerminal(executionId, command.getClaimToken(), state,
            now, null, null, null, null, null, false, now)), this::assertStillRecoverable);
    }

    @Test
    void completeSuccessCasCannotReleaseAnExpiredClaim() {
        var command = expiredClaim();
        var now = command.getUpdateTime();
        assertAll(() -> assertEquals(0, mapper.completeSuccess(executionId, command.getClaimToken(), now,
            1L, 1L, "finished", 1L, null, null, "{}", now)), this::assertStillRecoverable);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "FAILED"})
    void completionRejectsExpiredClaimBeforeParticipantCountersAndEvents(String state) {
        var command = expiredClaim();
        command.setState(state);
        command.setFinishedAt(command.getUpdateTime());
        var event = new BizTaskEventDTO();
        event.setEventId(UUID.randomUUID().toString());
        event.setTaskId(taskId);
        event.setExecutionId(executionId);
        event.setOccurredAt(command.getFinishedAt());
        event.setEventType(state);
        event.setAttemptNo(1);
        event.setFromState("RUNNING");
        event.setToState(state);
        var participant = mock(TaskCompletionParticipant.class);
        assertAll(() -> {
            var rejected = assertThrows(ServiceException.class, () -> {
                if ("SUCCEEDED".equals(state)) {
                    completions.completeSuccess(command, TaskExecutionResult.success(null, null), participant, event);
                } else {
                    event.setFailureCode(STALE);
                    completions.completeFailure(command, STALE, "late frame", event);
                }
            });
            assertEquals(ServiceExceptionEnum.TASK_STATE_CONFLICT.getCode(), rejected.getCode());
        }, () -> verifyNoInteractions(participant), this::assertStillRecoverable);
    }

    private int eventCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tb_biz_task_event WHERE task_id=?", Integer.class, taskId);
    }

    private void assertStillRecoverable() {
        assertAll(
            () -> assertEquals("RUNNING", jdbc.queryForObject(
                "SELECT state FROM tb_biz_task_execution WHERE execution_id=?", String.class, executionId)),
            () -> assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
                WHERE e.execution_id=? AND e.claim_token='first' AND e.lease_until<? AND e.finished_at IS NULL
                  AND e.progress_revision=0 AND e.progress_current=0 AND e.failure_code IS NULL AND e.next_attempt_time IS NULL
                  AND t.state='RUNNING' AND t.success_count=0 AND t.failed_count=0 AND t.cancelled_count=0
                  AND t.progress_revision=0 AND t.progress_current=0
                """, Integer.class, executionId, LocalDateTime.now(clock).toString())),
            () -> assertEquals(frame, jdbc.queryForObject("""
                SELECT frame_id FROM tb_vision_pipeline_checkpoint
                WHERE task_id=? AND checkpoint_status='READY' AND image_asset_id=? AND fencing_token=1
                """, String.class, taskId, ASSET)),
            () -> assertEquals(initialEvents, eventCount()),
            () -> assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event WHERE task_id=?",
                Integer.class, taskId)),
            () -> verifyNoInteractions(events));
    }

    /** Intervene after the real checkpoint, just before the inference reply reaches the reporter. */
    private void onFirstReply(Runnable duringInference) {
        doReturn(VisionNodeResult.success(Map.of())).when(capture).execute(any(), any(), any());
        doAnswer(call -> {
            VisionNodeExecutionContext context = call.getArgument(0);
            storeFrame(context.frameId());
            return VisionNodeResult.success(Map.of("imageAssetRef", ASSET));
        }).when(storage).execute(any(), any(), any());
        doAnswer(call -> {
            VisionNodeExecutionContext context = call.getArgument(0);
            assertEquals(frame, context.frameId());
            if (context.attempt() == 1) {
                assertEquals("READY", jdbc.queryForObject(
                    "SELECT checkpoint_status FROM tb_vision_pipeline_checkpoint WHERE task_id=?", String.class, taskId));
                duringInference.run();
            }
            return VisionNodeResult.success(Map.of("hasPerson", true, "imageAssetRef", ASSET,
                "observedAt", context.observedAt().toString()));
        }).when(inference).execute(any(), any(), any());
    }

    @Test
    void lateWorkerCannotFailTheTaskBeforeRecoveryResumesTheReadyFrame() {
        onFirstReply(this::expire);
        try {
            worker("first", clock).execute(executionId);
        } catch (ServiceException conflict) {
            // The completion transaction may surface a stale claim to the dispatcher.
            assertEquals(ServiceExceptionEnum.TASK_STATE_CONFLICT.getCode(), conflict.getCode());
        }
        verify(inference).execute(any(), any(), any());
        assertStillRecoverable();

        new BizTaskLeaseRecovery(executions, clock, 10, 1, 2).recoverExpiredLeases();
        var retry = executions.getForClaim(executionId);
        assertAll(
            () -> assertEquals("RETRY_WAIT", retry.getState()),
            () -> assertEquals("LEASE_EXPIRED", retry.getFailureCode()),
            () -> assertEquals(1, retry.getAttemptCount()),
            () -> assertNotNull(retry.getNextAttemptTime()),
            () -> assertNull(retry.getClaimToken()),
            () -> assertNull(retry.getLeaseUntil()),
            () -> assertEquals(initialEvents, eventCount()));

        worker("second", Clock.offset(clock, Duration.ofSeconds(3))).execute(executionId);
        verify(capture, times(1)).execute(any(), any(), any());
        verify(storage, times(1)).execute(any(), any(), any());
        verify(inference, times(2)).execute(any(), any(), any());
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
            JOIN tb_vision_pipeline_checkpoint c ON c.execution_id=e.execution_id
            WHERE e.execution_id=? AND e.state='SUCCEEDED' AND e.attempt_count=2
              AND t.state='COMPLETED' AND t.success_count=1 AND t.failed_count=0
              AND c.checkpoint_status='COMPLETED' AND c.fencing_token=2 AND c.frame_id=? AND c.image_asset_id=?
            """, Integer.class, executionId, frame, ASSET));
        assertEquals(initialEvents + 1, eventCount());
    }

    @ParameterizedTest(name = "first attempt persisted progress before expiry = {0}")
    @ValueSource(booleans = {false, true})
    void recoveryCompletesWithFinalFrameProgressWithoutReplay(boolean reported) {
        var first = worker("first", clock).claim(executionId);
        assertNotNull(first);
        var claim = new Claim(taskId, executionId, 1, first.getScheduleVersion(), first.getClaimToken());
        var session = vision.start(claim);
        storeFrame("frame_done");
        vision.ready(claim, frame, "asset", ASSET, session.binding().planSha());
        vision.finish(claim, frame, null, false);

        // The frame is durable before the scheduler reports its progress.
        var progress = new BizTaskProgressDTO();
        progress.setTaskId(taskId);
        progress.setExecutionId(executionId);
        progress.setClaimToken(claim.token());
        progress.setCurrent(1L);
        progress.setTotal(0L);
        progress.setRevision(1L);
        progress.setReportedAt(LocalDateTime.now(clock));
        if (!reported) expire();
        assertEquals(reported, executions.updateProgress(progress));
        if (reported) expire();
        assertEquals(reported ? 1L : 0L, executions.getForClaim(executionId).getProgressCurrent());
        assertEquals(reported ? 1L : 0L, tasks.getForExecution(taskId).getProgressCurrent());

        new BizTaskLeaseRecovery(executions, clock, 10, 1, 2).recoverExpiredLeases();
        assertEquals("RETRY_WAIT", executions.getForClaim(executionId).getState());
        clearInvocations(capture, storage, inference);
        doThrow(new AssertionError("completed frame replayed")).when(capture).execute(any(), any(), any());
        worker("second", Clock.offset(clock, Duration.ofSeconds(3))).execute(executionId);

        verifyNoInteractions(capture, storage, inference);
        var execution = executions.getForClaim(executionId);
        var task = tasks.getForExecution(taskId);
        assertAll(
            () -> assertEquals(2, execution.getAttemptCount()),
            () -> assertEquals("SUCCEEDED", execution.getState()),
            () -> assertEquals("COMPLETED", task.getState()),
            () -> assertEquals(1, task.getSuccessCount()),
            () -> assertEquals(1L, execution.getProgressCurrent(), "execution progress"),
            () -> assertEquals(1L, task.getProgressCurrent(), "parent progress"),
            () -> assertEquals(1, JSON.parseObject(execution.getResultSummary()).getIntValue("frames")),
            () -> assertEquals(1, JSON.parseObject(task.getResultSummary()).getIntValue("frames")),
            () -> assertEquals(1, jdbc.queryForObject("""
                SELECT p.last_frame_seq FROM tb_vision_pipeline_task p
                JOIN tb_vision_pipeline_checkpoint c ON c.task_id=p.task_id
                WHERE p.task_id=? AND c.execution_id=? AND c.checkpoint_status='COMPLETED'
                  AND c.frame_id=? AND c.image_asset_id=? AND c.fencing_token=1
                """, Integer.class, taskId, executionId, frame, ASSET)),
            () -> assertEquals(initialEvents + 1, eventCount()),
            () -> assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM tb_biz_task_event WHERE execution_id=? AND event_type='SUCCEEDED' AND attempt_no=2
                """, Integer.class, executionId)),
            () -> assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_vision_plugin_event WHERE task_id=?",
                Integer.class, taskId)));
    }

    @Test
    void liveClaimStillBlocksAfterRevocation() {
        onFirstReply(() -> assertEquals(1, jdbc.update("""
            DELETE FROM tb_role_menu WHERE role_id=17 AND menu_id IN
                (SELECT id FROM tb_menu WHERE permission='Device:Cmd:Live')
            """)));
        worker("first", clock).execute(executionId);
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
            JOIN tb_vision_pipeline_task p ON p.task_id=t.task_id
            JOIN tb_vision_pipeline_checkpoint c ON c.execution_id=e.execution_id
            WHERE e.execution_id=? AND e.state='FAILED' AND e.failure_code='VISION_TASK_BLOCKED'
              AND t.state='FAILED' AND t.failed_count=1 AND t.cancelled_count=0
              AND p.runtime_health='BLOCKED' AND p.blocked_reason='VISION_TASK_BLOCKED'
              AND c.checkpoint_status='FAILED' AND c.image_asset_id IS NULL
            """, Integer.class, executionId));
        assertEquals(initialEvents + 1, eventCount());
    }

    @Test
    void liveClaimStillCompletesCooperativeCancellation() {
        onFirstReply(() -> assertEquals(1, jdbc.update(
            "UPDATE tb_biz_task SET state='CANCELLING' WHERE task_id=?", taskId)));
        worker("first", clock).execute(executionId);
        assertEquals(1, jdbc.queryForObject("""
            SELECT COUNT(*) FROM tb_biz_task_execution e JOIN tb_biz_task t ON t.task_id=e.task_id
            JOIN tb_vision_pipeline_checkpoint c ON c.execution_id=e.execution_id
            WHERE e.execution_id=? AND e.state='CANCELLED' AND e.failure_code IS NULL
              AND t.state='CANCELLED' AND t.cancelled_count=1 AND t.failed_count=0
              AND c.checkpoint_status='CANCELLED' AND c.image_asset_id IS NULL
            """, Integer.class, executionId));
        assertEquals(initialEvents + 1, eventCount());
    }
}
