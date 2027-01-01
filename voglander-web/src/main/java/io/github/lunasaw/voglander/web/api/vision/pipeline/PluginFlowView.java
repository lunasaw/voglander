package io.github.lunasaw.voglander.web.api.vision.pipeline;

import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowAccess;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowInstances;
import io.github.lunasaw.voglander.service.vision.flow.PluginFlowTasks;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationGraph;
import io.github.lunasaw.voglander.service.vision.orchestration.PluginFlowCompiler;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Explicit projections only. Neither task snapshots nor runtime records are MVC response types. */
public final class PluginFlowView {
    private PluginFlowView() {}

    public record Channel(String deviceId, String channelId, String deviceName, String channelName) {}
    public record Parameter(String key, String label, Number min, Number max, Number defaultValue, Number step) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Plugin(String kind, String pluginId, String version, String instanceId, String name,
                         String category, String runtime, String input, String output, boolean terminal,
                         boolean available, String reason, List<Parameter> parameters) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Catalog(boolean creationEnabled, String reason, List<Plugin> plugins, List<Channel> channels) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Issue(String code, String message, String nodeId) {}
    public record Check(boolean valid, List<Issue> issues, List<String> order) {}
    public record Accepted(String taskId, String releaseId, String executionId) {}
    public record Controlled(String taskId) {}
    public record Ref(String pluginId, String version, String instanceId) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Task(String taskId, String taskName, String source, String releaseId, String deviceId, String channelId,
                       String deviceName, String channelName, int intervalSeconds, String state, String health,
                       long frameCount, Long lastFrameAt, List<Ref> plugins, int version, List<String> actions) {}
    public record Page(List<Task> items, long total) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Config(Number confidenceMin, Number threshold) {}
    public record Node(String id, String kind, String pluginId, String version, String instanceId, int x, int y, Config config) {}
    public record Edge(String from, String fromPort, String to, String toPort) {}
    public record Graph(List<Node> nodes, List<Edge> edges) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Execution(String executionId, int attempt, String state, Long startedAt, Long finishedAt, String errorCode) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Invocation(String invocationId, String executionId, int attempt, String frameId, String nodeId,
                             String pluginId, String version, String instanceId, String source, String state,
                             long startedAt, Long durationMs, String summary, String metric, Double value,
                             Double threshold, Boolean belowThreshold, String errorCode, String retryOf, boolean retryable) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Detail(Task task, Graph graph, List<Execution> executions, String selectedExecutionId,
                         List<Invocation> records, int recordLimit, boolean truncated, long windowStartedAt) {}
    public record Affected(String taskId, String taskName, String state, String deviceName, String channelName) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Operation(String operationId, String action, String state, long startedAt, long durationMs,
                            String retryOf, String errorCode, boolean retryable) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Instance(String pluginId, String version, String instanceId, String state, String revision,
                           List<String> actions, String reason, List<Affected> affected, long affectedTotal,
                           List<Operation> operations) {}
    public record Result(String instanceId, Operation operation) {}

    static Catalog catalog(PluginFlowAccess.Catalog catalog) {
        return new Catalog(catalog.reason() == null, catalog.reason(),
            catalog.plugins().stream().map(PluginFlowView::plugin).toList(),
            catalog.channels().stream().map(c -> new Channel(c.deviceId(), c.channelId(),
                Objects.toString(c.deviceName(), ""), Objects.toString(c.channelName(), ""))).toList());
    }

    private static Plugin plugin(PluginFlowAccess.Entry entry) {
        var d = entry.definition();
        String name = switch (d.kind()) {
            case "zlm.getSnap" -> "视频抓图";
            case "image.asset.store" -> "图像入库";
            case "image.brightness" -> "画面亮度";
            case "image.contrast" -> "画面对比度";
            case "metric.threshold" -> "指标阈值";
            case "metric.reporter" -> "指标输出";
            case "yolo.person" -> "人员检测";
            case "person.confidence" -> "置信度过滤";
            case "event.reporter" -> "事件上报";
            // Registry IDs are ASCII and can be 96 characters. Keep the full lookup key in pluginId.
            default -> entry.pluginId().length() <= 80 ? entry.pluginId() : entry.pluginId().substring(0, 79) + "…";
        };
        String category = switch (d.kind()) {
            case "zlm.getSnap" -> "SOURCE";
            case "image.asset.store" -> "STORAGE";
            case "metric.threshold", "person.confidence" -> "FILTER";
            case "event.reporter", "metric.reporter" -> "OUTPUT";
            default -> "ANALYSIS";
        };
        var parameters = d.parameters().stream().map(p -> new Parameter(p.name(),
            "threshold".equals(p.name()) ? "低值阈值" : "最低置信度", p.min(), p.max(), p.defaultValue(),
            "threshold".equals(p.name()) ? 1 : 0.01)).toList();
        return new Plugin(d.kind(), entry.pluginId(), entry.version(), entry.instanceId(), name, category,
            entry.pluginId().equals(entry.instanceId()) ? "BUILTIN" : "PYTHON", d.inputPort(), d.outputPort(),
            d.terminal(), entry.reason() == null, entry.reason(), parameters);
    }

