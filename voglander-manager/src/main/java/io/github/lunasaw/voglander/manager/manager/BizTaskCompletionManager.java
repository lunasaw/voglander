package io.github.lunasaw.voglander.manager.manager;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import io.github.lunasaw.voglander.client.domain.task.TaskCompletionContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.domain.task.TaskResultReference;
import io.github.lunasaw.voglander.client.service.task.TaskCompletionParticipant;
import io.github.lunasaw.voglander.common.enums.task.TaskEventTypeEnum;
import io.github.lunasaw.voglander.common.enums.task.TaskExecutionStateEnum;
import io.github.lunasaw.voglander.common.enums.task.TaskModeEnum;
import io.github.lunasaw.voglander.common.enums.task.TaskStateEnum;
import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.assembler.BizTaskAssembler;
import io.github.lunasaw.voglander.manager.assembler.BusinessTaskDataSanitizer;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskEventDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskExecutionDTO;
import io.github.lunasaw.voglander.manager.service.BizTaskExecutionService;
import io.github.lunasaw.voglander.manager.service.BizTaskService;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.repository.mapper.BizTaskExecutionMapper;
import io.github.lunasaw.voglander.repository.mapper.BizTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineCheckpointMapper;

/** Commits an execution outcome, parent aggregate and event together. */
@Component
public class BizTaskCompletionManager {

    private final TaskTerminalStateEvaluator terminalStates = new TaskTerminalStateEvaluator();

    @Autowired
    private BizTaskService bizTaskService;

    @Autowired
    private BizTaskExecutionService bizTaskExecutionService;

    @Autowired
    private BizTaskMapper bizTaskMapper;

    @Autowired
    private BizTaskExecutionMapper bizTaskExecutionMapper;

    @Autowired
    private VisionPipelineCheckpointMapper visionCheckpoints;

    @Autowired
    private BizTaskEventManager bizTaskEventManager;

    @Autowired
    private BizTaskAssembler bizTaskAssembler;

    @Autowired(required = false)
    private BusinessTaskSseEventPublisher businessTaskSseEventPublisher;

    /**
     * Commits the domain participant, execution terminal fact, task aggregate and success event as one unit.
     */
    @Transactional(rollbackFor = Exception.class)
    public BizTaskDTO completeSuccess(BizTaskExecutionDTO command, TaskExecutionResult result,
        TaskCompletionParticipant participant, BizTaskEventDTO successEvent) {
        validateCommand(command, result, successEvent);
        BizTaskExecutionDO execution = requireRunningExecution(command);
        BizTaskDO task = requireTask(execution.getTaskId());
        Assert.isTrue(task.getTaskId().equals(command.getTaskId()), "完成命令任务与执行不匹配");
        requireLivePipeline(task, execution, command.getFinishedAt());

        TaskCompletionParticipant completionParticipant = participant == null
            ? TaskCompletionParticipant.noop() : participant;
        completionParticipant.complete(new TaskCompletionContext(task.getTaskId(), execution.getExecutionId(),
            nonNull(execution.getAttemptCount())), result.completionData());

        TaskResultReference reference = result.resultReference();
        String resultRefType = reference == null ? null : reference.type();
        String resultRefId = reference == null ? null : reference.id();
        String resultSummary = BusinessTaskDataSanitizer.sanitizeJson(JSON.toJSONString(result.resultSummary()));
        long executionTotal = nonNull(execution.getProgressTotal());
        long executionCurrent = executionTotal > 0 ? executionTotal : nonNull(execution.getProgressCurrent());
        long executionRevision = Math.addExact(nonNull(execution.getProgressRevision()), 1L);
        LocalDateTime finishedAt = command.getFinishedAt();
        int executionAffected = bizTaskExecutionMapper.completeSuccess(execution.getExecutionId(),
            command.getClaimToken(), finishedAt, executionCurrent, executionTotal, execution.getProgressMessage(),
            executionRevision, resultRefType, resultRefId, resultSummary, command.getUpdateTime());
        if (executionAffected != 1) {
            throw stateConflict();
        }

        long successCount = (long) nonNull(task.getSuccessCount()) + 1L;
        long terminalCount = successCount + nonNull(task.getFailedCount()) + nonNull(task.getMissedCount())
            + nonNull(task.getCancelledCount());
        int plannedCount = nonNull(task.getPlannedCount());
        Assert.isTrue(plannedCount > 0 && terminalCount <= plannedCount, "任务终态计数超过计划数");
        TaskAggregate aggregate = aggregate(task, successCount, terminalCount, plannedCount, executionCurrent,
            executionTotal, finishedAt);
        long taskRevision = Math.addExact(nonNull(task.getProgressRevision()), 1L);
        int taskAffected = bizTaskMapper.applyExecutionSuccess(task.getTaskId(), nonNull(task.getVersion()),
            execution.getExecutionId(), finishedAt, aggregate.progressCurrent, aggregate.progressTotal,
            execution.getProgressMessage(), taskRevision, resultRefType, resultRefId, resultSummary,
            aggregate.state, aggregate.completedTime, command.getUpdateTime());
        if (taskAffected != 1) {
            throw stateConflict();
        }

        if (!bizTaskEventManager.append(successEvent)) {
            throw stateConflict();
        }
        BizTaskDO completedTask = requireTask(task.getTaskId());
        BizTaskExecutionDO completedExecution = bizTaskExecutionService.getOne(
            new LambdaQueryWrapper<BizTaskExecutionDO>()
                .eq(BizTaskExecutionDO::getExecutionId, execution.getExecutionId()).last("LIMIT 1"));
        publishExecutionTerminalEvent(completedTask,
            completedExecution == null ? execution : completedExecution, finishedAt, TaskEventTypeEnum.SUCCEEDED);
        publishTaskStateEvent(completedTask, aggregate.state, finishedAt, TaskEventTypeEnum.SUCCEEDED);
        return bizTaskAssembler.doToDto(completedTask);
    }

