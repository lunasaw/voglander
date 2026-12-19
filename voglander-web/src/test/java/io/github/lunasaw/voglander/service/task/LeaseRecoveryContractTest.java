package io.github.lunasaw.voglander.service.task;

import static io.github.lunasaw.voglander.service.task.LeaseRecoveryStoreMock.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.service.AuthService;
import io.github.lunasaw.voglander.service.image.ImageCollectionTaskHandler;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import io.github.lunasaw.voglander.web.aspect.ControllerExceptionLogAspect;
import io.github.lunasaw.voglander.web.exception.GlobalExceptionHandler;
import io.github.lunasaw.voglander.web.interceptor.JwtAuthInterceptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class LeaseRecoveryContractTest {
    private static final String TASK = "/api/v1/business-tasks/task-461";
    private static final String EXECUTION = "/api/v1/business-task-executions/exec-461";
    private static final String SERIES = "voglander.business.lease.recovery";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final LeaseRecoveryStoreMock db = new LeaseRecoveryStoreMock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @AfterEach
    void close() {
        meters.close();
    }

    private BizTaskLeaseRecovery scanner() {
        db.row.setRecoveryTaskType(db.task.getTaskType());
        return new BizTaskLeaseRecovery(db.store.executionManager, CLOCK, 100, 10, 30, new BusinessTaskMetrics(meters));
    }

    @Test
    void onceFailsOnceAcrossRescanAndRestartAndNotifiesAfterCommit() throws Exception {
        assertEquals(LeaseRecoveryExamples.SHA256, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(LeaseRecoveryExamples.bodies().getBytes(StandardCharsets.UTF_8))));
        var first = scanner();
        first.recoverExpiredLeases();
        first.recoverExpiredLeases();
        scanner().recoverExpiredLeases();
        read(TASK, "reader", 200, LeaseRecoveryExamples.TASK);
        read(EXECUTION, "reader", 200, LeaseRecoveryExamples.EXECUTION);
        assertTerminalWrite();
        assertEquals(1, db.transactions.commits);
        assertEquals(1, meters.get(SERIES).tags("task_type", "IMAGE_COLLECTION", "result", "FAILED").counter().count());
        var events = ArgumentCaptor.forClass(BusinessTaskSseEvent.class);
        verify(db.store.bus, times(2)).publishEvent(events.capture());
        var execution = events.getAllValues().get(0);
        assertEquals(TaskConstant.SSE_EXECUTION_STATE, execution.getTopic());
        assertEquals("exec-461", execution.getExecutionId());
        assertEquals("FAILED", execution.getExecutionState());
        assertEquals("LEASE_EXPIRED", execution.getFailureCode());
        assertEquals(1, execution.getAttemptNo());
        var task = events.getAllValues().get(1);
        assertEquals(TaskConstant.SSE_TASK_STATE, task.getTopic());
        assertEquals(1, task.getScheduleVersion());
        for (var event : events.getAllValues()) {
            assertEquals("task-461", event.getTaskId());
            assertEquals("LEASE_EXPIRED", event.getEventType());
            assertEquals("FAILED", event.getTaskState());
            assertEquals(CLOCK.millis(), event.getTimestamp());
        }
        verify(db.transport, times(2)).publish(any());
    }

    @Test
    void deadlineStopsOtherwiseEligibleRetry() throws Exception {
        db.row.setMaxAttempts(2);
        db.row.setDeadlineAt(NOW.minusSeconds(1));
        scanner().recoverExpiredLeases();
        read(TASK, "reader", 200, LeaseRecoveryExamples.TASK);
        assertTerminalWrite();
    }

    @Test
    void previousSuccessAndFinalLeaseFailureYieldPartialCompletion() throws Exception {
        periodic();
        db.task.setSuccessCount(1);
        scanner().recoverExpiredLeases();
        read(TASK, "reader", 200, LeaseRecoveryExamples.PARTIAL);
        assertTerminalWrite();
    }

    @Test
    void openScheduleRecordsFailureAndPreservesNextPoint() throws Exception {
        periodic();
        db.task.setNextPlanTime(NOW);
        scanner().recoverExpiredLeases();
        read(TASK, "reader", 200, LeaseRecoveryExamples.FUTURE);
        assertTerminalWrite();
    }

    @Test
    void cancellingTaskKeepsFailedAttemptAndEndsCancelled() throws Exception {
        db.task.setState("CANCELLING");
        scanner().recoverExpiredLeases();
        read(TASK, "reader", 200, LeaseRecoveryExamples.CANCELLING);
        read(EXECUTION, "reader", 200, LeaseRecoveryExamples.EXECUTION);
    }

    @Test
    void retryWaitDoesNotCountFailureOrWriteTerminalEvent() throws Exception {
        db.row.setMaxAttempts(2);
        db.row.setProgressTotal(null);
        scanner().recoverExpiredLeases();
        read(EXECUTION, "reader", 200, LeaseRecoveryExamples.RETRY);
        assertUntouchedParent();
        assertEquals(1, meters.get(SERIES).tag("result", "RETRY_WAIT").counter().count());
    }

    @Test
    void validLeaseAndStaleVersionClaimOrStateNeverOverwriteCurrentOwner() throws Exception {
        var stale = command();
        db.row.setLeaseUntil(NOW);
        scanner().recoverExpiredLeases();
        assertFalse(db.store.executionManager.recoverExpiredLease(stale));
        db.row.setLeaseUntil(NOW.plusSeconds(10));
        assertFalse(db.store.executionManager.recoverExpiredLease(stale));
        db.row.setLeaseUntil(NOW.minusSeconds(1));
        db.row.setVersion(3);
        assertFalse(db.store.executionManager.recoverExpiredLease(stale));
        db.row.setVersion(2);
        db.row.setClaimToken("reclaimed");
        assertFalse(db.store.executionManager.recoverExpiredLease(stale));
        read(EXECUTION, "reader", 200, LeaseRecoveryExamples.ACTIVE);
        db.row.setClaimToken("claim-461");
        db.row.setState("SUCCEEDED");
        assertFalse(db.store.executionManager.recoverExpiredLease(stale));
        assertEquals("SUCCEEDED", db.row.getState());
        assertUntouchedParent();
        verifyNoInteractions(db.store.bus);
    }

    @Test
    void twoInstancesWithSameSnapshotHaveOneWinner() throws Exception {
        var start = new CyclicBarrier(2);
        var clients = Executors.newFixedThreadPool(2);
        try {
            var writes = clients.submit(() -> recoverAt(start));
            var other = clients.submit(() -> recoverAt(start));
            assertNotEquals(writes.get(10, TimeUnit.SECONDS), other.get(10, TimeUnit.SECONDS));
            assertTerminalWrite();
            read(TASK, "reader", 200, LeaseRecoveryExamples.TASK);
            verify(db.transport, times(2)).publish(any());
        } finally {
            clients.shutdownNow();
        }
    }

    private boolean recoverAt(CyclicBarrier start) throws Exception {
        var scanned = command();
        start.await(5, TimeUnit.SECONDS);
        return db.store.executionManager.recoverExpiredLease(scanned);
    }

    @Test
    void parentConflictAndJournalConflictRollBackBeforeSuccessfulRescan() throws Exception {
        db.loseParentCas = true;
        scanner().recoverExpiredLeases();
        assertRollback();
        db.loseParentCas = false;
        db.rejectEvent = true;
        scanner().recoverExpiredLeases();
        assertRollback();
        assertEquals(2, db.transactions.rollbacks);
        db.rejectEvent = false;
        scanner().recoverExpiredLeases();
        assertTerminalWrite();
        assertEquals(1, meters.get(SERIES).tag("result", "FAILED").counter().count());
        read(EXECUTION, "reader", 200, LeaseRecoveryExamples.EXECUTION);
    }

    @Test
    void wrongParentOrScheduleCannotAttributeFailureToAnotherTask() throws Exception {
        var stale = command();
        stale.setTaskId("other");
        assertThrows(ServiceException.class, () -> db.store.executionManager.recoverExpiredLease(stale));
        assertRollback();
        stale.setTaskId(db.task.getTaskId());
        stale.setAttemptCount(2);
        assertThrows(ServiceException.class, () -> db.store.executionManager.recoverExpiredLease(stale));
        assertRollback();
        db.task.setScheduleVersion(2);
        scanner().recoverExpiredLeases();
        assertRollback();
    }

    @Test
    void mismatchedAttemptRollsBackWithoutBlockingRestOfBatch() throws Exception {
        var stale = new io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO();
        org.springframework.beans.BeanUtils.copyProperties(db.row, stale);
        stale.setAttemptCount(2);
        doReturn(List.of(stale, db.row)).when(db.store.attempts).selectExpiredLeases(NOW, 100);
        scanner().recoverExpiredLeases();
        assertEquals(1, db.transactions.rollbacks);
        assertEquals(1, db.transactions.commits);
        assertTerminalWrite();
        assertEquals(1, meters.get(SERIES).tag("result", "FAILED").counter().count());
        read(EXECUTION, "reader", 200, LeaseRecoveryExamples.EXECUTION);
    }

    @Test
    void busyEventWriteRetriesOnlyTheRolledBackClaim() throws Exception {
        db.sqliteBusyOnce = true;
        scanner().recoverExpiredLeases();
        assertEquals(1, db.transactions.rollbacks);
        assertEquals(1, db.transactions.commits);
        assertTerminalWrite();
        read(TASK, "reader", 200, LeaseRecoveryExamples.TASK);
        verify(db.transport, times(2)).publish(any());
    }

    @Test
    void pausedParentPreservesNewerProgressAndNeverCompletesPrematurely() {
        db.task.setState("PAUSED");
        db.task.setProgressCurrent(4L);
        db.task.setProgressTotal(8L);
        db.task.setProgressRevision(3L);
        db.task.setProgressMessage("retained");
        scanner().recoverExpiredLeases();
        assertTerminalWrite();
        assertEquals("PAUSED", db.task.getState());
        assertNull(db.task.getCompletedTime());
        assertEquals(4L, db.task.getProgressCurrent());
        assertEquals(8L, db.task.getProgressTotal());
        assertEquals(3L, db.task.getProgressRevision());
        assertEquals("retained", db.task.getProgressMessage());
    }

    @Test
    void noSuccessAndMissedPointFollowNaturalFailureRule() {
        periodic();
        db.task.setMissedCount(1);
        scanner().recoverExpiredLeases();
        assertTerminalWrite();
        assertEquals("FAILED", db.task.getState());
        assertEquals(NOW, db.task.getCompletedTime());
    }

    @Test
    void domainTaskAggregatesWithoutPublicSse() {
        db.task.setTaskType("IPTV_SYNC");
        scanner().recoverExpiredLeases();
        assertTerminalWrite();
        assertEquals("FAILED", db.task.getState());
        verifyNoInteractions(db.transport);
    }

    @Test
    void privateVisionAndOrphansStayOffThePublicBus() {
        var scanned = command();
        db.task.setTaskType("VISION_PLUGIN");
        scanner().recoverExpiredLeases();
        assertUntouchedParent();
        assertEquals("FAILED", db.row.getState());
        verifyNoInteractions(db.store.bus);
        var missing = new LeaseRecoveryStoreMock();
        missing.store.tasks.clear();
        assertTrue(missing.store.executionManager.recoverExpiredLease(scanned));
        assertTrue(missing.store.events.isEmpty());
        verifyNoInteractions(missing.store.bus);
    }

    @Test
    void failedRecoveryLeavesAuthorizationAndMissingResponsesUnchanged() throws Exception {
        scanner().recoverExpiredLeases();
        read(TASK, null, 401, LeaseRecoveryExamples.UNAUTH);
        read(TASK, "denied", 403, LeaseRecoveryExamples.FORBIDDEN);
        read(EXECUTION + "-missing", "reader", 404, LeaseRecoveryExamples.MISSING);
    }

    private void periodic() {
        db.task.setTaskMode("FIXED_RATE");
        db.task.setIntervalSeconds(60L);
        db.task.setPlannedCount(2);
        db.task.setScheduleStartTime(START);
        db.task.setScheduleEndTime(NOW);
    }

    private BizTaskExecutionDTO command() {
        var scanned = db.store.executionManager.findExpiredLeases(NOW, 100).get(0);
        scanned.setState("FAILED");
        scanned.setFailureCode("LEASE_EXPIRED");
        scanned.setFailureMessage("Execution lease expired");
        scanned.setFinishedAt(NOW);
        scanned.setUpdateTime(NOW);
        return scanned;
    }

    private void assertTerminalWrite() {
        assertEquals("FAILED", db.row.getState());
        assertEquals(3, db.row.getVersion());
        assertNull(db.row.getClaimToken());
        assertNull(db.row.getWorkerNode());
        assertNull(db.row.getLeaseUntil());
        assertNull(db.row.getNextAttemptTime());
        assertEquals(1, db.task.getFailedCount());
        assertEquals(5, db.task.getVersion());
        assertEquals(1, db.store.events.size());
        assertEquals("execution-failed:exec-461", db.store.events.get(0).getDedupeKey());
    }

    private void assertUntouchedParent() {
        assertEquals(0, db.task.getFailedCount());
        assertEquals(4, db.task.getVersion());
        assertTrue(db.store.events.isEmpty());
    }

    private void assertRollback() throws Exception {
        assertUntouchedParent();
        assertTrue(meters.getMeters().isEmpty());
        assertEquals("claim-461", db.row.getClaimToken());
        assertEquals(2, db.row.getVersion());
        verifyNoInteractions(db.store.bus);
        read(EXECUTION, "reader", 200, LeaseRecoveryExamples.ACTIVE);
    }

    private void read(String path, String token, int status, String fixture) throws Exception {
        var request = get(path);
        if (token != null) request.header("Authorization", "Bearer " + token);
        var response = mvc().perform(request).andReturn().getResponse();
        assertEquals(status, response.getStatus());
        var actual = JSON.readTree(response.getContentAsByteArray());
        var expected = JSON.readTree(fixture);
        if (expected.at("/data/events/0").isObject() && actual.at("/data/events/0").isObject()) {
            var event = (ObjectNode) actual.at("/data/events/0");
            String id = event.path("eventId").asText();
            assertTrue(id.matches("bevt_[0-9a-f]{32}"));
            assertEquals(db.store.events.get(0).getEventId(), id);
            event.put("eventId", expected.at("/data/events/0/eventId").asText());
        }
        assertEquals(expected, actual);
    }

    private MockMvc mvc() {
        var auth = mock(AuthService.class);
        var user = new UserDTO();
        user.setId(1L);
        user.setStatus(1);
        user.setPermissions(List.of("Task:Query"));
        var denied = new UserDTO();
        denied.setId(2L);
        denied.setStatus(1);
        denied.setPermissions(List.of());
        when(auth.getUserByToken("reader")).thenReturn(user);
        when(auth.getUserByToken("denied")).thenReturn(denied);
        var registry = new LongTaskHandlerRegistry(List.of(new ImageCollectionTaskHandler()));
        var controller = new BusinessTaskController(db.store.taskManager, db.store.executionManager, db.store.eventManager,
            registry, new BusinessTaskWebAssembler(), new BizTaskCreateService(registry, db.store.taskManager, CLOCK),
            new AuthenticatedUserResolver(auth), new BusinessTaskAuthorizationService());
        var factory = new AspectJProxyFactory(controller);
        factory.setProxyTargetClass(true);
        factory.addAspect(ControllerExceptionLogAspect.class);
        Object proxy = factory.getProxy();
        return MockMvcBuilders.standaloneSetup(proxy).setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new JwtAuthInterceptor(auth)).build();
    }
}
