package io.github.lunasaw.voglander.service.vision.flow;

import static io.github.lunasaw.voglander.service.vision.flow.PluginFlowAccess.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.task.BizTaskCommandDTO;
import io.github.lunasaw.voglander.manager.manager.BizTaskManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager.Execution;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager.Task;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowValidationException;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService.FlowAccepted;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPipelineTaskService.FlowRequest;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations;
import lombok.RequiredArgsConstructor;

/** The accepted binding, never the currently selected template, defines history and reverse references. */
@Service
@RequiredArgsConstructor
public class PluginFlowTasks {
    private final PluginFlowAccess access;
    private final VisionPluginFlowManager records;
    private final BizTaskManager business;
    private final Optional<VisionPipelineTaskService> pipelines;
    private final VisionPluginOperations operations;
    private final TransactionOperations transactions;
    private final PluginFlowCompiler compiler = new PluginFlowCompiler();

    public record Check(List<PluginFlowCompiler.Problem> issues, List<String> order) {}
    public record Reference(String pluginId, String version, String instanceId) {}
    public record Item(Task task, List<Reference> plugins, List<String> actions) {}
    public record Page(List<Item> items, long total) {}
    public record Detail(Item item, CompiledExecutionPlan plan, List<Execution> executions, Execution selected, VisionPluginOperations.History history,
                         boolean retryAllowed) {}
    public record Query(int pageNum, int pageSize, String keyword, String pluginId, String version) {}
    public enum Action { PAUSE, RESUME, STOP }

    public Check validate(long actor, FlowRequest request) {
        access.admin(actor);
        try {
            var plan = compiler.compile(request.graphJson());
            access.requireAvailable(actor, request.deviceId(), request.channelId(), request.intervalSeconds(), plan);
            return new Check(List.of(), plan.nodes().stream().map(n -> n.id()).toList());
        } catch (PluginFlowValidationException failure) {
            if (failure.problems().stream().anyMatch(p -> "INVALID_GRAPH".equals(p.code()))) throw invalid();
            return new Check(failure.problems(), List.of());
        }
    }

    private static ServiceException invalid() { return new ServiceException(ServiceExceptionEnum.PARAM_ERROR); }

    public FlowAccepted create(long actor, String requestId, FlowRequest request) {
        access.admin(actor);
        String key = VisionPipelineTaskService.flowKey(requestId);
        var accepted = replay(actor, key, request);
        if (accepted != null) return accepted;
        var runtime = pipelines.orElseThrow(PluginFlowAccess::unavailable);
        try {
            return transactions.execute(status -> {
                records.reserveCreation();
                access.admin(actor);
                var winner = replay(actor, key, request);
                if (winner != null) return winner;
                return runtime.createFlow(actor, requestId, request);
            });
        } catch (DuplicateKeyException | VisionOrchestrationManager.RevisionConflict race) {
            // Only a matching committed winner can turn a rolled-back write into a successful replay.
            access.admin(actor);
            var winner = replay(actor, key, request);
            if (winner == null) throw race;
            return winner;
        }
    }

    private FlowAccepted replay(long actor, String key, FlowRequest request) {
        var result = business.findCreateResultByIdempotency("USER", Long.toString(actor), "VISION_PIPELINE", key);
        if (result == null) return null;
        var accepted = result.getAcceptedTask();
        var first = result.getAcceptedFirstExecution();
        if (!TaskConstant.VISION_PLUGIN_FLOW_KEY.equals(accepted.getBizKey())
            || !Long.toString(actor).equals(accepted.getOwnerId()) || !key.equals(accepted.getIdempotencyKey())) throw conflict();
        var task = require(accepted.getTaskId());
        var b = task.binding();
        if (!task.designer() || !task.name().equals(request.taskName()) || !b.device().equals(request.deviceId())
            || !b.channel().equals(request.channelId()) || b.intervalSeconds() != request.intervalSeconds()) throw conflict();
        try {
            var requested = compiler.compile(request.graphJson());
            if (!requested.normalizedGraphJson().equals(task.graph()) || !requested.graphSha256().equals(b.graphSha())
                || !requested.planSha256().equals(b.planSha()) || !requested.planJson().equals(task.plan())) throw conflict();
        } catch (PluginFlowValidationException invalid) {
            throw conflict();
        }
        if (first == null || first.getExecutionId() == null || !task.taskId().equals(first.getTaskId())) throw unavailable();
        return new FlowAccepted(task.taskId(), first.getExecutionId(), b.release(), false);
    }

    @Transactional(readOnly = true)
    public Page list(long actor, Query query) {
        access.admin(actor);
        var items = new ArrayList<Item>();
        long skip = (query.pageNum() - 1L) * query.pageSize();
        String keyword = query.keyword() == null ? "" : query.keyword().toLowerCase(Locale.ROOT);
        long count = 0;
        String cursor = null;
        while (true) {
            var rows = records.batch(cursor, false);
            for (var task : rows) {
                if (!task.name().toLowerCase(Locale.ROOT).contains(keyword)
                    && !task.taskId().toLowerCase(Locale.ROOT).contains(keyword)) continue;
                if (query.pluginId() == null && (count < skip || items.size() >= query.pageSize())) {
                    count++;
                    continue;
                }
                var plugins = references(task);
                if (query.pluginId() != null && plugins.stream().noneMatch(n ->
                    query.pluginId().equals(n.pluginId()) && (query.version() == null
                        || query.version().equals(n.version())))) continue;
                if (count++ >= skip && items.size() < query.pageSize()) items.add(new Item(task, plugins, actions(task)));
            }
            if (rows.size() < 100) break;
            cursor = rows.get(rows.size() - 1).taskId();
        }
        return new Page(List.copyOf(items), count);
    }

