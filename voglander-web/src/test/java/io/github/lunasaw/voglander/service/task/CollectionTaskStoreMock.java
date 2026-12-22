package io.github.lunasaw.voglander.service.task;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageCollectionConfigDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageCollectionEnrichedDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskAccessScopeDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskQueryDTO;
import io.github.lunasaw.voglander.manager.manager.ImageCollectionConfigManager;
import io.github.lunasaw.voglander.repository.entity.BizTaskDO;
import io.github.lunasaw.voglander.repository.entity.BizTaskExecutionDO;
import io.github.lunasaw.voglander.service.image.ImageCollectionApplicationService;
import io.github.lunasaw.voglander.service.image.ImageCollectionCreateTransaction;
import io.github.lunasaw.voglander.service.image.ImageCollectionRetryTransaction;
import io.github.lunasaw.voglander.service.image.ImageCollectionTaskHandler;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.web.api.auth.AuthenticatedUserResolver;
import io.github.lunasaw.voglander.web.api.task.BusinessTaskController;
import io.github.lunasaw.voglander.web.api.task.assembler.BusinessTaskWebAssembler;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Adds camera config storage and schedule writes to the shared, in-memory task mapper fixture. */
public final class CollectionTaskStoreMock {
    private final DeviceExportStoreMock store = new DeviceExportStoreMock();
    private final Map<String, ImageCollectionConfigDTO> configs = new HashMap<>();
    private final LongTaskHandlerRegistry handlers = new LongTaskHandlerRegistry(List.of(new ImageCollectionTaskHandler()));
    private final ImageCollectionConfigManager images = mock(ImageCollectionConfigManager.class);
    private final BizTaskCreateService create = new BizTaskCreateService(handlers, store.taskManager, store.clock,
        null, new ImageCollectionRetryTransaction(images));

    public BusinessTaskController tasks(AuthenticatedUserResolver users, BusinessTaskAuthorizationService guards) {
        return new BusinessTaskController(store.taskManager, store.executionManager, store.eventManager, handlers,
            new BusinessTaskWebAssembler(), create, users, guards);
    }

    public ImageCollectionApplicationService collection(DeviceManager devices, DeviceChannelManager channels,
        ImageProperties properties) {
        return new ImageCollectionApplicationService(create, images, devices, channels, properties, store.taskManager,
            handlers, new ImageCollectionCreateTransaction(create, images));
    }

    public CollectionTaskStoreMock() {
        when(images.create(any())).thenAnswer(i -> {
            var config = i.getArgument(0, ImageCollectionConfigDTO.class);
            assertNull(configs.put(config.getTaskId(), config));
            return config;
        });
        when(images.getByTaskId(anyString())).thenAnswer(i -> configs.get(i.getArgument(0, String.class)));
        when(images.getEnrichedDetail(anyString(), any())).thenAnswer(i -> detail(i.getArgument(0), i.getArgument(1)));
        when(images.getEnrichedPage(any(), any(), any(), any(), anyInt(), anyInt())).thenAnswer(i -> {
            BizTaskQueryDTO query = i.getArgument(0);
            var rows = configs.keySet().stream().map(key -> detail(key, i.getArgument(3)))
                .filter(row -> query.getTaskName() == null || query.getTaskName().equals(row.getTask().getTaskName())).toList();
            var page = new Page<ImageCollectionEnrichedDTO>(i.getArgument(4, Integer.class), i.getArgument(5, Integer.class));
            page.setRecords(rows);
            page.setTotal(rows.size());
            return page;
        });
        when(store.taskWrites.transitionState(any(), anyInt(), any(), any(), any())).thenAnswer(i -> {
            var task = store.tasks.get(i.getArgument(0, String.class));
            if (task == null || !task.getVersion().equals(i.getArgument(1))
                || !i.<List<String>>getArgument(2).contains(task.getState())) return 0;
            task.setState(i.getArgument(3));
            task.setUpdateTime(i.getArgument(4));
            task.setVersion(task.getVersion() + 1);
            return 1;
        });
        when(store.taskWrites.reschedulePaused(any(), anyInt(), any(), any(), any(), any(), anyInt(), anyInt(), any()))
            .thenAnswer(i -> {
                var task = store.tasks.get(i.getArgument(0, String.class));
                if (task == null || !task.getVersion().equals(i.getArgument(1)) || !"PAUSED".equals(task.getState())) return 0;
                task.setScheduleStartTime(i.getArgument(2));
                task.setScheduleEndTime(i.getArgument(3));
                task.setIntervalSeconds(i.getArgument(4));
                task.setNextPlanTime(i.getArgument(5));
                task.setScheduleVersion(i.getArgument(6));
                task.setPlannedCount(i.getArgument(7));
                task.setUpdateTime(i.getArgument(8));
                task.setVersion(task.getVersion() + 1);
                return 1;
            });
        when(store.taskWrites.selectCancellingTaskIds()).thenAnswer(i -> store.tasks.values().stream()
            .filter(t -> "CANCELLING".equals(t.getState())).map(BizTaskDO::getTaskId).toList());
        when(store.taskWrites.finishCancellation(any(), any())).thenAnswer(i -> {
            var task = store.tasks.get(i.getArgument(0, String.class));
            if (task == null || !"CANCELLING".equals(task.getState())) return 0;
            assertTrue(store.executions.isEmpty(), "Only unused future schedules in this fixture");
            task.setState("CANCELLED");
            task.setNextPlanTime(null);
            task.setCancelledCount(task.getPlannedCount() - task.getSuccessCount() - task.getFailedCount() - task.getMissedCount());
            task.setCompletedTime(i.getArgument(1));
            task.setVersion(task.getVersion() + 1);
            return 1;
        });
    }

