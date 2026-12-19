package io.github.lunasaw.voglander.iptv;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.event.BusinessTaskSseEvent;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.manager.domaon.dto.UserDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.service.sse.BusinessTaskSseEventListener;
import io.github.lunasaw.voglander.service.sse.SseEventBus;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.service.task.BusinessTaskAuthorizationService;
import io.github.lunasaw.voglander.service.task.LongTaskHandlerRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class IptvTaskExposureTest {
    private final BusinessTaskAuthorizationService authorization = new BusinessTaskAuthorizationService();

    @Test
    void preservesTheTaskQueryFilterButExcludesPrivateRowsFromEveryScope() {
        var reader = new UserDTO();
        reader.setId(434L);
        reader.setPermissions(List.of(TaskConstant.PERMISSION_QUERY));
        var other = new UserDTO();
        other.setId(435L);
        other.setPermissions(List.of("iptv:view", "iptv:sync"));
        for (String type : List.of("IPTV_SYNC", "iptv_sync", " Iptv_SyNc ", " IPTV_SYNC ")) {
            var scope = authorization.queryScope(reader, type);
            assertThat(scope.getAllowedTaskTypes()).containsExactly(type);
            assertThat(scope.getExcludedTaskTypes()).contains(TaskConstant.IPTV_SYNC);
            assertThatThrownBy(() -> authorization.queryScope(other, type)).isInstanceOf(ServiceException.class);
        }
    }

    @Test
    void genericPermissionsCannotControlOrRetryIptv() {
        var admin = new UserDTO();
        admin.setId(1L);
        admin.setPermissions(List.of(TaskConstant.PERMISSION_QUERY, TaskConstant.PERMISSION_CONTROL,
            "iptv:view", "iptv:sync"));
        var tasks = mock(BizTaskManager.class);
        var service = new BizTaskCreateService(mock(LongTaskHandlerRegistry.class), tasks);
        for (String type : List.of("IPTV_SYNC", " iptv_sync ")) {
            assertThatThrownBy(() -> authorization.requireControl(admin, type)).isInstanceOf(ServiceException.class);
            var task = new BizTaskDTO();
            task.setTaskType(type);
            assertThatThrownBy(() -> service.manualRetry(task, null, null, authorization.controlLookupScope(admin)))
                .isInstanceOf(ServiceException.class);
        }
        verifyNoInteractions(tasks);
    }

    @Test
    void hidesIptvFromTheGenericEventBus() {
        var bus = mock(SseEventBus.class);
        var listener = new BusinessTaskSseEventListener(bus);
        var event = new BusinessTaskSseEvent();
        event.setTopic(TaskConstant.SSE_TASK_STATE);
        event.setTaskType("IPTV_SYNC");
        listener.onCommitted(event);
        event.setTaskType(" iptv_sync ");
        listener.onCommitted(event);
        verifyNoInteractions(bus);
    }
}
