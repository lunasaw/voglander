package io.github.lunasaw.voglander.service.vision.runtime;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCreateResultDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineEventReadManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateTaskManager;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineTaskDO;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineCheckpointMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateTaskMapper.Identity;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;

/** Keep template authorization, idempotency, creation and release binding real up to the scheduler and storage. */
final class CanvasTaskStore {
    final Map<String, TaskCreateCommand> commands = new HashMap<>();
    final Map<String, VisionPipelineTaskDO> rows = new HashMap<>();
    private final Map<String, String> remembered = new HashMap<>();

    VisionTemplateTaskService service(VisionTemplateService access, VisionTemplateManager manager, VisionPipelineBindings bindings) {
        var create = mock(BizTaskCreateService.class);
        var pipeline = mock(VisionPipelineTaskMapper.class);
        var tasks = mock(VisionTemplateTaskMapper.class);
        when(create.createResult(any())).thenAnswer(call -> {
            var task = new BizTaskDTO();
            task.setTaskId("btask_vp_" + UUID.randomUUID().toString().replace("-", ""));
            commands.put(task.getTaskId(), call.getArgument(0));
            return new BizTaskCreateResultDTO(true, task, null);
        });
        when(pipeline.insert(any(VisionPipelineTaskDO.class))).thenAnswer(call -> {
            VisionPipelineTaskDO row = call.getArgument(0);
            assertNull(rows.put(row.getTaskId(), row));
            return 1;
        });
        when(tasks.active(anyString(), anyString(), anyString())).thenAnswer(call -> rows.values().stream()
            .filter(row -> row.getReleaseId().equals(call.getArgument(0)) && row.getDeviceId().equals(call.getArgument(1))
                && row.getChannelId().equals(call.getArgument(2)))
            .map(this::identity).findFirst().orElse(null));
        when(tasks.remember(anyLong(), anyString(), anyString())).thenAnswer(call -> {
            assertNull(remembered.put(call.getArgument(0) + ":" + call.getArgument(1), call.getArgument(2)));
            return 1;
        });
        when(tasks.replay(anyLong(), anyString())).thenAnswer(call -> {
            var id = remembered.get(call.getArgument(0) + ":" + call.getArgument(1));
            return id == null ? null : identity(rows.get(id));
        });
        var executions = new VisionPipelineExecutionManager(pipeline, mock(VisionPipelineCheckpointMapper.class));
        var service = new VisionPipelineTaskService(bindings, executions, create, manager);
        var records = new VisionTemplateTaskManager(tasks, mock(VisionPipelineEventReadManager.class));
        return new VisionTemplateTaskService(access, manager, records, service, mock(BizTaskManager.class));
    }

    private Identity identity(VisionPipelineTaskDO row) {
        return new Identity(row.getTaskId(), commands.get(row.getTaskId()).ownerId(), row.getReleaseId(),
            row.getDeviceId(), row.getChannelId(), 1);
    }
}
