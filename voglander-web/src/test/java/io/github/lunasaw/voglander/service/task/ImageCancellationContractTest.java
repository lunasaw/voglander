package io.github.lunasaw.voglander.service.task;

import static io.github.lunasaw.voglander.service.task.ImageCancellationExamples.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import com.alibaba.fastjson2.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.voglander.client.domain.image.SnapshotContent;
import io.github.lunasaw.voglander.client.domain.image.StagedImage;
import io.github.lunasaw.voglander.client.domain.image.StoredImage;
import io.github.lunasaw.voglander.client.service.image.ImageStorageService;
import io.github.lunasaw.voglander.client.service.image.MediaSnapshotAdapter;
import io.github.lunasaw.voglander.common.constant.device.DeviceConstant;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.enums.image.ImageFormatEnum;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceChannelDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageCollectionConfigDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionConfigManager;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.repository.cache.redis.RedisLockUtil;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.service.image.ImageDomainMetrics;
import io.github.lunasaw.voglander.service.live.CaptureReferences;
import io.github.lunasaw.voglander.service.live.LiveSessionInfo;
import io.github.lunasaw.voglander.service.live.LiveStreamRegistry;
import io.github.lunasaw.voglander.service.live.dto.LivePlayDTO;
import io.github.lunasaw.zlm.entity.PlayUrl;
import io.github.lunasaw.voglander.service.image.CaptureStreamLeaseService;
import io.github.lunasaw.voglander.service.image.ImageCollectionCompletionParticipant;
import io.github.lunasaw.voglander.service.image.ImageCollectionTaskHandler;
import io.github.lunasaw.voglander.service.image.ImageValidationService;
import io.github.lunasaw.voglander.service.image.VerifiedImage;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionOperations;

class ImageCancellationContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1700000060000L), ZoneId.systemDefault());
    private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    private static final String TASK_PATH = "/api/v1/business-tasks/task-459";
    private static final String EXECUTIONS = "/api/v1/business-task-executions/";
    private final DeviceExportStoreMock store = new DeviceExportStoreMock();
    private final BizTaskDO task = new BizTaskDO();
    private final BizTaskExecutionDO row = new BizTaskExecutionDO();
    private final CaptureReferences.Source media = mock(CaptureReferences.Source.class);
    private final ImageDomainMetrics metrics = mock(ImageDomainMetrics.class);
    private int references = 1;
    private Runnable duringAcquire = () -> {};
    private Runnable afterClaim = () -> {};
    private final MediaSnapshotAdapter camera = mock(MediaSnapshotAdapter.class);
    private final ImageStorageService storage = mock(ImageStorageService.class);
    private final ImageValidationService validation = mock(ImageValidationService.class);
    private final ImageCollectionCompletionParticipant participant = mock(ImageCollectionCompletionParticipant.class);
    private final List<BusinessTaskSseEvent> notifications = new ArrayList<>();
    private final Clock workerClock = mock(Clock.class);
    private MockedStatic<Clock> clock;
    private MockMvc mvc;
    private BizTaskWorker worker;
    private BizTaskCompletionManager completion;
    private int commits;
    private int rollbacks;

    @BeforeEach
    void setup() throws Exception {
        clock = mockStatic(Clock.class, CALLS_REAL_METHODS);
        clock.when(Clock::systemDefaultZone).thenReturn(CLOCK);
        seedTask();
        cancellationWrites();
        completion = transactionalCompletion();
        var registry = new LongTaskHandlerRegistry(List.of(imageHandler()));
        var lock = mock(RedisLockUtil.class);
        when(lock.generateLockValue()).thenReturn("lock");
        when(lock.lock(anyString(), anyString(), anyInt())).thenReturn(true);
        when(workerClock.getZone()).thenReturn(CLOCK.getZone());
        when(workerClock.instant()).thenReturn(CLOCK.instant().minusSeconds(60), CLOCK.instant());
        worker = new BizTaskWorker(store.executionManager, store.taskManager, registry, completion, lock,
            TransactionOperations.withoutTransaction(), workerClock, "worker", 90, 10, () -> "claim");
        doAnswer(i -> notifications.add(i.getArgument(0))).when(store.bus).publishEvent(any(Object.class));
        when(store.taskWrites.transitionState(any(), anyInt(), any(), any(), any())).thenAnswer(i -> {
            if (!task.getTaskId().equals(i.getArgument(0)) || !task.getVersion().equals(i.getArgument(1))
                || !i.<List<String>>getArgument(2).contains(task.getState())) return 0;
            task.setState(i.getArgument(3));
            task.setUpdateTime(i.getArgument(4));
            task.setVersion(task.getVersion() + 1);
            return 1;
        });
        var auth = mock(AuthService.class);
        when(auth.getUserByToken("owner")).thenReturn(user(1L, "Task:Query", "Task:Control", "Image:Collection:Control"));
        when(auth.getUserByToken("reader")).thenReturn(user(2L, "Task:Query"));
        var controller = new BusinessTaskController(store.taskManager, store.executionManager, store.eventManager, registry,
            new BusinessTaskWebAssembler(), new BizTaskCreateService(registry, store.taskManager, CLOCK),
            new AuthenticatedUserResolver(auth), new BusinessTaskAuthorizationService());
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        Object proxy = factory.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(proxy).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }

    @AfterEach
    void close() {
        clock.close();
    }

    @Test
    void postDuringSnapshotThenReadTaskExecutionAndTimeline() throws Exception {
        String raw = CANCEL + CANCEL_REQUEST + EXECUTION + FORBIDDEN + FORBIDDEN_REQUEST + MISSING + PERIODIC
            + STALE + STALE_REQUEST + TASK + UNAUTH + UNAUTH_REQUEST;
        assertEquals("6eb7c0acd66dcb8ee6aec8186c85da3e58722aa914e69ea3607a05b197134131",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))));
        expect(cancel(UNAUTH_REQUEST), null, 401, UNAUTH);
        expect(cancel(FORBIDDEN_REQUEST), "reader", 403, FORBIDDEN);
        expect(cancel(STALE_REQUEST), "owner", 409, STALE);
        assertEquals(4, task.getVersion());
        assertEquals("RUNNING", task.getState());
        assertTrue(notifications.isEmpty());
        expect(get(EXECUTIONS + "absent"), "owner", 404, MISSING);
        when(camera.capture(any())).thenAnswer(i -> {
            assertEquals("RUNNING", row.getState());
            expect(cancel(CANCEL_REQUEST), "owner", 200, CANCEL);
            return snapshot();
        });
        worker.execute(row.getExecutionId());
        assertEquals("CANCELLED", row.getState());
        expect(get(TASK_PATH), "owner", 200, TASK);
        expect(get(EXECUTIONS + row.getExecutionId()), "owner", 200, EXECUTION);
        verify(storage).discardStaged("stage");
        assertCancellationCommitted();
        verify(storage, never()).promote(any());
        verifyNoInteractions(participant, validation);
    }

    @Test
    void periodicCancellationAfterInspectionPreservesPreviousSuccessAndClearsRetryFailure() throws Exception {
        task.setTaskMode("FIXED_RATE");
        task.setScheduleStartTime(task.getCreateTime().minusMinutes(1));
        task.setScheduleEndTime(task.getCreateTime());
        task.setIntervalSeconds(60L);
        task.setSuccessCount(1);
        task.setPlannedCount(2);
        row.setFailureCode("IMAGE_HANDLER_FAILED");
        row.setFailureMessage("previous retry");
        row.setRetryable(true);
        when(validation.inspect(any(), anyLong(), any(), anyLong(), anyLong())).thenAnswer(i -> {
            task.setState("CANCELLING");
            task.setVersion(5);
            row.setVersion(19); // Heartbeat moved the row after claim.
            return new VerifiedImage(ImageFormatEnum.JPEG, "image/jpeg", 1, 1, 1);
        });
        worker.execute(row.getExecutionId());
        assertEquals(20, row.getVersion());
        expect(get(TASK_PATH), "owner", 200, PERIODIC);
        expect(get(EXECUTIONS + row.getExecutionId()), "owner", 200, EXECUTION);
        verify(storage, never()).promote(any());
        verify(storage).discardStaged("stage");
        assertCancellationCommitted();
    }

    @Test
    void initialPollStopsBeforeLeaseAndDoesNotEraseHistoricalFailure() {
        afterClaim = () -> task.setState("CANCELLING");
        task.setTaskMode("FIXED_RATE");
        task.setFailedCount(1);
        task.setPlannedCount(4);
        task.setLastFailureCode("PRIOR_FAILURE");
        task.setLastFailureMessage("already failed");
        worker.execute(row.getExecutionId());
        assertEquals("CANCELLED", row.getState());
        assertEquals("CANCELLING", task.getState());
        assertNull(task.getCompletedTime());
        assertEquals(1, task.getFailedCount());
        assertEquals(1, task.getCancelledCount());
        assertEquals("PRIOR_FAILURE", task.getLastFailureCode());
        assertEquals("already failed", task.getLastFailureMessage());
        verifyNoInteractions(camera, storage, participant);
        when(store.taskWrites.selectCancellingTaskIds()).thenReturn(List.of(task.getTaskId()));
        when(store.taskWrites.finishCancellation(any(), any())).thenAnswer(i -> {
            task.setState("CANCELLED");
            task.setCancelledCount(task.getPlannedCount() - task.getFailedCount());
            return 1;
        });
        new BusinessTaskCancellationReconciler(store.taskManager).run();
        verify(store.taskWrites).cancelPendingExecutions(task.getTaskId(), NOW);
        assertEquals(3, task.getCancelledCount());
        assertEquals(1, store.events.size());
    }

    @Test
    void cancellationDuringLeaseAcquisitionStopsBeforeSnapshot() {
        duringAcquire = () -> task.setState("CANCELLING");
        worker.execute(row.getExecutionId());
        assertCancellationCommitted();
        verifyNoInteractions(camera, storage, participant);
    }

    @Test
    void scheduledAtTimeKeepsTheExistingHandlerFailureAndMetric() {
        task.setTaskMode("AT_TIME");
        duringAcquire = () -> task.setState("CANCELLING");
        worker.execute(row.getExecutionId());
        assertEquals(1, task.getFailedCount());
        assertEquals(0, task.getCancelledCount());
        assertEquals("FAILED", row.getState());
        verify(metrics).handler("FAILED", "720003");
        assertEquals(1, references);
    }

    @Test
    void sameCodeFromRealCameraErrorIsStillAFailure() throws Exception {
        when(camera.capture(any())).thenAnswer(i -> {
            task.setState("CANCELLING");
            throw new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT)
                .setDetailMessage("Task cancellation has been requested");
        });
        worker.execute(row.getExecutionId());
        assertEquals("FAILED", row.getState());
        assertEquals(1, task.getFailedCount());
        assertEquals(0, task.getCancelledCount());
        assertEquals("IMAGE_HANDLER_FAILED", task.getLastFailureCode());
        assertEquals("FAILED", store.events.get(0).getEventType());
        verify(metrics).handler("FAILED", "720003");
        assertEquals(1, references);
    }

    @Test
    void retryableCameraErrorBeforeAConfirmedSignalStillRetries() throws Exception {
        row.setMaxAttempts(2);
        when(camera.capture(any())).thenAnswer(i -> {
            task.setState("CANCELLING");
            throw new IOException("camera unavailable");
        });
        worker.execute(row.getExecutionId());
        assertEquals("RETRY_WAIT", row.getState());
        assertNotNull(row.getNextAttemptTime());
        assertEquals(0, task.getFailedCount());
        assertEquals(0, task.getCancelledCount());
        assertTrue(store.events.isEmpty());
        assertEquals(1, references);
    }

    @Test
    void promotionWinningTheRaceKeepsItsResult() throws Exception {
        when(storage.promote(any())).thenAnswer(i -> {
            task.setState("CANCELLING");
            return new StoredImage("images/completed.jpg", 1);
        });
        worker.execute(row.getExecutionId());
        assertEquals("SUCCEEDED", row.getState());
        assertEquals("IMAGE_ASSET", row.getResultRefType());
        assertNotNull(row.getResultRefId());
        assertEquals(1, task.getSuccessCount());
        assertEquals(0, task.getCancelledCount());
        verify(participant).complete(any(), any());
        verify(storage, never()).delete(any());
        assertEquals(1, references);
    }

    @Test
    void contextIdentityCannotBeForgedByWrappingRethrowingOrPolling() {
        var current = context(() -> true);
        var other = context(() -> true);
        assertTrue(current.cancellationToken().isCancellationRequested());
        var signal = assertThrows(ServiceException.class, current.cancellationToken()::throwIfCancellationRequested);
        assertTrue(ClaimedCancellationToken.isImageCancellation(current, signal));
        assertFalse(ClaimedCancellationToken.isImageCancellation(other, signal));
        assertFalse(ClaimedCancellationToken.isImageCancellation(current, new RuntimeException(signal)));
        var broken = context(() -> { throw signal; });
        assertSame(signal, assertThrows(ServiceException.class, broken.cancellationToken()::throwIfCancellationRequested));
        assertFalse(ClaimedCancellationToken.isImageCancellation(broken, signal));
    }

    private ClaimedTaskContext context(java.util.function.BooleanSupplier supplier) {
        return new ClaimedTaskContext(task.getTaskId(), row.getExecutionId(), "claim", 1, 0, 0, 0,
            CLOCK, ignored -> {}, () -> true, new ClaimedCancellationToken(supplier, true));
    }

    @ParameterizedTest
    @ValueSource(strings = {"expired", "owner", "token", "attempt", "success", "result", "parent", "mode", "type", "full", "schedule", "point"})
    void staleOrOutOfScopeCancellationNeverWrites(String cause) {
        var claim = worker.claim(row.getExecutionId());
        task.setState("CANCELLING");
        switch (cause) {
            case "expired" -> row.setLeaseUntil(NOW);
            case "owner" -> row.setWorkerNode("later-worker");
            case "token" -> row.setClaimToken("later-token");
            case "attempt" -> row.setAttemptCount(2);
            case "success" -> row.setState("SUCCEEDED");
            case "result" -> row.setResultRefId("already-promoted");
            case "parent" -> task.setState("RUNNING");
            case "mode" -> task.setTaskMode("AT_TIME");
            case "type" -> task.setTaskType("DATA_EXPORT");
            case "schedule" -> task.setScheduleVersion(2);
            case "point" -> row.setScheduleVersion(2);
            case "full" -> task.setSuccessCount(1);
            default -> fail(cause);
        }
        assertThrows(ServiceException.class, () -> completion.completeImageCancellation(claim, "worker", NOW));
        assertEquals(0, commits);
        assertEquals(1, rollbacks);
        verify(store.attempts, never()).cancelClaimedImage(any(), anyInt(), any());
        assertNoCancellation();
    }

    @ParameterizedTest
    @ValueSource(strings = {"execution", "parent", "event"})
    void failedConditionalWriteRollsBackEverythingAndDoesNotBecomeFailure(String conflict) {
        afterClaim = () -> task.setState("CANCELLING");
        switch (conflict) {
            case "execution" -> doReturn(0).when(store.attempts).cancelClaimedImage(any(), anyInt(), any());
            case "parent" -> doReturn(0).when(store.taskWrites).applyImageCancellation(any(), anyInt(), any(), any(), any());
            case "event" -> doReturn(0).when(store.journal).insertIfAbsent(any());
            default -> fail(conflict);
        }
        assertThrows(ServiceException.class, () -> worker.execute(row.getExecutionId()));
        assertEquals(1, rollbacks);
        assertEquals(0, commits);
        assertEquals("RUNNING", row.getState());
        assertEquals("claim", row.getClaimToken());
        assertEquals("CANCELLING", task.getState());
        assertEquals(0, task.getFailedCount());
        assertNoCancellation();
    }

    @Test
    void busyCommitPathRechecksClaimAndNeverRerunsTheCapture() throws Exception {
        when(camera.capture(any())).thenAnswer(i -> {
            task.setState("CANCELLING");
            return snapshot();
        });
        var busy = new org.springframework.jdbc.UncategorizedSQLException("insert", null,
            new java.sql.SQLException("SQLITE_BUSY_SNAPSHOT", null, 517));
        doThrow(busy).doAnswer(i -> store.events.add(i.getArgument(0)) ? 1 : 0).when(store.journal).insertIfAbsent(any());
        worker.execute(row.getExecutionId());
        verify(camera).capture(any());
        verify(store.attempts, times(2)).cancelClaimedImage(any(), anyInt(), any());
        assertEquals(1, rollbacks);
        assertCancellationCommitted();
    }

    @Test
    void busyRollbackAndLeaseExpiryPreventAStaleRetry() throws Exception {
        when(camera.capture(any())).thenAnswer(i -> {
            task.setState("CANCELLING");
            return snapshot();
        });
        doAnswer(i -> {
            doReturn(CLOCK.instant().plusSeconds(40)).when(workerClock).instant();
            throw new org.springframework.jdbc.UncategorizedSQLException("insert", null,
                new java.sql.SQLException("SQLITE_BUSY_SNAPSHOT", null, 517));
        }).when(store.journal).insertIfAbsent(any());
        assertThrows(ServiceException.class, () -> worker.execute(row.getExecutionId()));
        verify(camera).capture(any());
        verify(store.attempts).cancelClaimedImage(any(), anyInt(), any());
        assertEquals(2, rollbacks);
        assertEquals(1, references);
        assertNoCancellation();
    }

    @Test
    void secondCallbackCannotDoubleCountOrRepublish() {
        var claim = worker.claim(row.getExecutionId());
        task.setState("CANCELLING");
        completion.completeImageCancellation(claim, "worker", NOW);
        assertThrows(ServiceException.class, () -> completion.completeImageCancellation(claim, "worker", NOW));
        assertCancellationCommitted();
    }

    private void assertNoCancellation() {
        assertEquals(0, task.getCancelledCount());
        assertTrue(store.events.isEmpty());
        assertFalse(notifications.stream().anyMatch(e -> "CANCELLED".equals(e.getEventType())));
    }

    private void assertCancellationCommitted() {
        assertEquals(1, commits);
        assertEquals(1, references);
        assertEquals("CANCELLED", row.getState());
        assertEquals("CANCELLED", task.getState());
        assertEquals(1, task.getCancelledCount());
        assertEquals(0, task.getFailedCount());
        assertNull(row.getClaimToken());
        assertNull(row.getLeaseUntil());
        assertNull(row.getWorkerNode());
        assertNull(row.getFailureCode());
        assertNull(row.getNextAttemptTime());
        assertFalse(row.getRetryable());
        assertEquals(1, store.events.size());
        var event = store.events.get(0);
        assertEquals("execution-cancelled:" + row.getExecutionId(), event.getDedupeKey());
        assertEquals("worker", event.getWorkerNode());
        var hints = notifications.stream().filter(e -> "CANCELLED".equals(e.getEventType())).toList();
        assertEquals(2, hints.size());
        assertEquals(TaskConstant.SSE_EXECUTION_STATE, hints.get(0).getTopic());
        assertEquals(TaskConstant.SSE_TASK_STATE, hints.get(1).getTopic());
        assertEquals(event.getExecutionId(), hints.get(0).getExecutionId());
        assertEquals(event.getToState(), hints.get(0).getExecutionState());
        assertEquals(event.getAttemptNo(), hints.get(0).getAttemptNo());
        for (var hint : hints) {
            assertEquals(task.getState(), hint.getTaskState());
            assertEquals(task.getTaskId(), hint.getTaskId());
            assertEquals(CLOCK.millis(), hint.getTimestamp());
            assertFalse(hint.toData().containsKey("failureCode"));
        }
        verify(metrics, never()).handler(eq("FAILED"), any());
    }

    @Test
    void mappedStatementsRequireCurrentOwnershipAndPreserveUnrelatedFacts() throws Exception {
        var config = new org.apache.ibatis.session.Configuration();
        for (var name : List.of("BizTaskMapper", "BizTaskExecutionMapper")) {
            String path = "mapper/" + name + ".xml";
            try (var in = getClass().getClassLoader().getResourceAsStream(path)) {
                assertNotNull(in);
                new org.apache.ibatis.builder.xml.XMLMapperBuilder(in, config, path, config.getSqlFragments()).parse();
            }
        }
        String prefix = "io.github.lunasaw.voglander.repository.mapper.";
        var cancel = config.getMappedStatement(prefix + "BizTaskExecutionMapper.cancelClaimedImage");
        var bound = cancel.getBoundSql(java.util.Map.of("execution", row, "taskVersion", 5, "now", NOW));
        String sql = bound.getSql();
        for (String condition : List.of("state='RUNNING'", "task_id=?", "execution_id=?", "version=?",
            "schedule_version=?", "claim_token=?", "worker_node=?", "attempt_count=?", "lease_until > ?",
            "result_ref_id IS NULL", "result_ref_type IS NULL", "result_summary IS NULL", "state='CANCELLING'",
            "task_type='IMAGE_COLLECTION'", "task_mode IN ('ONCE','FIXED_RATE')", "retryable=FALSE",
            "failure_code=NULL", "failure_message=NULL", "next_attempt_time=NULL", "lease_until=NULL",
            "claim_token=NULL", "worker_node=NULL", "state='CANCELLED'")) {
            assertTrue(sql.contains(condition), condition);
        }
        assertEquals(List.of("now", "now", "execution.taskId", "execution.executionId", "execution.version",
                "execution.scheduleVersion", "execution.attemptCount", "execution.claimToken", "execution.workerNode",
                "now", "execution.taskId", "taskVersion", "execution.scheduleVersion"),
            bound.getParameterMappings().stream().map(org.apache.ibatis.mapping.ParameterMapping::getProperty).toList());
        var visionCancel = config.getMappedStatement(prefix + "BizTaskExecutionMapper.cancelClaimedVision");
        assertTrue(visionCancel.getBoundSql(java.util.Map.of("execution", row, "taskVersion", 5, "now", NOW))
            .getSql().contains("task_type='VISION_PIPELINE'"));
        var parent = config.getMappedStatement(prefix + "BizTaskMapper.applyImageCancellation");
        for (String state : List.of("CANCELLING", "CANCELLED")) {
            var update = parent.getBoundSql(java.util.Map.of("state", state)).getSql();
            assertTrue(update.contains("cancelled_count=cancelled_count+1"));
            assertTrue(update.contains("WHERE task_id=? AND version=? AND state='CANCELLING'"));
            assertTrue(update.contains("success_count+failed_count+missed_count+cancelled_count<planned_count"));
            assertEquals("CANCELLED".equals(state), update.contains("completed_time=?,next_plan_time=NULL"));
            assertFalse(update.contains("last_failure"));
            assertFalse(update.contains("result_ref"));
        }
        var visionParent = config.getMappedStatement(prefix + "BizTaskMapper.applyVisionCancellation");
        assertTrue(visionParent.getBoundSql(java.util.Map.of("state", "CANCELLED"))
            .getSql().contains("task_type='VISION_PIPELINE'"));
    }

    private BizTaskCompletionManager transactionalCompletion() throws Exception {
        // Run the real Spring transaction interceptor, with a private rollback image for each mock connection.
        var data = mock(DataSource.class);
        when(data.getConnection()).thenAnswer(call -> {
            var before = new BizTaskDO();
            var attempt = new BizTaskExecutionDO();
            BeanUtils.copyProperties(task, before);
            BeanUtils.copyProperties(row, attempt);
            int size = store.events.size();
            var connection = mock(Connection.class);
            when(connection.getAutoCommit()).thenReturn(true);
            doAnswer(i -> {
                assertFalse(notifications.stream().anyMatch(e -> "CANCELLED".equals(e.getEventType())));
                commits++;
                return null;
            }).when(connection).commit();
            doAnswer(i -> {
                BeanUtils.copyProperties(before, task);
                BeanUtils.copyProperties(attempt, row);
                store.events.subList(size, store.events.size()).clear();
                rollbacks++;
                return null;
            }).when(connection).rollback();
            return connection;
        });
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(data));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var factory = new ProxyFactory(store.completion);
        factory.addAdvice(interceptor);
        return (BizTaskCompletionManager) factory.getProxy();
    }

    private void cancellationWrites() {
        doAnswer(i -> {
            if (!row.getExecutionId().equals(i.getArgument(0)) || !row.getVersion().equals(i.getArgument(1))
                || !"RUNNING".equals(task.getState()) || !"PENDING".equals(row.getState())) return 0;
            row.setState("RUNNING");
            row.setClaimToken(i.getArgument(2));
            row.setWorkerNode(i.getArgument(3));
            row.setHeartbeatAt(i.getArgument(4));
            row.setStartedAt(i.getArgument(4));
            row.setLeaseUntil(i.getArgument(5));
            row.setAttemptCount(row.getAttemptCount() + 1);
            row.setVersion(row.getVersion() + 1);
            afterClaim.run();
            return 1;
        }).when(store.attempts).claim(any(), anyInt(), any(), any(), any(), any());
        when(store.attempts.cancelClaimedImage(any(), anyInt(), any())).thenAnswer(i -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            BizTaskExecutionDO current = i.getArgument(0);
            LocalDateTime now = i.getArgument(2);
            if (!task.getVersion().equals(i.getArgument(1)) || !"CANCELLING".equals(task.getState())
                || !"RUNNING".equals(row.getState()) || !row.getVersion().equals(current.getVersion())
                || !row.getClaimToken().equals(current.getClaimToken()) || !row.getLeaseUntil().isAfter(now)) return 0;
            row.setState("CANCELLED");
            row.setClaimToken(null);
            row.setWorkerNode(null);
            row.setLeaseUntil(null);
            row.setFinishedAt(now);
            row.setUpdateTime(now);
            row.setFailureCode(null);
            row.setFailureMessage(null);
            row.setNextAttemptTime(null);
            row.setRetryable(false);
            row.setVersion(row.getVersion() + 1);
            return 1;
        });
        when(store.taskWrites.applyImageCancellation(any(), anyInt(), any(), any(), any())).thenAnswer(i -> {
            if (!task.getTaskId().equals(i.getArgument(0)) || !task.getVersion().equals(i.getArgument(1))
                || !"CANCELLING".equals(task.getState())) return 0;
            task.setCancelledCount(task.getCancelledCount() + 1);
            task.setVersion(task.getVersion() + 1);
            task.setLastExecutionId(i.getArgument(2));
            task.setLastExecuteTime(i.getArgument(3));
            task.setUpdateTime(i.getArgument(3));
            task.setState(i.getArgument(4));
            if ("CANCELLED".equals(task.getState())) {
                task.setNextPlanTime(null);
                task.setCompletedTime(i.getArgument(3));
            }
            return 1;
        });
    }

    private void seedTask() throws Exception {
        var data = JSON.readTree(CANCEL).get("data");
        task.setTaskId(data.get("taskId").asText());
        task.setTaskName(data.get("taskName").asText());
        task.setSubjectId(data.get("subjectId").asText());
        task.setSubjectType("CAMERA");
        task.setTaskType("IMAGE_COLLECTION");
        task.setTaskMode("ONCE");
        task.setState("RUNNING");
        task.setVersion(4);
        task.setOwnerId("1");
        task.setOwnerType("USER");
        task.setProgressCurrent(0L);
        task.setProgressTotal(0L);
        task.setProgressRevision(0L);
        task.setScheduleVersion(1);
        task.setPriority(0);
        task.setPlannedCount(1);
        task.setCancelledCount(0);
        task.setSuccessCount(0);
        task.setFailedCount(0);
        task.setMissedCount(0);
        task.setCreateTime(NOW.minusMinutes(1));
        task.setUpdateTime(NOW.minusSeconds(1));
        task.setLastExecuteTime(NOW);
        task.setLastExecutionId(data.get("lastExecutionId").asText());
        task.setPayloadVersion(1);
        task.setPayload(JSONObject.of("payloadVersion", 1, "deviceId", "dev-459", "channelId", task.getSubjectId()).toString());
        store.tasks.put(task.getTaskId(), task);
        row.setTaskId(task.getTaskId());
        row.setExecutionId(task.getLastExecutionId());
        row.setVersion(1);
        row.setScheduleVersion(1);
        row.setState("PENDING");
        row.setWorkerNode(null);
        row.setAttemptCount(0);
        row.setMaxAttempts(1);
        row.setPlannedAt(task.getCreateTime());
        row.setStartedAt(row.getPlannedAt());
        row.setProgressCurrent(0L);
        row.setProgressTotal(0L);
        row.setProgressRevision(0L);
        store.executions.put(row.getExecutionId(), row);
    }

    private ImageCollectionTaskHandler imageHandler() throws Exception {
        var config = new ImageCollectionConfigDTO();
        config.setDeviceId("dev-459");
        config.setChannelId(task.getSubjectId());
        var configs = mock(ImageCollectionConfigManager.class);
        when(configs.getByTaskId(task.getTaskId())).thenReturn(config);
        var devices = mock(DeviceManager.class);
        var channels = mock(DeviceChannelManager.class);
        var device = new DeviceDTO();
        var channel = new DeviceChannelDTO();
        device.setStatus(DeviceConstant.Status.ONLINE);
        channel.setStatus(DeviceConstant.Status.ONLINE);
        when(devices.getDtoByDeviceId(config.getDeviceId())).thenReturn(device);
        when(channels.getDtoByDeviceId(config.getDeviceId(), config.getChannelId())).thenReturn(channel);
        var leases = new CaptureStreamLeaseService(media, mock(LiveStreamRegistry.class));
        when(media.borrow(any(), any())).thenAnswer(i -> {
            assertEquals(new CaptureReferences.Owner(task.getTaskId(), row.getExecutionId(), 1), i.getArgument(1));
            assertEquals(2, ++references);
            duringAcquire.run();
            var session = new LiveSessionInfo();
            session.setNodeServerId("node");
            var urls = new PlayUrl();
            urls.setRtsp("rtsp://camera/live");
            var play = new LivePlayDTO();
            play.setPlayUrls(urls);
            play.setStreamId("live");
            return new CaptureReferences.Borrowed(play, session, () -> references--);
        });
        when(camera.capture(any())).thenReturn(snapshot());
        when(storage.stage(any(), any())).thenReturn(new StagedImage("stage", 1, "digest"));
        when(storage.openStaged("stage")).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(validation.inspect(any(), anyLong(), any(), anyLong(), anyLong()))
            .thenReturn(new VerifiedImage(ImageFormatEnum.JPEG, "image/jpeg", 1, 1, 1));
        return new ImageCollectionTaskHandler(configs, leases, camera, storage, validation, new ImageProperties(),
            participant, devices, channels, null, metrics);
    }

    private static SnapshotContent snapshot() {
        return new SnapshotContent(new ByteArrayInputStream(new byte[]{1}), 1, CLOCK.instant(), () -> {});
    }

    private static UserDTO user(long id, String... permissions) {
        var user = new UserDTO();
        user.setId(id);
        user.setStatus(1);
        user.setPermissions(List.of(permissions));
        return user;
    }

    private MockHttpServletRequestBuilder cancel(String body) {
        return post(TASK_PATH + ":cancel").contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private void expect(MockHttpServletRequestBuilder request, String actor, int status, String expected) throws Exception {
        if (actor != null) request.header("Authorization", "Bearer " + actor);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        var actual = JSON.readTree(response.getContentAsByteArray());
        var reference = JSON.readTree(expected);
        if (EXECUTION.equals(expected)) {
            var event = (ObjectNode) actual.at("/data/events/0");
            var eventId = event.get("eventId").asText();
            assertTrue(eventId.matches("bevt_[0-9a-f]{32}"));
            assertEquals(store.events.get(0).getEventId(), eventId);
            event.put("eventId", reference.at("/data/events/0/eventId").asText());
        }
        assertEquals(reference, actual);
    }
}