    /** Commits a permanent Handler failure, task counters and failure event as one unit. */
    @Transactional(rollbackFor = Exception.class)
    public BizTaskDTO completeFailure(BizTaskExecutionDTO command, String failureCode, String failureMessage,
        BizTaskEventDTO failureEvent) {
        validateFailureCommand(command, failureCode, failureEvent);
        BizTaskExecutionDO execution = requireRunningExecution(command);
        BizTaskDO task = requireTask(execution.getTaskId());
        Assert.isTrue(task.getTaskId().equals(command.getTaskId()), "失败命令任务与执行不匹配");
        requireLivePipeline(task, execution, command.getFinishedAt());

        int executionAffected = bizTaskExecutionMapper.markTerminal(execution.getExecutionId(),
            command.getClaimToken(), TaskExecutionStateEnum.FAILED.name(), command.getFinishedAt(), null, null,
            null, failureCode, BusinessTaskDataSanitizer.sanitizeMessage(failureMessage), false,
            command.getUpdateTime());
        if (executionAffected != 1) {
            throw stateConflict();
        }

        return aggregateFailure(command, execution, task, failureCode, failureMessage, failureEvent, false);
    }

    /** Final device-export lease loss must close the private task and its event in the same CAS transaction. */
    @Transactional(rollbackFor = Exception.class)
    public boolean recoverExpiredDeviceExport(BizTaskExecutionDTO command) {
        return recoverExpiredFailure(command, command.getUpdateTime(), true);
    }

    /** The lease CAS must be the first statement and the only execution transition in this transaction. */
    @Transactional(rollbackFor = Exception.class)
    public boolean recoverExpiredFailure(BizTaskExecutionDTO command, LocalDateTime now) {
        return recoverExpiredFailure(command, now, false);
    }

