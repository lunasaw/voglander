package io.github.lunasaw.voglander.service.vision.flow;

import com.alibaba.fastjson2.JSONObject;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Release;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Binding;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler.Definition;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler.Problem;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowValidationException;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;
import io.github.lunasaw.voglander.service.vision.runtime.PluginFlowPort;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations;
import io.github.lunasaw.voglander.service.vision.runtime.VisionRuntimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;

/** Inbound validation and the worker's private, fenced persistence port. */
@Service
@RequiredArgsConstructor
public class PluginFlowAccess implements PluginFlowPort {
    static final String INSTANCE = PluginFlowCompiler.PYTHON_INSTANCE;
    private final VisionPluginFlowManager records;
    private final PluginFlowEnvironment environment;
    private final List<VisionNodeExecutor> executors;
    private final VisionPluginOperations operations;

    public record Entry(Definition definition, String pluginId, String version, String instanceId, String reason) {}
    public record Catalog(String reason, List<Entry> plugins, List<VisionPluginFlowManager.Camera> channels) {}

    public void admin(long actor) {
        if (!records.enabled(actor)) throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
    }

    static ServiceException missing() { return new ServiceException(ServiceExceptionEnum.TASK_NOT_FOUND); }
    static ServiceException conflict() { return new ServiceException(ServiceExceptionEnum.TASK_STATE_CONFLICT); }
    static ServiceException unavailable() { return new ServiceException(ServiceExceptionEnum.TASK_TYPE_UNREGISTERED); }

    public boolean running() { return environment.runtime(); }
    static final String MANAGEMENT_OFF = "请在「业务设置」中开启「Python 插件管理」";
    String disabledReason(boolean installed) {
        if (!running()) return "视觉任务运行服务未启用";
        if (!environment.python()) return "Python 运行服务未启用";
        return installed ? managementReason() : "当前节点未安装可运行的可信版本";
    }

    private String managementReason() {
        return switch (environment.management()) {
            case ENABLED -> null;
            case DISABLED -> MANAGEMENT_OFF;
            case UNAVAILABLE -> "插件管理设置暂不可读";
        };
    }

    boolean controllable() { return disabledReason(true) == null; }

    void requireControl() {
        if (!running() || !environment.python()) throw unavailable();
        switch (environment.management()) {
            case DISABLED -> throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
            case UNAVAILABLE -> throw unavailable();
            case ENABLED -> { }
        }
    }

    Optional<TrustedPlugin> trusted() {
        return operations.trusted(INSTANCE).filter(plugin -> INSTANCE.equals(plugin.pin().pluginInstanceId())
            && NodeKind.YOLO_PERSON.defaultPluginId().equals(plugin.pin().pluginId()) && "1.0.0".equals(plugin.pin().version()));
    }

    public Catalog catalog(long actor) {
        admin(actor);
        var definitions = new PluginFlowCompiler().definitions();
        var entries = new ArrayList<Entry>();
        String disabled = running() ? null : "视觉任务运行服务未启用";
        String creationReason = disabled;
        for (var def : definitions) {
            var instance = "yolo.person".equals(def.kind()) ? INSTANCE : def.pluginId();
            String reason = disabled == null ? reason(def.kind()) : disabled;
            entries.add(new Entry(def, def.pluginId(), def.version(), instance, reason));
            // Only compiler definitions determine whether the common capture chain is installed.
            if (disabled == null && reason != null && (NodeKind.ZLM_GET_SNAP.wireName().equals(def.kind())
                || NodeKind.IMAGE_ASSET_STORE.wireName().equals(def.kind()))) {
                creationReason = "缺少抓图或图像入库执行器";
            }
        }
        var python = definitions.stream().filter(d -> "yolo.person".equals(d.kind())).findFirst().orElseThrow();
        for (var version : environment.registered()) {
            if (entries.stream().anyMatch(d -> d.pluginId().equals(version.pluginId()) && d.version().equals(version.version()))) {
                continue;
            }
            // This marker is deliberately unbindable. No worker is invented for a registry-only artifact.
            String reason = disabled != null ? disabled : !environment.python() ? "Python 运行服务未启用"
                : "版本已登记，当前节点未安装受信任运行实例";
            var def = python.pluginId().equals(version.pluginId()) ? python
                : new Definition("registry." + version.pluginId(), version.pluginId(), version.version(),
                    null, null, false, List.of());
            entries.add(new Entry(def, version.pluginId(), version.version(), "uninstalled", reason));
        }
        return new Catalog(creationReason, List.copyOf(entries), creationReason == null ? records.channels() : List.of());
    }

