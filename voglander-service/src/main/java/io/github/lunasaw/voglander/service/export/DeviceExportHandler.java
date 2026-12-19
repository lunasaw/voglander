package io.github.lunasaw.voglander.service.export;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.RetryDecision;
import io.github.lunasaw.voglander.client.domain.task.TaskAttemptContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCapabilities;
import io.github.lunasaw.voglander.client.domain.task.TaskCompletionContext;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateContext;
import io.github.lunasaw.voglander.client.domain.task.TaskExecutionResult;
import io.github.lunasaw.voglander.client.domain.task.TaskResultReference;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCompletionParticipant;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.BizTaskExecutionManager;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.DeviceExportManager;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;

/** Never registered as a general DATA_EXPORT handler. Only the dedicated command can create this subject. */
@Component
@RequiredArgsConstructor
public class DeviceExportHandler implements LongTaskHandlerRegistry.SubjectHandler {
    private final DeviceExportProperties properties;
    private final DeviceExportAccess access;
    private final DeviceExportManager exports;
    private final BizTaskManager tasks;
    private final BizTaskExecutionManager executions;
    private final Clock clock;

    @Autowired
    public DeviceExportHandler(DeviceExportProperties properties, DeviceExportAccess access,
        DeviceExportManager exports, BizTaskManager tasks, BizTaskExecutionManager executions) {
        this(properties, access, exports, tasks, executions, Clock.systemDefaultZone());
    }

    @Override public String taskType() { return TaskConstant.DATA_EXPORT; }
    @Override public String subjectType() { return TaskConstant.DEVICE_CSV; }
    @Override public int payloadVersion() { return 1; }
    @Override public TaskCapabilities capabilities() { return new TaskCapabilities(false, false, false, true, false); }

    @Override
    public void validate(TaskCreateContext context, JSONObject payload) {
        properties.requireRuntime();
        if (context == null || !"USER".equals(context.ownerType()) || context.organizationId() != null
            || !subjectType().equals(context.subjectType()) || !TaskConstant.DEVICE_CSV_SUBJECT.equals(context.subjectId())
            || payload == null || !payload.isEmpty()) throw invalid();
        access.requireOwner(context.ownerId());
    }

    @Override
    public TaskExecutionResult execute(LongTaskContext context, JSONObject payload) {
        if (payload == null || !payload.isEmpty()) throw invalid();
        String owner = DeviceExportAccess.OWNER;
        var generation = new TaskCompletionContext(context.taskId(), context.executionId(), context.attempt());
        var csv = new DeviceCsv(properties);
        long previous = checkpoint(context);
        Long upper = exports.upperBound();
        Long cursor = null;
        while (upper != null && (cursor == null || cursor < upper)) {
            checkpoint(context);
            var rows = exports.readBatch(cursor, upper, 500);
            if (rows.isEmpty()) break;
            for (var row : rows) {
                if ((cursor != null && row.getCursor() <= cursor) || row.getCursor() > upper) throw invalid();
                csv.append(row);
                cursor = row.getCursor();
            }
            context.reportProgress(Math.max(previous, csv.rows()), 0, "正在生成设备清单");
        }
        checkpoint(context);
        context.reportProgress(Math.max(previous, csv.rows()), 0, "设备清单已生成");
        String id = exports.stage(generation, owner, csv.rows(), csv.bytes(),
            Duration.ofHours(properties.getRetentionHours()).toMillis());
        try {
            checkpoint(context);
            return new TaskExecutionResult(new TaskResultReference(subjectType(), id),
                JSONObject.of("rows", csv.rows()), JSONObject.of("resultId", id),
                () -> exports.discard(generation, owner, id));
        } catch (RuntimeException failure) {
            exports.discard(generation, owner, id);
            throw failure;
        }
    }

    // Check the persisted lease before renewing it. A late worker must not revive an expired generation.
    private long checkpoint(LongTaskContext context) {
        properties.requireRuntime();
        context.cancellationToken().throwIfCancellationRequested();
        var task = tasks.getForExecution(context.taskId());
        if (!DeviceExportService.matches(task, context.taskId(), DeviceExportAccess.OWNER)
            || !"RUNNING".equals(task.getState()) || !"{}".equals(task.getPayload())) throw invalid();
        access.requireOwner(task.getOwnerId());
        var execution = executions.getForClaim(context.executionId());
        if (execution == null || !context.taskId().equals(execution.getTaskId())
            || !Integer.valueOf(context.attempt()).equals(execution.getAttemptCount())
            || !"RUNNING".equals(execution.getState()) || execution.getLeaseUntil() == null
            || !execution.getLeaseUntil().isAfter(LocalDateTime.now(clock)) || !context.heartbeat()) {
            throw new ServiceException(ServiceExceptionEnum.TASK_LEASE_EXPIRED);
        }
        return execution.getProgressCurrent() == null ? 0 : execution.getProgressCurrent();
    }

    @Override
    public TaskCompletionParticipant completionParticipant() {
        return (context, data) -> {
            String id = data.getString("resultId");
            if (id == null || data.size() != 1) throw invalid();
            properties.requireRuntime();
            access.requireOwner(DeviceExportAccess.OWNER);
            exports.promote(context, DeviceExportAccess.OWNER, id);
        };
    }

    @Override
    public RetryDecision classify(Throwable failure, TaskAttemptContext context) {
        if (failure instanceof TransientDataAccessException) {
            return RetryDecision.retryable("EXPORT_STORE_UNAVAILABLE", "设备清单存储暂不可用");
        }
        if (failure instanceof ServiceException error) {
            if (Integer.valueOf(ServiceExceptionEnum.TASK_LIMIT_EXCEEDED.getCode()).equals(error.getCode())) {
                return RetryDecision.permanent("EXPORT_LIMIT_EXCEEDED", "设备清单超过导出上限");
            }
            if (Integer.valueOf(ServiceExceptionEnum.TASK_PERMISSION_DENIED.getCode()).equals(error.getCode())) {
                return RetryDecision.permanent("EXPORT_PERMISSION_DENIED", "设备清单导出权限失效");
            }
        }
        return RetryDecision.permanent("EXPORT_FAILED", "设备清单生成失败");
    }

    private static ServiceException invalid() {
        return new ServiceException(ServiceExceptionEnum.TASK_PAYLOAD_INVALID);
    }
}