    private boolean recoverExpiredFailure(BizTaskExecutionDTO command, LocalDateTime now, boolean exportOnly) {
        Assert.isTrue(TaskExecutionStateEnum.FAILED.name().equals(command.getState()), "仅处理最终失租");
        int updated = bizTaskExecutionMapper.recoverExpiredLease(command.getExecutionId(), command.getVersion(),
            command.getClaimToken(), now, command.getState(), null, command.getFinishedAt(),
            command.getFailureCode(), command.getFailureMessage(), now);
        if (updated == 0) return false;
        if (updated != 1) throw stateConflict();

        var execution = requireRecoveredExecution(command);
        var task = findTask(execution.getTaskId());
        boolean deviceExport = task != null && TaskConstant.isDeviceExport(task.getTaskType(), task.getSubjectType());
        if (exportOnly && !deviceExport) throw stateConflict();
        // Legacy standalone rows and private vision jobs have no public task aggregate.
        if (task == null || TaskConstant.isPrivateVisionPluginType(task.getTaskType())) return true;
        if (!deviceExport && TaskConstant.DATA_EXPORT.equals(task.getTaskType()) && task.getPlannedCount() == null) {
            // Historical exports without schedule facts already receive an execution-only refresh.
            publishExecutionFailure(task, execution, command.getFailureCode(), now, TaskEventTypeEnum.LEASE_EXPIRED);
            return true;
        }
        if (!deviceExport && (execution.getWorkerNode() != null || execution.getScheduleVersion() == null
            || !execution.getScheduleVersion().equals(task.getScheduleVersion()) || task.getVersion() == null)) {
            throw stateConflict();
        }
        var failed = new BizTaskEventDTO();
        failed.setEventId(TaskConstant.EVENT_ID_PREFIX + UUID.randomUUID().toString().replace("-", ""));
        failed.setCreateTime(command.getFinishedAt());
        failed.setOccurredAt(command.getFinishedAt());
        failed.setTaskId(task.getTaskId());
        failed.setExecutionId(execution.getExecutionId());
        failed.setAttemptNo(execution.getAttemptCount());
        failed.setEventType(TaskEventTypeEnum.FAILED.name());
        failed.setFromState(TaskExecutionStateEnum.RUNNING.name());
        failed.setToState(TaskExecutionStateEnum.FAILED.name());
        failed.setFailureCode(command.getFailureCode());
        failed.setFailureMessage(command.getFailureMessage());
        failed.setDedupeKey("execution-failed:" + execution.getExecutionId());
        failed.setEventData("{}");
        aggregateFailure(command, execution, task, command.getFailureCode(), command.getFailureMessage(), failed,
            !deviceExport);
        return true;
    }

    private BizTaskExecutionDO requireRecoveredExecution(BizTaskExecutionDTO command) {
        var execution = bizTaskExecutionService.getOne(new LambdaQueryWrapper<BizTaskExecutionDO>()
            .eq(BizTaskExecutionDO::getExecutionId, command.getExecutionId()).last("LIMIT 1"));
        if (execution == null || !command.getExecutionId().equals(execution.getExecutionId())
            || !command.getState().equals(execution.getState())
            || !Objects.equals(Math.incrementExact(command.getVersion()), execution.getVersion())
            || !Objects.equals(command.getFailureCode(), execution.getFailureCode())
            || execution.getClaimToken() != null || execution.getLeaseUntil() != null
            || (command.getTaskId() != null && !command.getTaskId().equals(execution.getTaskId()))
            || (command.getAttemptCount() != null && !command.getAttemptCount().equals(execution.getAttemptCount()))
            || (command.getScheduleVersion() != null
                && !command.getScheduleVersion().equals(execution.getScheduleVersion()))) {
            throw stateConflict();
        }
        return execution;
    }

