package io.github.lunasaw.voglander.web.api.task;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import org.junit.jupiter.api.Test;

import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

final class VisionPrivateTaskLegacyGuardTest {
    @Test void legacyEndpointsHaveNoAuthorityOverThePrivateType() {
        var actor = new UserDTO();
        actor.setId(7L);
        actor.setStatus(1);
        actor.setPermissions(List.of(TaskConstant.PERMISSION_QUERY,TaskConstant.PERMISSION_CONTROL));
        var auth = new BusinessTaskAuthorizationService();
        assertThrows(ServiceException.class, () -> auth.queryScope(actor,"VISION_PLUGIN"));
        assertThrows(ServiceException.class, () -> auth.queryScope(actor,"vision_plugin"));
        assertThrows(ServiceException.class, () -> auth.requireControl(actor,"VISION_PLUGIN"));
        assertTrue(auth.queryScope(actor,"EXISTING_CUSTOM_TYPE").getAllowedTaskTypes().contains("EXISTING_CUSTOM_TYPE"));
        assertNull(auth.queryScope(actor,null).getAllowedTaskTypes());
    }
}
