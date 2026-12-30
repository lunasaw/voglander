package io.github.lunasaw.voglander.service.vision.runtime;

import com.alibaba.fastjson2.JSONObject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import lombok.RequiredArgsConstructor;

/** Accepts a domain request and persists the single ONCE execution and its immutable extension atomically. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionPipelineTaskService {
    private final VisionPipelineBindings bindings;
    private final VisionPipelineExecutionManager executions;
    private final BizTaskCreateService tasks;
    private final VisionTemplateManager templates;

    public record Request(String releaseId, String deviceId, String channelId,
                          int intervalSeconds, int frameTtlSeconds, int maxFrames) {
        public Request(String releaseId, String deviceId, String channelId) {
            this(releaseId, deviceId, channelId, 5, 900, 0);
        }
    }

    @Transactional
    public String create(long actorId, String idempotencyKey, Request request) {
        var owner = String.valueOf(actorId);
        var checked = bindings.check(owner, request.releaseId(), request.deviceId(), request.channelId(),
            request.intervalSeconds(), request.frameTtlSeconds());
        var binding = checked.binding();
        var payload = JSONObject.of("payloadVersion", 1, "runtimeMode", "CONTINUOUS",
            "orchestration", JSONObject.of("releaseId", binding.release(), "graphSha256", binding.graphSha(),
                "planSha256", binding.planSha()),
            "source", JSONObject.of("deviceId", binding.device(), "channelId", binding.channel(), "sourceMode", binding.mode()),
            "sampling", JSONObject.of("intervalSeconds", binding.intervalSeconds(), "frameTtlSeconds", binding.frameTtlSeconds(),
                "maxFrames", request.maxFrames()), "plugin", checked.plugin());
        String businessKey = templates.managed(binding.orchestration())
            ? TaskConstant.VISION_TEMPLATE_KEY : binding.release();
        var command = new TaskCreateCommand(VisionPipelineTaskHandler.TYPE, "人员状态检测", null, "ONCE",
            null, null, null, payload, 1, businessKey, "CAMERA", binding.channel(), "USER", owner,
            null, idempotencyKey, 3);
        var result = tasks.createResult(command);
        String taskId = result.getAcceptedTask().getTaskId();
        if (result.isCreated()) executions.bind(taskId, binding, checked.deviceName(), checked.channelName());
        return taskId;
    }
}