    private BizTaskDTO aggregateFailure(BizTaskExecutionDTO command, BizTaskExecutionDO execution, BizTaskDO task,
        String failureCode, String failureMessage, BizTaskEventDTO failureEvent, boolean leaseRecovery) {
        long failedCount = (long) nonNull(task.getFailedCount()) + 1L;
        long terminalCount = (long) nonNull(task.getSuccessCount()) + failedCount
            + nonNull(task.getMissedCount()) + nonNull(task.getCancelledCount());
        int plannedCount = nonNull(task.getPlannedCount());
        Assert.isTrue(plannedCount > 0 && terminalCount <= plannedCount, "任务终态计数超过计划数");
        String aggregateState = task.getState();
        LocalDateTime completedTime = null;
        if (leaseRecovery) {
            if (nonNull(task.getSuccessCount()) < 0 || nonNull(task.getFailedCount()) < 0
                || nonNull(task.getMissedCount()) < 0 || nonNull(task.getCancelledCount()) < 0) throw stateConflict();
            var next = bizTaskAssembler.doToDto(task);
            next.setFailedCount(Math.toIntExact(failedCount));
            String terminal = terminalStates.resolve(next);
            if (terminal != null) {
                aggregateState = terminal;
                completedTime = command.getFinishedAt();
            }
        } else if (terminalCount == plannedCount) {
            if (TaskStateEnum.CANCELLING.name().equals(task.getState())) {
                aggregateState = TaskStateEnum.CANCELLED.name();
            } else if (failedCount == plannedCount) {
                aggregateState = TaskStateEnum.FAILED.name();
            } else {
                aggregateState = TaskStateEnum.PARTIAL_COMPLETED.name();
            }
            completedTime = command.getFinishedAt();
        }
        // A periodic task tracks its own progress. Never replace a newer parent revision with a stale attempt.
        boolean preserve = leaseRecovery && (TaskModeEnum.FIXED_RATE.name().equals(task.getTaskMode())
            || nonNull(task.getProgressRevision()) > nonNull(execution.getProgressRevision()));
        int taskAffected = bizTaskMapper.applyExecutionFailure(task.getTaskId(), nonNull(task.getVersion()),
            execution.getExecutionId(), command.getFinishedAt(),
            nonNull(preserve ? task.getProgressCurrent() : execution.getProgressCurrent()),
            nonNull(preserve ? task.getProgressTotal() : execution.getProgressTotal()),
            preserve ? task.getProgressMessage() : execution.getProgressMessage(),
            nonNull(preserve ? task.getProgressRevision() : execution.getProgressRevision()),
            aggregateState, completedTime, failureCode, BusinessTaskDataSanitizer.sanitizeMessage(failureMessage),
            command.getUpdateTime() == null ? command.getHeartbeatAt() : command.getUpdateTime());
        if (taskAffected != 1) {
            throw stateConflict();
        }
        if (!bizTaskEventManager.append(failureEvent)) {
            throw stateConflict();
        }
        BizTaskDO updated = requireTask(task.getTaskId());
        // Keep the existing refresh types for normal handler failures.
        publishExecutionFailure(updated, execution, failureEvent.getFailureCode(), command.getFinishedAt(),
            leaseRecovery ? TaskEventTypeEnum.LEASE_EXPIRED : TaskEventTypeEnum.FAILED);
        publishTaskStateEvent(updated, updated.getState(), command.getFinishedAt(),
            leaseRecovery ? TaskEventTypeEnum.LEASE_EXPIRED : TaskEventTypeEnum.SUCCEEDED);
        return bizTaskAssembler.doToDto(updated);
    }