    private ImageCollectionEnrichedDTO detail(String key, BizTaskAccessScopeDTO scope) {
        if (!configs.containsKey(key)) return null;
        var result = new ImageCollectionEnrichedDTO();
        result.setConfig(configs.get(key));
        result.setTask(store.taskManager.getByTaskId(key, scope));
        return result;
    }

    public long now() {
        return store.clock.millis();
    }

    public void reconcile(String taskId) {
        new BusinessTaskCancellationReconciler(store.taskManager).run();
        verify(store.taskWrites).cancelPendingExecutions(eq(taskId), any());
        verify(store.taskWrites).finishCancellation(eq(taskId), any());
    }

    public void assertCounts(int tasks, int executions) {
        assertEquals(tasks, store.tasks.size());
        assertEquals(tasks, configs.size());
        assertEquals(executions, store.executions.size());
    }

    /** Reproduce BusinessFixtures synthetic history, with no database or external camera. */
    public void seedFailure(ImageCollectionConfigDTO config, String executionId, String name, String failureCode) {
        var now = LocalDateTime.now(store.clock);
        var payload = new JSONObject();
        payload.put("payloadVersion", 1);
        payload.put("deviceId", config.getDeviceId());
        payload.put("channelId", config.getChannelId());
        payload.put("collectionMode", "ONCE");
        config.setCaptureOptions(payload);
        configs.put(config.getTaskId(), config);
        var task = new BizTaskDO();
        task.setTaskId(config.getTaskId());
        task.setTaskType("IMAGE_COLLECTION");
        task.setTaskName(name);
        task.setTaskMode("ONCE");
        task.setState("FAILED");
        task.setPayload(payload.toJSONString());
        task.setPayloadVersion(1);
        task.setCompletedTime(now);
        task.setLastExecutionId(executionId);
        task.setLastFailureCode(failureCode);
        task.setFailedCount(1);
        task.setPlannedCount(1);
        task.setOwnerType("USER");
        task.setOwnerId("1");
        task.setSubjectType("CAMERA");
        task.setSubjectId(config.getDeviceId());
        task.setBizKey("IMAGE_COLLECTION:" + config.getDeviceId() + ":" + config.getChannelId());
        store.tasks.put(task.getTaskId(), task);
        var execution = new BizTaskExecutionDO();
        execution.setExecutionId(executionId);
        execution.setTaskId(task.getTaskId());
        execution.setState("FAILED");
        execution.setMaxAttempts(3);
        execution.setAttemptCount(3);
        execution.setFailureCode(failureCode);
        execution.setRetryable(true);
        execution.setStartedAt(now);
        execution.setFinishedAt(now);
        execution.setPlannedAt(now);
        store.executions.put(executionId, execution);
    }
}
