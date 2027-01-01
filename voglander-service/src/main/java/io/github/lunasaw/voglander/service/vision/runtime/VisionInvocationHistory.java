package io.github.lunasaw.voglander.service.vision.runtime;

import static io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations.*;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.Predicate;

import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationGraph.Node;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPluginExecutor;

/** Local observations only. Neither plugin input/output maps nor host callbacks are retained. */
final class VisionInvocationHistory {
    private static final int EXECUTIONS = 128;
    private static final int CALLS = 200;
    private static final String INSTANCE = "yolo-person-default";
    private final Clock clock;
    private final Instant since;
    private final VisionPythonPluginExecutor python;
    private final ImageAssetManager assets;
    private final LinkedHashMap<Key, Window> windows = new LinkedHashMap<>();
    private final LinkedHashSet<Key> evicted = new LinkedHashSet<>();

    private record Key(String taskId, String executionId) { }
    private static final class Window {
        final ArrayDeque<Entry> rows = new ArrayDeque<>();
        boolean truncated;
    }

    /** A short-lived reference to the same authorized asset. Never store a grant, token, image or arbitrary config. */
    record Retry(RetryTarget target, TrustedPlugin binding, String asset, String checksum, Instant expires,
                 Instant observedAt, int ttlSeconds, double confidence) {
        @Override public String toString() { return "Retry[" + target.taskId() + "]"; }
    }

    record Observed(String id, VisionNodeResult result) { }

    VisionInvocationHistory(Clock clock, VisionPythonPluginExecutor python, ImageAssetManager assets) {
        this.clock = clock;
        this.since = clock.instant();
        this.python = python;
        this.assets = assets;
    }

    Observed observe(VisionNodeExecutionContext context, Node node, VisionNodeInput input, String parent,
                     Supplier<VisionNodeResult> invoke) {
        Entry row = begin(context, node, parent == null ? "INITIAL" : "AUTO", parent);
        try {
            var result = invoke.get();
            Retry retry = null;
            if (parent != null && row.python() && transientFailure(result.errorCode())) {
                retry = capture(context, row.node, input);
            }
            complete(row, result, retry);
            return new Observed(row.id, result);
        } catch (RuntimeException failure) {
            failed(row, failure);
            throw failure;
        }
    }

    private static boolean transientFailure(VisionStableErrorCode error) {
        return error == VisionStableErrorCode.VISION_ASSET_READ_FAILED
            || error == VisionStableErrorCode.VISION_PYTHON_WORKER_TIMEOUT
            || error == VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE;
    }

    private synchronized Entry begin(VisionNodeExecutionContext context, Node node, String origin, String parent) {
        Key key = new Key(context.taskId(), context.executionId());
        Window window = windows.remove(key);
        if (window == null) {
            if (windows.size() == EXECUTIONS) {
                var oldest = windows.entrySet().stream().filter(item -> item.getValue().rows.stream()
                    .noneMatch(row -> row.ended == null)).findFirst();
                if (oldest.isEmpty()) return new Entry(context, node, origin, parent, clock.instant());
                var victim = oldest.get().getKey();
                windows.remove(victim);
                evicted.add(victim);
                if (evicted.size() > EXECUTIONS) evicted.remove(evicted.iterator().next());
            }
            window = new Window();
            window.truncated = evicted.remove(key);
        }
        windows.put(key, window);
        var entry = new Entry(context, node, origin, parent, clock.instant());
        if (entry.python() && !"MANUAL".equals(origin)) {
            // Only the latest failed invocation of this node can be a candidate.
            for (Entry row : window.rows) if (row.node.equals(entry.node)) row.retry = null;
        }
        if (window.rows.size() == CALLS) {
            window.truncated = true;
            var victim = window.rows.stream().filter(r -> r.ended != null).findFirst();
            if (victim.isEmpty()) return entry;
            window.rows.remove(victim.get());
        }
        window.rows.add(entry);
        return entry;
    }

    private synchronized void complete(Entry row, VisionNodeResult result, Retry retry) {
        row.end(clock.instant(), result.success() ? "SUCCEEDED" : "FAILED", code(result.errorCode()));
        row.summary = Summary.of(row.kind, result, row.origin);
        row.retry = retry;
    }

    private synchronized void failed(Entry row, RuntimeException failure) {
        row.end(clock.instant(), "FAILED", failure instanceof VisionRuntimeException runtime
            ? code(runtime.code()) : "VISION_RUNTIME_REVOKED");
    }

    synchronized void reused(VisionNodeExecutionContext context, Node node) {
        skip(context, node, "ASSET_REUSED", "复用已入库图像");
    }