    /** Finalizes a cooperative cancellation observed by the current cancellable worker before promotion. */
    @Transactional(rollbackFor = Exception.class)
    public BizTaskDTO completeImageCancellation(BizTaskExecutionDTO claim, String workerNode, LocalDateTime now) {
        Assert.hasText(claim.getClaimToken(), "claimToken不能为空");
        Assert.hasText(workerNode, "workerNode不能为空");
        var execution = requireRunningExecution(claim);
        var task = requireTask(execution.getTaskId());
        if (!task.getTaskId().equals(claim.getTaskId()) || !execution.getExecutionId().equals(claim.getExecutionId())
            || !(ImageConstant.TASK_TYPE_IMAGE_COLLECTION.equals(task.getTaskType())
                || "VISION_PIPELINE".equals(task.getTaskType()))
            || !(TaskModeEnum.ONCE.name().equals(task.getTaskMode()) || TaskModeEnum.FIXED_RATE.name().equals(task.getTaskMode()))
            || !TaskStateEnum.CANCELLING.name().equals(task.getState()) || task.getVersion() == null
            || claim.getScheduleVersion() == null || !claim.getScheduleVersion().equals(execution.getScheduleVersion())
            || !claim.getScheduleVersion().equals(task.getScheduleVersion())
            || execution.getVersion() == null || !workerNode.equals(execution.getWorkerNode())
            || nonNull(claim.getAttemptCount()) <= 0 || !claim.getAttemptCount().equals(execution.getAttemptCount())
            || execution.getLeaseUntil() == null || !execution.getLeaseUntil().isAfter(now)
            || execution.getResultRefType() != null || execution.getResultRefId() != null || execution.getResultSummary() != null) {
            throw stateConflict();
        }
        long total = 1L + nonNull(task.getSuccessCount()) + nonNull(task.getFailedCount())
            + nonNull(task.getMissedCount()) + nonNull(task.getCancelledCount());
        int planned = nonNull(task.getPlannedCount());
        if (total > planned) throw stateConflict();
        boolean vision = "VISION_PIPELINE".equals(task.getTaskType());
        int cancelledExecution = vision
            ? bizTaskExecutionMapper.cancelClaimedVision(execution, task.getVersion(), now)
            : bizTaskExecutionMapper.cancelClaimedImage(execution, task.getVersion(), now);
        if (cancelledExecution != 1) {
            throw stateConflict();
        }
        // Other running claims and future slots remain the responsibility of the existing reconciler.
        String state = total == planned ? TaskStateEnum.CANCELLED.name() : TaskStateEnum.CANCELLING.name();
        int cancelledTask = vision
            ? bizTaskMapper.applyVisionCancellation(task.getTaskId(), task.getVersion(), execution.getExecutionId(), now, state)
            : bizTaskMapper.applyImageCancellation(task.getTaskId(), task.getVersion(), execution.getExecutionId(), now, state);
        if (cancelledTask != 1) throw stateConflict();
        if (vision) {
            // The frame asset retains its original TTL. Only the recovery pointer is owned by this execution.
            visionCheckpoints.retirePending(task.getTaskId(), execution.getExecutionId(), execution.getAttemptCount(),
                "CANCELLED", now);
        }

        var event = new BizTaskEventDTO();
        event.setEventId(TaskConstant.EVENT_ID_PREFIX + UUID.randomUUID().toString().replace("-", ""));
        event.setCreateTime(now);
        event.setOccurredAt(now);
        event.setTaskId(task.getTaskId());
        event.setExecutionId(execution.getExecutionId());
        event.setWorkerNode(workerNode);
        event.setAttemptNo(claim.getAttemptCount());
        event.setEventType(TaskEventTypeEnum.CANCELLED.name());
        event.setFromState(TaskExecutionStateEnum.RUNNING.name());
        event.setToState(TaskExecutionStateEnum.CANCELLED.name());
        event.setDedupeKey("execution-cancelled:" + execution.getExecutionId());
        event.setEventData("{}");
        if (!bizTaskEventManager.append(event)) throw stateConflict();
        var updated = requireTask(task.getTaskId());
        publishExecutionTerminalEvent(updated, execution, now, TaskEventTypeEnum.CANCELLED);
        publishTaskStateEvent(updated, state, now, TaskEventTypeEnum.CANCELLED);
        return bizTaskAssembler.doToDto(updated);
    }

    /** Completes cooperative cancellation for all task types that expose a cancellable long-running claim. */
    @Transactional(rollbackFor = Exception.class)
    public BizTaskDTO completeCancellableCancellation(BizTaskExecutionDTO claim, String workerNode, LocalDateTime now) {
        return completeImageCancellation(claim, workerNode, now);
    }

    private void validateCommand(BizTaskExecutionDTO command, TaskExecutionResult result,
        BizTaskEventDTO successEvent) {
        Assert.notNull(command, "执行完成命令不能为空");
        Assert.hasText(command.getExecutionId(), "executionId不能为空");
        Assert.hasText(command.getTaskId(), "taskId不能为空");
        Assert.hasText(command.getClaimToken(), "claimToken不能为空");
        Assert.isTrue(TaskExecutionStateEnum.SUCCEEDED.name().equals(command.getState()),
            "成功完成命令状态必须为SUCCEEDED");
        Assert.notNull(command.getFinishedAt(), "finishedAt不能为空");
        Assert.notNull(command.getUpdateTime(), "updateTime不能为空");
        Assert.notNull(result, "成功执行结果不能为空");
        Assert.notNull(successEvent, "成功完成事件不能为空");
        Assert.isTrue(command.getTaskId().equals(successEvent.getTaskId()), "完成事件taskId不匹配");
        Assert.isTrue(command.getExecutionId().equals(successEvent.getExecutionId()),
            "完成事件executionId不匹配");
        Assert.isTrue(TaskEventTypeEnum.SUCCEEDED.name().equals(successEvent.getEventType()),
            "成功完成事件类型必须为SUCCEEDED");
    }

