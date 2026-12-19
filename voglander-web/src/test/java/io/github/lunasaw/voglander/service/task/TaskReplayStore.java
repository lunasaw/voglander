package io.github.lunasaw.voglander.service.task;

import static io.github.lunasaw.voglander.service.task.LeaseRecoveryStoreMock.START;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.util.ReflectionTestUtils.getField;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import io.github.lunasaw.voglander.manager.manager.BizTaskCompletionManager;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import org.mockito.invocation.InvocationOnMock;

/** In-memory mapper behavior for one scheduled point, matching the claim and success predicates. */
final class TaskReplayStore {
    final LeaseRecoveryStoreMock db = new LeaseRecoveryStoreMock();
    final DeviceExportStoreMock store = db.store;
    final BizTaskExecutionDO row = db.row;
    final BizTaskDO task = db.task;
    final BizTaskCompletionManager completion =
        (BizTaskCompletionManager) getField(store.executionManager, "completionManager");
    CyclicBarrier beforeClaim;

    TaskReplayStore() {
        task.setPayload(TaskPayloadValidator.validateAndSerialize(null));
        row.setState("PENDING");
        row.setAttemptCount(0);
        row.setMaxAttempts(2);
        row.setStartedAt(null);
        row.setNextAttemptTime(START);
        row.setLeaseUntil(null);
        row.setClaimToken(null);
        row.setWorkerNode(null);
        doAnswer(i -> {
            // Both workers have read the same runnable version before either compares and swaps.
            if (beforeClaim != null) beforeClaim.await(5, TimeUnit.SECONDS);
            return claim(i);
        }).when(store.attempts).claim(any(), anyInt(), any(), any(), any(), any());
        doAnswer(this::success).when(store.attempts).completeSuccess(any(), any(), any(), anyLong(),
            anyLong(), any(), anyLong(), any(), any(), any(), any());
        doAnswer(this::aggregate).when(store.taskWrites).applyExecutionSuccess(any(), anyInt(), any(),
            any(), anyLong(), anyLong(), any(), anyLong(), any(), any(), any(), any(), any(), any());
    }

    private synchronized int claim(InvocationOnMock i) {
        LocalDateTime now = i.getArgument(4);
        if (!row.getExecutionId().equals(i.getArgument(0)) || !row.getVersion().equals(i.getArgument(1))
            || !"RUNNING".equals(task.getState()) || !Set.of("PENDING", "RETRY_WAIT").contains(row.getState())
            || (row.getNextAttemptTime() != null && row.getNextAttemptTime().isAfter(now))) return 0;
        row.setClaimToken(i.getArgument(2));
        row.setWorkerNode(i.getArgument(3));
        row.setLeaseUntil(i.getArgument(5));
        row.setState("RUNNING");
        row.setHeartbeatAt(now);
        if (row.getStartedAt() == null) row.setStartedAt(now);
        row.setUpdateTime(now);
        row.setAttemptCount(row.getAttemptCount() + 1);
        row.setVersion(row.getVersion() + 1);
        return 1;
    }

    private int success(InvocationOnMock i) {
        if (!row.getExecutionId().equals(i.getArgument(0)) || !"RUNNING".equals(row.getState())
            || row.getClaimToken() == null || !row.getClaimToken().equals(i.getArgument(1))) return 0;
        row.setState("SUCCEEDED");
        row.setFinishedAt(i.getArgument(2));
        row.setProgressCurrent(i.getArgument(3));
        row.setProgressTotal(i.getArgument(4));
        row.setProgressMessage(i.getArgument(5));
        row.setProgressRevision(i.getArgument(6));
        row.setResultRefType(i.getArgument(7));
        row.setResultRefId(i.getArgument(8));
        row.setResultSummary(i.getArgument(9));
        row.setUpdateTime(i.getArgument(10));
        row.setFailureCode(null);
        row.setFailureMessage(null);
        row.setRetryable(false);
        row.setNextAttemptTime(null);
        row.setLeaseUntil(null);
        row.setClaimToken(null);
        row.setWorkerNode(null);
        row.setVersion(row.getVersion() + 1);
        return 1;
    }

    private int aggregate(InvocationOnMock i) {
        if (!task.getTaskId().equals(i.getArgument(0)) || !task.getVersion().equals(i.getArgument(1))
            || !Set.of("RUNNING", "SCHEDULED", "PAUSED", "CANCELLING").contains(task.getState())
            || task.getSuccessCount() + task.getFailedCount() + task.getMissedCount() + task.getCancelledCount()
                >= task.getPlannedCount()) return 0;
        task.setSuccessCount(task.getSuccessCount() + 1);
        task.setLastExecutionId(i.getArgument(2));
        task.setLastExecuteTime(i.getArgument(3));
        task.setProgressCurrent(i.getArgument(4));
        task.setProgressTotal(i.getArgument(5));
        task.setProgressMessage(i.getArgument(6));
        task.setProgressRevision(i.getArgument(7));
        task.setResultRefType(i.getArgument(8));
        task.setResultRefId(i.getArgument(9));
        task.setResultSummary(i.getArgument(10));
        task.setState(i.getArgument(11));
        task.setCompletedTime(i.getArgument(12));
        task.setUpdateTime(i.getArgument(13));
        task.setVersion(task.getVersion() + 1);
        return 1;
    }
}