    synchronized void blocked(VisionNodeExecutionContext context, List<Node> nodes) {
        var window = windows.get(new Key(context.taskId(), context.executionId()));
        if (window == null) return;
        var last = window.rows.peekLast();
        if (last == null || !last.matches(context.attempt(), context.frameId()) || !"FAILED".equals(last.state)) return;
        boolean downstream = false;
        for (var node : nodes) {
            if (downstream) skip(context, node, "UPSTREAM_FAILED", "上游失败，本次跳过");
            if (node.id().equals(last.node)) downstream = true;
        }
    }

    private void skip(VisionNodeExecutionContext context, Node node, String reason, String text) {
        var row = begin(context, node, "INITIAL", null);
        row.end(row.start, "SKIPPED", reason);
        row.summary = Summary.text(text);
    }

    synchronized void finishFrame(String taskId, String executionId, int attempt, String frameId, String error) {
        var window = windows.get(new Key(taskId, executionId));
        if (window == null) return;
        String safe = null;
        if (error != null) {
            try {
                safe = code(VisionStableErrorCode.valueOf(error));
            } catch (IllegalArgumentException unknown) {
                safe = "FRAME_FAILED";
            }
        }
        for (var row : window.rows) {
            if (!row.matches(attempt, frameId) || row.frameState != null) continue;
            row.frameState = error == null ? "SUCCEEDED" : "FAILED";
            row.frameError = safe;
            if (safe == null || !safe.equals(row.error)) row.retry = null;
        }
    }

    History list(String taskId, String executionId, Integer attempt) {
        var key = new Key(taskId, executionId);
        Retry candidate;
        synchronized (this) {
            var window = windows.get(key);
            if (window == null) return new History(List.of(), CALLS, evicted.contains(key), since);
            candidate = window.rows.stream().filter(this::eligible).map(r -> r.retry).findFirst().orElse(null);
        }
        boolean allowed = candidate != null && available(candidate);
        synchronized (this) {
            var window = windows.get(key);
            if (window == null) return new History(List.of(), CALLS, true, since);
            var calls = window.rows.stream().filter(row -> attempt == null || row.attempt == attempt)
                .map(row -> row.view(allowed && row.retry == candidate && eligible(row))).toList();
            return new History(calls, CALLS, window.truncated, since);
        }
    }

    private boolean eligible(Entry row) {
        if (row.retry == null) return false;
        if (!row.retry.expires().isAfter(clock.instant())) row.retry = null;
        return row.retry != null && "FAILED".equals(row.frameState);
    }

    boolean canRetry(TrustedPlugin binding, Predicate<RetryTarget> authorized) {
        List<Retry> candidates;
        synchronized (this) {
            candidates = windows.values().stream().flatMap(w -> w.rows.stream())
                .filter(row -> eligible(row) && binding.equals(row.retry.binding())).map(row -> row.retry).toList();
        }
        // Never perform a worker or storage check while holding the journal monitor.
        return candidates.stream().anyMatch(input -> available(input) && authorized.test(input.target()));
    }

    private Entry find(String id) {
        return windows.values().stream().flatMap(w -> w.rows.stream()).filter(row -> row.id.equals(id))
            .findFirst().orElseThrow(VisionInvocationHistory::expired);
    }

    Retry requireRetry(String id, TrustedPlugin binding) {
        Retry input;
        synchronized (this) {
            Entry row = find(id);
            if (!eligible(row) || !row.retry.binding().equals(binding)) throw expired();
            input = row.retry;
        }
        if (!available(input)) throw expired();
        return input;
    }

    private static Rejected expired() {
        return new Rejected(409, "该次检测已恢复、过期或不可重试");
    }

    private Retry capture(VisionNodeExecutionContext context, String node, VisionNodeInput input) {
        if (python == null || assets == null || context.fencingToken() != context.attempt()
            || !(input.values().get("grant") instanceof ImageAccessGrant grant)
            || !grant.isValid(clock) || grant.fencingToken() != context.fencingToken()
            || !grant.imageAssetRef().equals(input.values().get("imageAssetRef"))
            || !(input.config().getOrDefault("confidenceMin", 0.65) instanceof Number confidence)
            || !Double.isFinite(confidence.doubleValue()) || confidence.doubleValue() < 0 || confidence.doubleValue() > 1) {
            return null;
        }
        try {
            var binding = python.trusted(INSTANCE).orElse(null);
            if (binding == null || python.worker().snapshot(binding).stopped()) return null;
            var target = new RetryTarget(context.taskId(), context.executionId(), context.attempt(), context.frameId(),
                node, context.orchestration().releaseId(), context.orchestration().graphSha256(),
                context.source().deviceId(), context.source().channelId());
            String checksum = checksum(target, grant.imageAssetRef());
            if (checksum == null) return null;
            return new Retry(target, binding, grant.imageAssetRef(), checksum, grant.expiresAt(), context.observedAt(),
                context.frameTtlSeconds(), confidence.doubleValue());
        } catch (RuntimeException unavailable) {
            // An optional retry must never override the actual failed node or make it retryable by default.
            return null;
        }
    }

