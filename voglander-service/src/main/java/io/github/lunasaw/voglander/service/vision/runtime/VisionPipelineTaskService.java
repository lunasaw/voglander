package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.Optional;

import com.alibaba.fastjson2.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.domain.task.TaskCreateCommand;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionTemplateManager;
import io.github.lunasaw.voglander.service.task.BizTaskCreateService;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.service.idempotency.IdempotencyKeyValidator;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler;

/** Accepts a domain request and persists the single ONCE execution and its immutable extension atomically. */
@Service
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionPipelineTaskService {
    private final VisionPipelineBindings bindings;
    private final VisionPipelineExecutionManager executions;
    private final BizTaskCreateService tasks;
    private final VisionTemplateManager templates;

    private final Optional<PluginFlowPort> flowPort;
    static final int FLOW_FRAME_TTL = 900;
    static final String FLOW_BUSINESS_KEY = "VISION_PLUGIN_FLOW";

    public VisionPipelineTaskService(VisionPipelineBindings bindings, VisionPipelineExecutionManager executions,
        BizTaskCreateService tasks, VisionTemplateManager templates) {
        this(bindings, executions, tasks, templates, Optional.empty());
    }

    @Autowired
    public VisionPipelineTaskService(VisionPipelineBindings bindings, VisionPipelineExecutionManager executions,
        BizTaskCreateService tasks, VisionTemplateManager templates, Optional<PluginFlowPort> flowPort) {
        this.bindings = bindings;
        this.executions = executions;
        this.tasks = tasks;
        this.templates = templates;
        this.flowPort = flowPort;
    }

    public record FlowRequest(String taskName, String deviceId, String channelId, int intervalSeconds, String graphJson) { }
    public record FlowAccepted(String taskId, String executionId, String releaseId, boolean created) { }

    public static String flowKey(String rawKey) {
        if (!IdempotencyKeyValidator.validateRequired(rawKey).matches("[A-Za-z0-9_-]{16,96}")) {
            throw new IllegalArgumentException("Invalid flow request id");
        }
        return "flow-" + CanonicalJsonHasher.sha256(rawKey);
    }

    @Transactional
    public FlowAccepted createFlow(long actorId, String idempotencyKey, FlowRequest request) {
        if (actorId != 1) throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
        if (request == null || request.taskName() == null || request.taskName().isBlank()
            || request.taskName().codePointCount(0, request.taskName().length()) > 64
            || !request.taskName().equals(request.taskName().strip())
            || request.taskName().codePoints().anyMatch(Character::isISOControl)
            || request.intervalSeconds() < 5 || request.intervalSeconds() > 3600) {
            throw new IllegalArgumentException("Invalid flow task");
        }
        new VisionNodeExecutionContext.Source(request.deviceId(), request.channelId());
        String key = flowKey(idempotencyKey);
        var plan = new PluginFlowCompiler().compile(request.graphJson());
        var port = flowPort.orElseThrow(() -> new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED));
        port.requireAvailable(actorId, request.deviceId(), request.channelId(), request.intervalSeconds(), plan);
        String owner = Long.toString(actorId);
        // The task engine compares the entire snapshot, including the immutable release reference, on replay.
        String identity = CanonicalJsonHasher.sha256(FLOW_BUSINESS_KEY + ":" + owner + ":" + key).substring(0, 48);
        var checked = bindings.publishFlow(port, owner, "vflow_" + identity, "vrel_" + identity, request, plan);
        var binding = checked.binding();
        var payload = payload(checked, 0);
        payload.put("flowVersion", 1);
        var command = new TaskCreateCommand(VisionPipelineTaskHandler.TYPE, request.taskName(), null, "ONCE",
            null, null, null, payload, 1, FLOW_BUSINESS_KEY, "CAMERA", binding.channel(), "USER", owner,
            null, key, 3);
        var result = tasks.createResult(command);
        String taskId = result.getAcceptedTask().getTaskId();
        var first = result.getAcceptedFirstExecution();
        if (first == null || taskId == null || !taskId.equals(first.getTaskId()) || first.getExecutionId() == null
            || !FLOW_BUSINESS_KEY.equals(result.getAcceptedTask().getBizKey())) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_STATE_CONFLICT);
        }
        if (result.isCreated()) executions.bind(taskId, binding, checked.deviceName(), checked.channelName());
        return new FlowAccepted(taskId, first.getExecutionId(), binding.release(), result.isCreated());
    }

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
        var payload = payload(checked, request.maxFrames());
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

    private static JSONObject payload(VisionPipelineBindings.Checked checked, int maxFrames) {
        var binding = checked.binding();
        return JSONObject.of("payloadVersion", 1, "runtimeMode", "CONTINUOUS",
            "orchestration", JSONObject.of("releaseId", binding.release(), "graphSha256", binding.graphSha(),
                "planSha256", binding.planSha()),
            "source", JSONObject.of("deviceId", binding.device(), "channelId", binding.channel(), "sourceMode", binding.mode()),
            "sampling", JSONObject.of("intervalSeconds", binding.intervalSeconds(), "frameTtlSeconds", binding.frameTtlSeconds(),
                "maxFrames", maxFrames), "plugin", checked.plugin());
    }
}