    private void validateFailureCommand(BizTaskExecutionDTO command, String failureCode,
        BizTaskEventDTO failureEvent) {
        Assert.notNull(command, "执行失败命令不能为空");
        Assert.hasText(command.getExecutionId(), "executionId不能为空");
        Assert.hasText(command.getTaskId(), "taskId不能为空");
        Assert.hasText(command.getClaimToken(), "claimToken不能为空");
        Assert.hasText(failureCode, "failureCode不能为空");
        Assert.isTrue(TaskExecutionStateEnum.FAILED.name().equals(command.getState()),
            "失败完成命令状态必须为FAILED");
        Assert.notNull(command.getFinishedAt(), "finishedAt不能为空");
        Assert.notNull(command.getUpdateTime(), "updateTime不能为空");
        Assert.notNull(failureEvent, "失败完成事件不能为空");
        Assert.isTrue(command.getTaskId().equals(failureEvent.getTaskId()), "失败事件taskId不匹配");
        Assert.isTrue(command.getExecutionId().equals(failureEvent.getExecutionId()),
            "失败事件executionId不匹配");
        Assert.isTrue(TaskEventTypeEnum.FAILED.name().equals(failureEvent.getEventType()),
            "失败完成事件类型必须为FAILED");
    }

    // Reject an expired worker before invoking a completion participant. The conditional UPDATE
    // checks the lease again, while the recovery scanner uses its own expired-lease predicate.
    private void requireLivePipeline(BizTaskDO task, BizTaskExecutionDO execution, LocalDateTime finishedAt) {
        if (!"VISION_PIPELINE".equals(task.getTaskType())) return;
        if (execution.getLeaseUntil() == null || !execution.getLeaseUntil().isAfter(finishedAt)
            || !execution.getLeaseUntil().isAfter(LocalDateTime.now())
            || execution.getScheduleVersion() == null || !execution.getScheduleVersion().equals(task.getScheduleVersion())
            || !(TaskStateEnum.RUNNING.name().equals(task.getState()) || TaskStateEnum.PAUSED.name().equals(task.getState()))) {
            throw stateConflict();
        }
    }

    private BizTaskExecutionDO requireRunningExecution(BizTaskExecutionDTO command) {
        BizTaskExecutionDO execution = bizTaskExecutionService.getOne(
            new LambdaQueryWrapper<BizTaskExecutionDO>()
                .eq(BizTaskExecutionDO::getExecutionId, command.getExecutionId()).last("LIMIT 1"));
        if (execution == null) {
            throw new ServiceException(ServiceExceptionEnum.TASK_EXECUTION_NOT_FOUND);
        }
        if (!TaskExecutionStateEnum.RUNNING.name().equals(execution.getState())
            || !command.getClaimToken().equals(execution.getClaimToken())) {
            throw stateConflict();
        }
        return execution;
    }

    private BizTaskDO findTask(String taskId) {
        return bizTaskService.getOne(new LambdaQueryWrapper<BizTaskDO>()
            .eq(BizTaskDO::getTaskId, taskId).last("LIMIT 1"));
    }

    private BizTaskDO requireTask(String taskId) {
        BizTaskDO task = findTask(taskId);
        if (task == null) {
            throw new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
        }
        return task;
    }

    private TaskAggregate aggregate(BizTaskDO task, long successCount, long terminalCount, int plannedCount,
        long executionCurrent, long executionTotal, LocalDateTime finishedAt) {
        TaskAggregate aggregate = new TaskAggregate();
        if (TaskModeEnum.FIXED_RATE.name().equals(task.getTaskMode())) {
            aggregate.progressCurrent = terminalCount;
            aggregate.progressTotal = plannedCount;
        } else {
            aggregate.progressCurrent = executionCurrent;
            aggregate.progressTotal = executionTotal;
        }
        aggregate.state = task.getState();
        if (terminalCount == plannedCount && TaskStateEnum.RUNNING.name().equals(task.getState())) {
            aggregate.state = successCount == plannedCount ? TaskStateEnum.COMPLETED.name()
                : TaskStateEnum.PARTIAL_COMPLETED.name();
            aggregate.completedTime = finishedAt;
        } else if (terminalCount == plannedCount
            && TaskStateEnum.CANCELLING.name().equals(task.getState())) {
            aggregate.state = TaskStateEnum.CANCELLED.name();
            aggregate.completedTime = finishedAt;
        }
        return aggregate;
    }