    static Check check(PluginFlowTasks.Check check) {
        return new Check(check.issues().isEmpty(), check.issues().stream().map(p -> new Issue(p.code(),
            switch (p.code()) {
                case "PORT_MISMATCH" -> "输入输出端口类型不兼容";
                case "PLUGIN_UNAVAILABLE" -> "插件版本或实例已不可用，请重新选择";
                case "CHANNEL_UNAVAILABLE" -> "设备通道已离线，请重新选择";
                case "DISCONNECTED" -> "节点未连接到完整的执行路径";
                case "INVALID_CONFIG" -> "threshold".equals(p.field()) ? "低值阈值必须在 0 到 255 之间" : "请检查插件参数";
                case "CYCLE" -> "连线不能形成环路";
                case "DUPLICATE_NODE" -> "节点和插件不能重复";
                case "BRANCH" -> "请保留一条连续的执行路径";
                default -> "请检查节点和终点配置";
            }, p.nodeId())).toList(), check.order());
    }

    private static Ref ref(OrchestrationGraph.Node node) {
        return new Ref(node.plugin().id(), node.plugin().version(),
            node.kind() == NodeKind.YOLO_PERSON ? PluginFlowCompiler.PYTHON_INSTANCE : node.plugin().id());
    }

    private static Long millis(LocalDateTime time) {
        return time == null ? null : time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    static Task task(PluginFlowTasks.Item item) {
        var t = item.task();
        var b = t.binding();
        boolean queued = PluginFlowTasks.queued(t);
        return new Task(t.taskId(), t.name(), t.designer() ? "DESIGNER" : "PERSON_TEMPLATE", b.release(),
            b.device(), b.channel(), Objects.toString(t.deviceName(), ""), Objects.toString(t.channelName(), ""),
            b.intervalSeconds(), queued ? "SCHEDULED" : t.state(), queued ? "PENDING" : t.health(), t.frames(),
            millis(t.lastFrameAt()), item.plugins().stream().map(p -> new Ref(p.pluginId(), p.version(), p.instanceId())).toList(), t.version(), item.actions());
    }

    private static Graph graph(PluginFlowTasks.Detail item) {
        var nodes = new ArrayList<Node>();
        var design = JSON.parseObject(item.plan().normalizedGraphJson()).getJSONArray("nodes");
        for (var n : item.plan().nodes()) {
            var ref = ref(n);
            var raw = design.getJSONObject(nodes.size());
            var config = JSON.parseObject(n.configJson());
            int x = item.item().task().designer() ? raw.getIntValue("x") : 40 + nodes.size() * 248;
            int y = item.item().task().designer() ? raw.getIntValue("y") : 96;
            nodes.add(new Node(n.id(), n.kind().wireName(), ref.pluginId(), ref.version(), ref.instanceId(), x, y,
                new Config(config.getBigDecimal("confidenceMin"), config.getBigDecimal("threshold"))));
        }
        return new Graph(nodes, item.plan().edges().stream().map(e ->
            new Edge(e.from(), e.fromPort(), e.to(), e.toPort())).toList());
    }

    static Detail detail(PluginFlowTasks.Detail detail) {
        var executions = detail.executions().stream().map(e -> new Execution(e.id(), e.attempt(), e.state(),
            millis(e.started()), millis(e.finished()), e.errorCode())).toList();
        var selected = detail.selected();
        var history = detail.history();
        var graph = graph(detail);
        var rows = new ArrayList<Invocation>();
        if (selected != null) {
            for (var c : history.calls()) {
                if (!detail.item().task().taskId().equals(c.taskId()) || !selected.id().equals(c.executionId())
                    || c.attempt() > selected.attempt() || graph.nodes().stream().noneMatch(n -> n.id().equals(c.nodeId())
                        && n.pluginId().equals(c.pluginId()) && n.version().equals(c.version()) && n.instanceId().equals(c.instanceId()))) {
                    continue;
                }
                rows.add(new Invocation(c.runId(), c.executionId(), c.attempt(), c.frameId(), c.nodeId(), c.pluginId(),
                    c.version(), c.instanceId(), c.origin(), c.state(), c.startedAt().toEpochMilli(), c.durationMs(),
                    c.summary(), c.metric(), c.value(), c.threshold(), c.belowThreshold(), c.errorCode(), c.retryOf(),
                    detail.retryAllowed() && c.attempt() == selected.attempt() && c.retryable()));
            }
        }
        return new Detail(task(detail.item()), graph, executions, selected == null ? null : selected.id(), rows,
            history.limit(), history.truncated(), history.windowStart().toEpochMilli());
    }

    static Operation operation(VisionPluginOperations.Operation o, boolean enabled) {
        return new Operation(o.operationId(), o.action().name(), o.state(), o.startedAt().toEpochMilli(), o.durationMs(),
            o.retryOf(), o.errorCode(), enabled && o.retryable());
    }

    static Instance instance(PluginFlowInstances.Instance value) {
        var worker = value.worker();
        boolean enabled = value.disabled() == null && worker != null;
        return new Instance(value.pluginId(), value.version(), value.instanceId(), worker == null ? "UNAVAILABLE" : worker.state(),
            value.revision(), enabled ? worker.actions().stream().map(Enum::name).toList() : List.of(),
            enabled ? worker.reason() : value.disabled(), value.affected().stream().map(t -> new Affected(t.taskId(),
                t.taskName(), t.state(), Objects.toString(t.deviceName(), ""), Objects.toString(t.channelName(), ""))).toList(),
            value.total(), worker == null ? List.of() : worker.operations().stream().map(o -> operation(o, enabled)).toList());
    }
}