    public Detail detail(long actor, String taskId, String executionId) {
        access.admin(actor);
        var task = require(taskId);
        var plan = plan(task);
        var executions = records.executions(taskId);
        var selected = executionId == null ? executions.stream().findFirst().orElse(null)
            : executions.stream().filter(e -> executionId.equals(e.id())).findFirst().orElseThrow(PluginFlowAccess::missing);
        var history = operations.history(taskId, selected == null ? "" : selected.id());
        boolean retry = task.designer() && "RUNNING".equals(task.state()) && selected != null
            && "RUNNING".equals(selected.state()) && task.fence() == selected.attempt()
            && history.calls().stream().anyMatch(c -> c.retryable() && c.attempt() == selected.attempt())
            && access.controllable()
            && access.trusted().filter(pin -> matches(task, pin)).isPresent()
            && records.live(taskId, selected.id(), selected.attempt());
        access.admin(actor);
        return new Detail(new Item(task, references(task), actions(task)), plan, executions, selected, history, retry);
    }

    @Transactional(rollbackFor = Exception.class)
    public void control(long actor, String taskId, Action action, int expectedVersion) {
        access.admin(actor);
        var task = require(taskId);
        if (!task.designer()) throw new ServiceException(ServiceExceptionEnum.TASK_PERMISSION_DENIED);
        if (!access.running()) throw unavailable();
        if (task.version() != expectedVersion || !actions(task).contains(action.name())) throw conflict();
        var command = new BizTaskCommandDTO();
        command.setTaskId(taskId);
        command.setActorId(Long.toString(actor));
        command.setActorType("USER");
        command.setExpectedVersion(expectedVersion);
        command.setCommand(action.name());
        switch (action) {
            case PAUSE -> business.pause(command);
            case STOP -> business.cancel(command);
            case RESUME -> {
                var b = task.binding();
                var plan = plan(task);
                access.requireAvailable(actor, b.device(), b.channel(), b.intervalSeconds(), plan);
                if (usesPython(plan) && access.trusted().filter(pin -> matches(task, pin)).isEmpty()) throw conflict();
                business.resume(command);
            }
        }
    }

    // Read only the exact compiled references for a page or impact scan. Never load a diagram per row.
    static List<Reference> references(Task task) {
        if (!task.binding().planSha().equals(CanonicalJsonHasher.sha256(task.plan()))) throw unavailable();
        var nodes = JSON.parseObject(task.plan()).getJSONArray("nodes");
        var result = new ArrayList<Reference>();
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.getJSONObject(i);
            String id = node.getString("pluginId");
            String instance = task.designer() ? node.getString("instanceId")
                : "yolo.person".equals(node.getString("kind")) ? INSTANCE : id;
            result.add(new Reference(id, node.getString("version"), instance));
        }
        return List.copyOf(result);
    }

    private List<String> actions(Task task) {
        if (!task.designer() || !access.running()) return List.of();
        if (queued(task)) return List.of("STOP");
        return switch (task.state()) {
            case "RUNNING" -> List.of("PAUSE", "STOP");
            case "PAUSED" -> List.of("RESUME", "STOP");
            default -> List.of();
        };
    }

    public static boolean queued(Task task) {
        return "SCHEDULED".equals(task.state()) || "RUNNING".equals(task.state()) && task.fence() == 0 && task.frames() == 0;
    }

    private Task require(String id) {
        var task = records.task(id);
        if (task == null || !id.equals(task.taskId())) throw missing();
        return task;
    }

    static CompiledExecutionPlan plan(Task task) {
        var plan = task.designer() ? new PluginFlowCompiler().compile(task.graph())
            : new OrchestrationCompiler().compile(task.graph());
        if (!plan.graphSha256().equals(task.binding().graphSha()) || !plan.planSha256().equals(task.binding().planSha())
            || !plan.planJson().equals(task.plan())) throw unavailable();
        return plan;
    }

    static boolean usesPython(CompiledExecutionPlan plan) {
        return plan.nodes().stream().anyMatch(n -> n.kind() == NodeKind.YOLO_PERSON);
    }

    static boolean matches(Task task, TrustedPlugin binding) {
        JSONObject pin = JSON.parseObject(task.payload()).getJSONObject("plugin");
        var target = binding.pin();
        return pin != null && target.pluginId().equals(pin.get("pluginId")) && target.version().equals(pin.get("version"))
            && target.pluginInstanceId().equals(pin.get("instanceId")) && target.profile().equals(pin.get("profile"))
            && target.bundleSha256().equals(pin.get("bundleSha256")) && target.modelAssetId().equals(pin.get("modelAssetId"))
            && target.modelAssetSha256().equals(pin.get("modelAssetSha256"))
            && binding.manifestSha256().equals(pin.get("manifestSha256"));
    }
}