    private int nonNull(Integer value) {
        return value == null ? 0 : value;
    }

    private long nonNull(Long value) {
        return value == null ? 0L : value;
    }

    private ServiceException stateConflict() {
        return new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT);
    }

    private void publishExecutionTerminalEvent(BizTaskDO task, BizTaskExecutionDO execution,
        LocalDateTime occurredAt, TaskEventTypeEnum type) {
        if (businessTaskSseEventPublisher == null
            || TaskConstant.isDeviceExport(task.getTaskType(), task.getSubjectType())) {
            return;
        }
        BusinessTaskSseEvent event = new BusinessTaskSseEvent();
        event.setTopic(TaskConstant.SSE_EXECUTION_STATE);
        event.setTaskId(task.getTaskId());
        event.setExecutionId(execution.getExecutionId());
        event.setTaskType(task.getTaskType());
        event.setTaskState(task.getState());
        event.setExecutionState(type.name());
        event.setEventType(type.name());
        event.setProgressCurrent(execution.getProgressCurrent());
        event.setProgressTotal(execution.getProgressTotal());
        event.setProgressRevision(execution.getProgressRevision());
        event.setAttemptNo(execution.getAttemptCount());
        event.setTimestamp(toEpochMillis(occurredAt));
        businessTaskSseEventPublisher.publish(event);
    }

    private void publishTaskStateEvent(BizTaskDO task, String state, LocalDateTime occurredAt, TaskEventTypeEnum type) {
        if (businessTaskSseEventPublisher == null
            || TaskConstant.isDeviceExport(task.getTaskType(), task.getSubjectType())) {
            return;
        }
        BusinessTaskSseEvent event = new BusinessTaskSseEvent();
        event.setTopic(TaskConstant.SSE_TASK_STATE);
        event.setTaskId(task.getTaskId());
        event.setTaskType(task.getTaskType());
        event.setTaskState(state);
        event.setEventType(type.name());
        event.setScheduleVersion(task.getScheduleVersion());
        event.setTimestamp(toEpochMillis(occurredAt));
        businessTaskSseEventPublisher.publish(event);
    }

    private void publishExecutionFailure(BizTaskDO task, BizTaskExecutionDO execution, String failureCode,
        LocalDateTime occurredAt, TaskEventTypeEnum type) {
        if (businessTaskSseEventPublisher == null
            || TaskConstant.isDeviceExport(task.getTaskType(), task.getSubjectType())) {
            return;
        }
        BusinessTaskSseEvent executionEvent = new BusinessTaskSseEvent();
        executionEvent.setTopic(TaskConstant.SSE_EXECUTION_STATE);
        executionEvent.setTaskId(task.getTaskId());
        executionEvent.setExecutionId(execution.getExecutionId());
        executionEvent.setTaskType(task.getTaskType());
        executionEvent.setTaskState(task.getState());
        executionEvent.setExecutionState(TaskExecutionStateEnum.FAILED.name());
        executionEvent.setEventType(type.name());
        executionEvent.setFailureCode(failureCode);
        executionEvent.setProgressCurrent(execution.getProgressCurrent());
        executionEvent.setProgressTotal(execution.getProgressTotal());
        executionEvent.setProgressRevision(execution.getProgressRevision());
        executionEvent.setAttemptNo(execution.getAttemptCount());
        executionEvent.setTimestamp(toEpochMillis(occurredAt));
        businessTaskSseEventPublisher.publish(executionEvent);
    }

    private Long toEpochMillis(LocalDateTime value) {
        return value == null ? null : value.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static final class TaskAggregate {
        private long progressCurrent;
        private long progressTotal;
        private String state;
        private LocalDateTime completedTime;
    }
}
