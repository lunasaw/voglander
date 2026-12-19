package io.github.lunasaw.voglander.service.export;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** Recheck the current account, role and exact enabled menu grant, including during background work. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeviceExportAccess {
    static final String OWNER = "1";
    private final UserManager users;
    private final DeviceExportProperties properties;

    /** A missing export grant may hide the new subject only, never break historical task queries. */
    public boolean visibleInTaskCenter(UserDTO actor) {
        if (!properties.isEnabled()) return false;
        try {
            return canRead(actor);
        } catch (RuntimeException unavailable) {
            log.warn("设备清单授权读取失败，异常类型={}", unavailable.getClass().getSimpleName());
            return false;
        }
    }

    private boolean canRead(UserDTO actor) {
        return actor != null && Long.valueOf(1L).equals(actor.getId()) && Integer.valueOf(1).equals(actor.getStatus())
            && currentGrant();
    }

    void requireActor(UserDTO actor) {
        if (!canRead(actor)) throw denied();
    }

    void requireOwner(String owner) {
        if (!OWNER.equals(owner) || !currentGrant()) throw denied();
    }

    private boolean currentGrant() {
        return users.hasEnabledUserGrant(1L, "Device:Device:Query");
    }

    private static ServiceException denied() {
        return new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
    }
}