    private String reason(String kind) {
        if ("yolo.person".equals(kind)) {
            if (!environment.python()) return "Python 运行服务未启用";
            var trusted = trusted();
            if (trusted.isEmpty()) return "当前节点未安装可运行的可信版本";
            String reason = managementReason();
            if (reason != null) return reason;
            var worker = operations.worker(trusted.get());
            if (worker.stoppedByUser()) return "已手动停止，请先启动实例";
            if ("UNAVAILABLE".equals(worker.state())) return "实例不可用";
        }
        return executors.stream().anyMatch(e -> kind.equals(e.kind())) ? null : "当前节点未安装对应执行器";
    }

    @Override public void requireAvailable(long actor, String device, String channel, int interval, CompiledExecutionPlan plan) {
        admin(actor);
        if (!running()) throw unavailable();
        if (interval < 5 || interval > 3600) throw new ServiceException(ServiceExceptionEnum.PARAM_ERROR);
        if (!records.online(device, channel)) {
            throw new PluginFlowValidationException(new Problem("CHANNEL_UNAVAILABLE", null, null, "channelId"));
        }
        for (var node : plan.nodes()) {
            if (reason(node.kind().wireName()) != null) {
                throw new PluginFlowValidationException(new Problem("PLUGIN_UNAVAILABLE", node.id(), null, "instanceId"));
            }
        }
    }

    @Override public Release publish(String owner, String root, String releaseId, String name, CompiledExecutionPlan plan) {
        return records.publish(new Release(owner, root, releaseId, 1, plan.normalizedGraphJson(), plan.graphSha256(),
            plan.planJson(), plan.planSha256()), name);
    }

    @Override public Release published(String owner, String releaseId) { return records.published(owner, releaseId); }

    @Override public void verifyBinding(String taskId, Binding binding) {
        var task = records.task(taskId);
        if (task == null || !task.designer() || !task.binding().equals(binding)
            || !records.online(binding.device(), binding.channel())) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
        }
    }

    @Override public void saveResult(Claim claim, String frame, String node, Map<String,Object> summary) {
        var at = Instant.parse((String) summary.get("observedAt"));
        var safe = JSONObject.of("frameId", frame, "observedAt", at.toString());
        for (var key : List.of("stored", "hasPerson", "belowThreshold")) {
            if (summary.get(key) instanceof Boolean value) safe.put(key, value);
        }
        if ("brightness".equals(summary.get("metric")) || "contrast".equals(summary.get("metric"))) {
            safe.put("metric", summary.get("metric"));
            for (var key : List.of("value", "threshold")) {
                if (summary.get(key) instanceof Number number && Double.isFinite(number.doubleValue())) safe.put(key, number);
            }
        }
        try {
            records.saveResult(claim, frame, node, CanonicalJsonHasher.canonicalize(safe.toJSONString()),
                at.atZone(ZoneOffset.UTC).toLocalDateTime());
        } catch (VisionPipelineExecutionManager.AccessRevoked blocked) {
            throw new VisionRuntimeException(VisionStableErrorCode.VISION_TASK_BLOCKED);
        }
    }

    @Override public void finishFrame(String taskId, String executionId, int attempt, String frameId, String errorCode) {
        operations.finishFrame(taskId, executionId, attempt, frameId, errorCode);
    }
}
