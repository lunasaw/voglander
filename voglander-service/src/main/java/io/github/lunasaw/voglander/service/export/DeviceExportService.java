package io.github.lunasaw.voglander.service.export;

import java.util.Set;
import java.util.function.Supplier;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.DeviceExportManager;
import io.github.lunasaw.voglander.service.idempotency.IdempotencyKeyValidator;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class DeviceExportService {
    private final DeviceExportProperties properties;
    private final DeviceExportAccess access;
    private final BizTaskCreateService creation;
    private final BizTaskManager tasks;
    private final DeviceExportManager exports;

    public String submit(UserDTO actor, String key, boolean unsupportedInput) {
        return authorized(actor, () -> {
            if (unsupportedInput) throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR);
            IdempotencyKeyValidator.validateRequired(key);
            properties.requireRuntime();
            var command = new TaskCreateCommand(TaskConstant.DATA_EXPORT, "设备清单", null, "ONCE",
                null, null, null, new JSONObject(), 1, null, TaskConstant.DEVICE_CSV,
                TaskConstant.DEVICE_CSV_SUBJECT, "USER", actor.getId().toString(), null, key, 2);
            return creation.createResult(command).getAcceptedTask().getTaskId();
        });
    }

    public byte[] download(UserDTO actor, String taskId) {
        return authorized(actor, () -> {
            properties.requireEnabled();
            String owner = actor.getId().toString();
            var scope = BizTaskAccessScopeDTO.owner("USER", owner);
            scope.setAllowedTaskTypes(Set.of(TaskConstant.DATA_EXPORT));
            scope.setDeviceExportOwnerId(owner);
            BizTaskDTO task = tasks.getByTaskId(taskId, scope);
            if (!matches(task, taskId, owner)) throw missing();
            if ("RUNNING".equals(task.getState()) || "SCHEDULED".equals(task.getState())
                || "CANCELLING".equals(task.getState()) || "PAUSED".equals(task.getState())) {
                throw new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT);
            }
            if (!"COMPLETED".equals(task.getState()) || !Integer.valueOf(1).equals(task.getSuccessCount())
                || !TaskConstant.DEVICE_CSV.equals(task.getResultRefType())
                || task.getResultRefId() == null || task.getLastExecutionId() == null) throw missing();
            byte[] bytes = exports.download(task);
            access.requireActor(actor);
            return bytes;
        });
    }

    static boolean matches(BizTaskDTO task, String taskId, String owner) {
        return task != null && taskId.equals(task.getTaskId())
            && TaskConstant.isDeviceExport(task.getTaskType(), task.getSubjectType())
            && TaskConstant.DEVICE_CSV_SUBJECT.equals(task.getSubjectId())
            && "USER".equals(task.getOwnerType()) && owner.equals(task.getOwnerId())
            && task.getOrganizationId() == null && "ONCE".equals(task.getTaskMode())
            && Integer.valueOf(1).equals(task.getPayloadVersion())
            && task.getOriginTaskId() == null && task.getOriginExecutionId() == null;
    }

    private <T> T authorized(UserDTO actor, Supplier<T> work) {
        try {
            access.requireActor(actor);
            return work.get();
        } catch (ServiceException rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            log.warn("设备导出存储不可用，异常类型={}", failure.getClass().getSimpleName());
            throw new ServiceException(ServiceExceptionEnum.TASK_HANDLER_FAILED);
        }
    }

    private static ServiceException missing() {
        return new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND);
    }
}
