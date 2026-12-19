package io.github.lunasaw.voglander.service.task;

import java.util.Collections;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import io.github.lunasaw.voglander.common.constant.image.ImageConstant;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.service.export.DeviceExportAccess;

/** Creates trusted task scopes and enforces task-type-specific control permissions. */
@Service
public class BusinessTaskAuthorizationService {

    private final DeviceExportAccess deviceExports;

    public BusinessTaskAuthorizationService() {
        this(null);
    }

    @Autowired
    public BusinessTaskAuthorizationService(DeviceExportAccess deviceExports) {
        this.deviceExports = deviceExports;
    }

    public BizTaskAccessScopeDTO queryScope(UserDTO actor, String requestedTaskType) {
        if (TaskConstant.isPrivateVisionPluginType(requestedTaskType)) throw denied();
        if (hasPermission(actor, TaskConstant.PERMISSION_QUERY)) {
            var scope = globalScope(StringUtils.hasText(requestedTaskType)
                ? Collections.singleton(requestedTaskType) : null);
            if ((scope.getAllowedTaskTypes() == null || scope.getAllowedTaskTypes().contains(TaskConstant.DATA_EXPORT))
                && deviceExports != null && deviceExports.visibleInTaskCenter(actor)) {
                scope.setDeviceExportOwnerId(actor.getId().toString());
            }
            return scope;
        }
        if (hasPermission(actor, ImageConstant.PERMISSION_COLLECTION_QUERY)
            && (!StringUtils.hasText(requestedTaskType)
                || ImageConstant.TASK_TYPE_IMAGE_COLLECTION.equals(requestedTaskType))) {
            return globalScope(Collections.singleton(ImageConstant.TASK_TYPE_IMAGE_COLLECTION));
        }
        throw denied();
    }

    public BizTaskAccessScopeDTO imageCollectionQueryScope(UserDTO actor) {
        if (!hasPermission(actor, ImageConstant.PERMISSION_COLLECTION_QUERY)) throw denied();
        return globalScope(Collections.singleton(ImageConstant.TASK_TYPE_IMAGE_COLLECTION));
    }

    public void requireControl(UserDTO actor, String taskType) {
        if (TaskConstant.isDomainOnly(taskType)
            || TaskConstant.isPrivateVisionPluginType(taskType)
            || !hasPermission(actor, TaskConstant.PERMISSION_CONTROL)) throw denied();
        if (ImageConstant.TASK_TYPE_IMAGE_COLLECTION.equals(taskType)
            && !hasPermission(actor, ImageConstant.PERMISSION_COLLECTION_CONTROL)) throw denied();
    }

    public BizTaskAccessScopeDTO controlLookupScope(UserDTO actor) {
        if (!hasPermission(actor, TaskConstant.PERMISSION_CONTROL)) throw denied();
        if (hasPermission(actor, ImageConstant.PERMISSION_COLLECTION_CONTROL)) return globalScope(null);
        Set<String> nonImageTypes = new java.util.LinkedHashSet<>();
        for (io.github.lunasaw.voglander.common.enums.task.BusinessTaskTypeEnum value
            : io.github.lunasaw.voglander.common.enums.task.BusinessTaskTypeEnum.values()) {
            if (!ImageConstant.TASK_TYPE_IMAGE_COLLECTION.equals(value.name())) nonImageTypes.add(value.name());
        }
        return globalScope(Collections.unmodifiableSet(nonImageTypes));
    }

    /** A partial controller can operate non-image tasks but must not distinguish hidden image IDs from missing IDs. */
    public boolean hasTaskControlWithoutImageControl(UserDTO actor) {
        return hasPermission(actor, TaskConstant.PERMISSION_CONTROL)
            && !hasPermission(actor, ImageConstant.PERMISSION_COLLECTION_CONTROL);
    }

    public boolean hasPermission(UserDTO actor, String permission) {
        return actor != null && actor.getId() != null && actor.getPermissions() != null
            && actor.getPermissions().contains(permission);
    }

    private BizTaskAccessScopeDTO globalScope(Set<String> allowedTaskTypes) {
        BizTaskAccessScopeDTO scope = BizTaskAccessScopeDTO.global();
        scope.setAllowedTaskTypes(allowedTaskTypes);
        scope.setExcludedTaskTypes(TaskConstant.DOMAIN_ONLY_TYPES);
        scope.setExcludePrivateVisionPlugin(true);
        return scope;
    }

    private ServiceException denied() {
        return new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
    }
}
