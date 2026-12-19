package io.github.lunasaw.voglander.service.task;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.service.sse.BusinessTaskSseEventListener;
import io.github.lunasaw.voglander.service.sse.SseEventBus;

/** Stateful doubles for the expired-lease and failure SQL, with a real Spring transaction interceptor. */
final class LeaseRecoveryStoreMock {
    static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1700000060000L), ZoneId.systemDefault());
    static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
    static final LocalDateTime START = NOW.minusMinutes(1);

    final DeviceExportStoreMock store = new DeviceExportStoreMock();
    final SseEventBus transport = mock(SseEventBus.class);
    final BizTaskDO task = new BizTaskDO();
    final BizTaskExecutionDO row = new BizTaskExecutionDO();
    final Transactions transactions = new Transactions();
    boolean loseParentCas;
    boolean rejectEvent;
    boolean sqliteBusyOnce;

    LeaseRecoveryStoreMock() {
        task.setTaskId("task-461");
        task.setTaskType("IMAGE_COLLECTION");
        task.setTaskName("采集 461");
        task.setTaskMode("ONCE");
        task.setSubjectType("CAMERA");
        task.setSubjectId("channel-461");
        task.setOwnerId("1");
        task.setOwnerType("USER");
        task.setPriority(0);
        task.setState("RUNNING");
        task.setVersion(4);
        task.setScheduleVersion(1);
        task.setPayloadVersion(1);
        task.setCreateTime(START);
        task.setUpdateTime(START);
        task.setPlannedCount(1);
        task.setSuccessCount(0);
        task.setFailedCount(0);
        task.setCancelledCount(0);
        task.setMissedCount(0);
        task.setProgressCurrent(0L);
        task.setProgressTotal(0L);
        task.setProgressRevision(0L);
        store.tasks.put(task.getTaskId(), task);
        row.setTaskId(task.getTaskId());
        row.setExecutionId("exec-461");
        row.setScheduleVersion(1);
        row.setVersion(2);
        row.setState("RUNNING");
        row.setAttemptCount(1);
        row.setMaxAttempts(1);
        row.setRetryable(false);
        row.setClaimToken("claim-461");
        row.setWorkerNode("worker-461");
        row.setPlannedAt(START);
        row.setStartedAt(START);
        row.setLeaseUntil(NOW.minusSeconds(1));
        row.setProgressCurrent(0L);
        row.setProgressTotal(0L);
        row.setProgressRevision(0L);
        store.executions.put(row.getExecutionId(), row);

        var proxy = new ProxyFactory(store.completion);
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(transactions);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(advice);
        setField(store.executionManager, "completionManager", proxy.getProxy());
        var listener = new BusinessTaskSseEventListener(transport);
        doAnswer(i -> {
            listener.onCommitted(i.getArgument(0));
            return null;
        }).when(store.bus).publishEvent(any(BusinessTaskSseEvent.class));
        writes();
    }

    private void writes() {
        doAnswer(i -> {
            if (!row.getExecutionId().equals(i.getArgument(0)) || !row.getVersion().equals(i.getArgument(1))
                || !"RUNNING".equals(row.getState()) || row.getClaimToken() == null
                || !row.getClaimToken().equals(i.getArgument(2)) || row.getLeaseUntil() == null
                || !row.getLeaseUntil().isBefore(i.getArgument(3))
                || !Set.of("FAILED", "RETRY_WAIT").contains(i.getArgument(4))) return 0;
            row.setState(i.getArgument(4));
            row.setNextAttemptTime(i.getArgument(5));
            row.setFinishedAt(i.getArgument(6));
            row.setFailureCode(i.getArgument(7));
            row.setFailureMessage(i.getArgument(8));
            row.setRetryable("RETRY_WAIT".equals(row.getState()));
            row.setClaimToken(null);
            row.setWorkerNode(null);
            row.setLeaseUntil(null);
            row.setUpdateTime(i.getArgument(9));
            row.setVersion(row.getVersion() + 1);
            return 1;
        }).when(store.attempts).recoverExpiredLease(any(), anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
        doAnswer(i -> {
            if (loseParentCas || !task.getTaskId().equals(i.getArgument(0)) || !task.getVersion().equals(i.getArgument(1))
                || !Set.of("RUNNING", "SCHEDULED", "PAUSED", "CANCELLING").contains(task.getState())
                || task.getSuccessCount() + task.getFailedCount() + task.getCancelledCount() + task.getMissedCount()
                    >= task.getPlannedCount()
                || !Set.of("RUNNING", "SCHEDULED", "PAUSED", "CANCELLING", "FAILED", "PARTIAL_COMPLETED", "CANCELLED")
                    .contains(i.getArgument(8))) return 0;
            task.setLastExecutionId(i.getArgument(2));
            task.setLastExecuteTime(i.getArgument(3));
            task.setProgressCurrent(i.getArgument(4));
            task.setProgressTotal(i.getArgument(5));
            task.setProgressMessage(i.getArgument(6));
            task.setProgressRevision(i.getArgument(7));
            task.setState(i.getArgument(8));
            task.setCompletedTime(i.getArgument(9));
            task.setLastFailureCode(i.getArgument(10));
            task.setLastFailureMessage(i.getArgument(11));
            task.setUpdateTime(i.getArgument(12));
            task.setFailedCount(task.getFailedCount() + 1);
            task.setVersion(task.getVersion() + 1);
            return 1;
        }).when(store.taskWrites).applyExecutionFailure(any(), anyInt(), any(), any(), anyLong(), anyLong(), any(),
            anyLong(), any(), any(), any(), any(), any());
        doAnswer(i -> {
            io.github.lunasaw.voglander.repository.entity.BizTaskEventDO event = i.getArgument(0);
            if (sqliteBusyOnce) {
                sqliteBusyOnce = false;
                throw new org.springframework.dao.TransientDataAccessResourceException("journal",
                    new java.sql.SQLException("SQLITE_BUSY", null, 5));
            }
            if (rejectEvent || store.events.stream().anyMatch(e -> e.getDedupeKey().equals(event.getDedupeKey()))) return 0;
            return store.events.add(event) ? 1 : 0;
        }).when(store.journal).insertIfAbsent(any());
    }

    final class Transactions extends AbstractPlatformTransactionManager {
        private final ReentrantLock lock = new ReentrantLock();
        private final BizTaskDO beforeTask = new BizTaskDO();
        private final BizTaskExecutionDO beforeRow = new BizTaskExecutionDO();
        private int eventCount;
        private int sent;
        int commits;
        int rollbacks;
        @Override protected Object doGetTransaction() { return new Object(); }

        @Override protected void doBegin(Object tx, TransactionDefinition definition) {
            lock.lock();
            BeanUtils.copyProperties(task, beforeTask);
            BeanUtils.copyProperties(row, beforeRow);
            eventCount = store.events.size();
            sent = mockingDetails(store.bus).getInvocations().size();
        }

        @Override protected void doCommit(DefaultTransactionStatus status) {
            org.junit.jupiter.api.Assertions.assertEquals(sent, mockingDetails(store.bus).getInvocations().size(),
                "No notification before commit");
            commits++;
        }

        @Override protected void doRollback(DefaultTransactionStatus status) {
            BeanUtils.copyProperties(beforeTask, task);
            BeanUtils.copyProperties(beforeRow, row);
            store.events.subList(eventCount, store.events.size()).clear();
            rollbacks++;
        }

        @Override protected void doCleanupAfterCompletion(Object tx) { lock.unlock(); }
    }
}