    private boolean available(Retry input) {
        try {
            return input.expires().isAfter(clock.instant()) && python.trusted(INSTANCE).filter(input.binding()::equals).isPresent()
                && !python.worker().snapshot(input.binding()).stopped()
                && input.checksum().equals(checksum(input.target(), input.asset()));
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private String checksum(RetryTarget target, String id) {
        var asset = assets.getByAssetId(id);
        if (asset == null || !id.equals(asset.getAssetId()) || !"VISION_PIPELINE".equals(asset.getOwnerType())
            || !target.taskId().equals(asset.getOwnerId()) || !"AVAILABLE".equals(asset.getStatus())
            || asset.getExpiresAt() == null || !asset.getExpiresAt().atZone(ZoneId.systemDefault()).toInstant().isAfter(clock.instant())
            || asset.getChecksum() == null || !asset.getChecksum().matches("[a-fA-F0-9]{64}")) return null;
        var source = assets.getSourceByAssetId(id);
        if (source == null || !id.equals(source.getAssetId()) || !"VISION_FRAME".equals(source.getSourceType())
            || !target.taskId().equals(source.getSourceTaskId()) || !target.frameId().equals(source.getSourceEntityId())) return null;
        var data = source.getSourceMetadata();
        if (data == null || !target.executionId().equals(data.get("executionId"))
            || !target.deviceId().equals(data.get("deviceId")) || !target.channelId().equals(data.get("channelId"))
            || target.attempt() != data.getLongValue("fencingToken")) return null;
        return asset.getChecksum();
    }

    /** Refusal after a side effect must be propagated only after the command has been journaled. */
    record Recomputed(Call call, String error, RuntimeException refusal) { }

    Recomputed recompute(String id, Retry input, Runnable verify) {
        var target = input.target();
        var context = new VisionNodeExecutionContext(target.taskId(), target.executionId(), target.attempt(),
            target.frameId(), input.observedAt(), new VisionNodeExecutionContext.Source(target.deviceId(), target.channelId()),
            new VisionNodeExecutionContext.Orchestration(target.releaseId(), target.graphSha256()), target.attempt(),
            java.util.Set.of(), input.ttlSeconds());
        var grant = new ImageAccessGrant(input.asset(), "grant_" + UUID.randomUUID(), input.expires(), target.attempt());

        // The predictor lock already serializes contenders. Spend the original only at launch or actual dispatch.
        class Admission {
            Entry original;
            Entry manual;

            void accept() {
                if (!available(input)) throw expired();
                synchronized (VisionInvocationHistory.this) {
                    if (!grant.isValid(clock)) throw expired();
                    if (original == null) {
                        var row = find(id);
                        if (!eligible(row) || row.retry != input) throw expired();
                        row.retry = null;
                        original = row;
                    }
                }
            }

            void dispatch() {
                accept();
                var node = new Node(target.nodeId(), io.github.lunasaw.voglander.service.vision.orchestration.NodeKind.YOLO_PERSON,
                    null, null);
                synchronized (VisionInvocationHistory.this) {
                    manual = begin(context, node, "MANUAL", id);
                    manual.frameState = original.frameState;
                    manual.frameError = original.frameError;
                }
            }
        }
        var admission = new Admission();
        try {
            var result = python.recompute(context, input.binding(), grant, input.confidence(), verify,
                admission::accept, admission::dispatch);
            if (admission.original == null) throw expired();
            verify.run();
            if (!grant.isValid(clock)) result = VisionNodeResult.failure(VisionStableErrorCode.VISION_GRANT_EXPIRED, null);
            if (admission.manual != null) complete(admission.manual, result, null);
            return new Recomputed(admission.manual == null ? null : admission.manual.view(false), code(result.errorCode()), null);
        } catch (RuntimeException refusal) {
            if (admission.original == null) throw refusal;
            String error = VisionStableErrorCode.VISION_RUNTIME_REVOKED.name();
            if (admission.manual != null) {
                synchronized (this) {
                    admission.manual.end(clock.instant(), "FAILED", error);
                }
            }
            return new Recomputed(admission.manual == null ? null : admission.manual.view(false), error, refusal);
        }
    }

    private static String code(VisionStableErrorCode error) {
        if (error == null) return null;
        return switch (error) {
            case VISION_PYTHON_WORKER_UNAVAILABLE -> "WORKER_UNAVAILABLE";
            case VISION_PYTHON_WORKER_TIMEOUT -> "WORKER_TIMEOUT";
            case VISION_ASSET_READ_FAILED -> "ASSET_READ_FAILED";
            default -> error.name();
        };
    }

    private static final class Entry {
        final String id = "invoke-" + UUID.randomUUID();
        final String task, execution, frame, node, plugin, version, kind, origin, parent;
        final int attempt;
        final Instant start;
        final long tick = System.nanoTime();
        Instant ended;
        Long duration;
        String state = "RUNNING";
        String error, frameState, frameError;
        Summary summary = Summary.text(null);
        Retry retry;

        Entry(VisionNodeExecutionContext context, Node node, String origin, String parent, Instant start) {
            task = context.taskId();
            execution = context.executionId();
            attempt = context.attempt();
            frame = context.frameId();
            this.node = node.id();
            plugin = node.plugin().id();
            version = node.plugin().version();
            kind = node.kind().wireName();
            this.origin = origin;
            this.parent = parent;
            this.start = start;
        }

        boolean python() { return "yolo.person".equals(kind); }
        boolean matches(int attempt, String frame) { return this.attempt == attempt && this.frame.equals(frame); }

        void end(Instant at, String state, String error) {
            this.state = state;
            this.error = error;
            ended = at;
            duration = "SKIPPED".equals(state) ? 0L : (System.nanoTime() - tick) / 1_000_000;
        }

        Call view(boolean retryable) {
            int ordinal = "INITIAL".equals(origin) ? 1 : "AUTO".equals(origin) ? 2 : 3;
            return new Call(id, task, execution, attempt, frame, node, plugin, version, python() ? INSTANCE : plugin,
                ordinal, origin, parent, state, start, ended, duration, error, summary.text(), retryable,
                !retryable && "FAILED".equals(state) ? "该次调用不可重试" : null, frameState, frameError,
                summary.metric(), summary.value(), summary.threshold(), summary.below());
        }
    }

    private record Summary(String text, String metric, Double value, Double threshold, Boolean below) {
        static Summary text(String value) { return new Summary(value, null, null, null, null); }

        static Summary of(String kind, VisionNodeResult result, String origin) {
            if (!result.success()) return text(switch (result.errorCode()) {
                case VISION_PYTHON_WORKER_TIMEOUT -> "推理超时";
                case VISION_PYTHON_WORKER_UNAVAILABLE -> "实例暂不可用";
                case VISION_ASSET_READ_FAILED -> "读取图像失败";
                default -> "节点执行失败";
            });
            if ("MANUAL".equals(origin)) return text("该帧重算成功，未重复上报事件");
            Map<String, Object> out = result.output();
            boolean detected = Boolean.TRUE.equals(out.get("hasPerson"));
            return switch (kind) {
                case "zlm.getSnap" -> text("抓图成功");
                case "image.asset.store" -> text("图像已入库");
                case "yolo.person" -> text(detected ? "检测到人员" : "未检测到人员");
                case "person.confidence" -> text(detected ? "置信度符合条件" : "未达到人员检测条件");
                case "event.reporter" -> text("已生成事件结果");
                case "image.brightness", "image.contrast", "metric.threshold", "metric.reporter" -> metric(kind, out);
                default -> text("节点执行成功");
            };
        }

        private static Summary metric(String kind, Map<String, Object> out) {
            if (!(out.get("metric") instanceof String metric) || !("brightness".equals(metric) || "contrast".equals(metric))
                || !(out.get("value") instanceof Number number) || !valid(number)) return text("指标不可用");
            Double threshold = out.get("threshold") instanceof Number n && valid(n) ? n.doubleValue() : null;
            Boolean below = threshold != null && out.get("belowThreshold") instanceof Boolean b ? b : null;
            String name = "brightness".equals(metric) ? "亮度 " : "对比度 ";
            String value = name + format(number.doubleValue());
            if (below != null) value = ("metric.threshold".equals(kind) ? "指标" : value + "，")
                + (below ? "低于阈值 " : "不低于阈值 ") + format(threshold);
            return new Summary(value, metric, number.doubleValue(), threshold, below);
        }

        private static boolean valid(Number value) {
            return Double.isFinite(value.doubleValue()) && value.doubleValue() >= 0 && value.doubleValue() <= 255;
        }

        private static String format(double value) {
            BigDecimal rounded = BigDecimal.valueOf(value).setScale(6, java.math.RoundingMode.HALF_UP);
            return rounded.stripTrailingZeros().toPlainString();
        }
    }
}
