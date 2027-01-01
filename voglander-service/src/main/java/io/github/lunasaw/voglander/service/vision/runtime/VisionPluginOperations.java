package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.python.PythonWorkerControl;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPluginExecutor;

/** Process-local control and observations. The caller authorizes each read and resolves the full shared impact. */
@Service
public final class VisionPluginOperations {
    public enum Action { START, STOP, RESTART, RETRY }
    public record Command(long actorId, String requestId, Action action, String expectedRevision,
                          String impactRevision, String retryOf, boolean confirmed) { }
    public record RetryTarget(String taskId, String executionId, int attempt, String frameId, String nodeId,
                              String releaseId, String graphSha256, String deviceId, String channelId) { }
    @FunctionalInterface
    public interface Guard {
        void verify(TrustedPlugin binding, Command command, RetryTarget target);
    }
    public record Worker(String instanceId, String state, long generation, String revision, boolean ready,
                         boolean stoppedByUser, boolean busy, Instant observedAt, String errorCode,
                         String retryableOperationId, String reason, List<Action> actions, List<Operation> operations) { }
    public record Operation(String operationId, Action action, String state, Instant startedAt, long durationMs,
                            String retryOf, String errorCode, boolean retryable) { }
    public record Result(Operation operation, Worker worker, Call call) { }
    public record History(List<Call> calls, int limit, boolean truncated, Instant windowStart) { }
    public record Call(String runId, String taskId, String executionId, int attempt, String frameId, String nodeId,
                       String pluginId, String version, String instanceId, int ordinal, String origin, String retryOf,
                       String state, Instant startedAt, Instant endedAt, Long durationMs, String errorCode, String summary,
                       boolean retryable, String retryDisabledReason, String frameState, String frameErrorCode,
                       String metric, Double value, Double threshold, Boolean belowThreshold) { }

    public static final class Rejected extends RuntimeException {
        private final int status;

        Rejected(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() { return status; }
    }

    private static final int OPERATION_LIMIT = 32;
    private static final int REQUEST_LIMIT = 256;
    private final VisionPythonPluginExecutor python;
    private final Clock clock;
    private final VisionInvocationHistory history;
    private final LinkedHashMap<Key, Accepted> accepted = new LinkedHashMap<>();
    private record Key(long actorId, String instanceId, String requestId) { }
    private record Accepted(TrustedPlugin binding, Command command, Result result) { }

    @Autowired
    public VisionPluginOperations(Optional<VisionPythonPluginExecutor> python, Optional<ImageAssetManager> assets) {
        this(python.orElse(null), assets.orElse(null), Clock.systemUTC());
    }

    public VisionPluginOperations(VisionPythonPluginExecutor python, ImageAssetManager assets, Clock clock) {
        this.python = python;
        this.clock = clock;
        this.history = new VisionInvocationHistory(clock, python, assets);
    }

    VisionInvocationHistory observations() { return history; }

    public Optional<TrustedPlugin> trusted(String instanceId) {
        return python == null ? Optional.empty() : python.trusted(instanceId);
    }

    public History history(String taskId, String executionId) {
        return history.list(taskId, executionId, null);
    }

    public History history(String taskId, String executionId, int attempt) {
        return history.list(taskId, executionId, attempt);
    }

    public void finishFrame(String taskId, String executionId, int attempt, String frameId, String errorCode) {
        history.finishFrame(taskId, executionId, attempt, frameId, errorCode);
    }

    public static String revision(Worker worker, String impactRevision) {
        if (impactRevision == null || impactRevision.isBlank()) throw new Rejected(409, "共享影响未确认");
        return CanonicalJsonHasher.sha256(worker.instanceId() + "|" + worker.revision() + "|"
            + worker.generation() + "|" + worker.state() + "|" + worker.busy() + "|" + impactRevision);
    }

    public Worker worker(TrustedPlugin binding) {
        return worker(binding, target -> true);
    }

    public Worker worker(TrustedPlugin binding, Predicate<RetryTarget> authorized) {
        String id = binding.pin().pluginInstanceId();
        if (trusted(id).filter(binding::equals).isPresent()) {
            try {
                return project(binding, python.worker().snapshot(binding), null, authorized);
            } catch (PythonWorkerControl.Unavailable unavailable) {
                // A process with a different pin is never an eligible target.
            }
        }
        return new Worker(id, "UNAVAILABLE", 0, "unavailable", false, false, false, clock.instant(),
            "WORKER_UNAVAILABLE", null, "当前节点未安装可运行的可信版本", List.of(), List.of());
    }

    private static String processRevision(TrustedPlugin binding, PythonWorkerControl.Snapshot snapshot) {
        var pin = binding.pin();
        return CanonicalJsonHasher.sha256(String.join("|", snapshot.revision(), pin.pluginId(), pin.pluginInstanceId(),
            pin.version(), pin.profile(), pin.bundleSha256(), pin.modelAssetId(), pin.modelAssetSha256(), binding.manifestSha256()));
    }

    private Worker project(TrustedPlugin binding, PythonWorkerControl.Snapshot snapshot, Operation current,
                           Predicate<RetryTarget> authorized) {
        String id = binding.pin().pluginInstanceId();
        String revision = processRevision(binding, snapshot);
        var previous = recent(binding);
        String retry = null;
        if (!snapshot.ready() && !snapshot.busy() && snapshot.error() != null) {
            if (current != null && current.retryable()) retry = current.operationId();
            else if (current == null && !previous.isEmpty()) {
                var latest = previous.get(0);
                if (latest.operation().retryable() && latest.worker().revision().equals(revision)) {
                    retry = latest.operation().operationId();
                }
            }
        }
        var records = new ArrayList<Operation>();
        if (current != null) records.add(current);
        for (var result : previous) {
            if (records.size() == OPERATION_LIMIT) break;
            var op = result.operation();
            records.add(new Operation(op.operationId(), op.action(), op.state(), op.startedAt(), op.durationMs(),
                op.retryOf(), op.errorCode(), op.operationId().equals(retry)));
        }
        String state = snapshot.error() != null || snapshot.stopped() && snapshot.ready() ? "FAILED" : snapshot.ready() ? "RUNNING"
            : snapshot.stopped() ? "STOPPED" : "IDLE";
        String reason = switch (state) {
            case "STOPPED" -> "已手动停止，后续采样不会自动启动该实例";
            case "FAILED" -> snapshot.stopped() && snapshot.ready() ? "停止失败，进程仍在运行，已暂停接收推理，请重启实例"
                : "WORKER_STOP_FAILED".equals(snapshot.error()) ? "停止时清理失败，已暂停接收推理" : "实例未就绪";
            default -> null;
        };
        var actions = new ArrayList<Action>();
        if (snapshot.busy()) reason = "实例正忙，请稍后刷新";
        else {
            if (retry != null) actions.add(Action.RETRY);
            if (snapshot.ready()) {
                actions.add(Action.STOP);
                actions.add(Action.RESTART);
            } else actions.add(Action.START);
            if (!snapshot.stopped() && retry == null && history.canRetry(binding, authorized)) actions.add(Action.RETRY);
        }
        return new Worker(id, state, snapshot.generation(), revision, snapshot.ready(), snapshot.stopped(),
            snapshot.busy(), clock.instant(), snapshot.error(), retry, reason, List.copyOf(actions), List.copyOf(records));
    }

    private synchronized List<Result> recent(TrustedPlugin binding) {
        var rows = new ArrayList<Result>();
        for (var entry : accepted.values()) if (binding.equals(entry.binding())) rows.add(entry.result());
        Collections.reverse(rows);
        return rows;
    }

    public synchronized Optional<Result> result(long actorId, String instanceId, String requestId) {
        var prior = accepted.get(new Key(actorId, instanceId, requestId));
        return prior == null ? Optional.empty() : Optional.of(prior.result());
    }

    /** Guard runs inside predictor ownership. It must not retain a database lock across the worker call. */
    public Result control(TrustedPlugin binding, Command command, Guard guard) {
        if (binding == null || command == null || guard == null || command.actorId() < 1 || !command.confirmed()
            || command.requestId() == null || !command.requestId().matches("[A-Za-z0-9_-]{16,96}")
            || command.action() == null || command.expectedRevision() == null
            || command.expectedRevision().isBlank() || (command.action() == Action.RETRY) != (command.retryOf() != null)
            || command.retryOf() != null && !command.retryOf().matches("[A-Za-z0-9_.-]{1,128}")) {
            throw new Rejected(400, "实例操作参数无效");
        }
        if (python == null) throw new Rejected(503, "实例未启用");
        try {
            return python.worker().exclusive(() -> apply(binding, command, guard));
        } catch (PythonWorkerControl.Busy busy) {
            throw new Rejected(409, "实例正忙，请重新确认");
        } catch (PythonWorkerControl.Unavailable unavailable) {
            throw new Rejected(503, "实例不可用");
        }
    }

    private Result apply(TrustedPlugin binding, Command command, Guard guard) {
        String id = binding.pin().pluginInstanceId();
        var key = new Key(command.actorId(), id, command.requestId());
        if (trusted(id).filter(binding::equals).isEmpty()) throw new Rejected(409, "实例绑定已变化");
        var replay = replay(key, binding, command);
        if (replay != null) return replay;
        Worker before = worker(binding);
        if (!revision(before, command.impactRevision()).equals(command.expectedRevision())
            || !before.actions().contains(command.action())) throw new Rejected(409, "实例或共享影响已变化");
        boolean inference = command.action() == Action.RETRY && !command.retryOf().equals(before.retryableOperationId());
        var input = inference ? history.requireRetry(command.retryOf(), binding) : null;
        Runnable verify = () -> guard.verify(binding, command, input == null ? null : input.target());
        verify.run();
        if (trusted(id).filter(binding::equals).isEmpty()
            || !before.revision().equals(processRevision(binding, python.worker().snapshot(binding)))) {
            throw new Rejected(409, "实例状态已变化");
        }
        Instant start = clock.instant();
        long tick = System.nanoTime();
        Call call = null;
        String error;
        RuntimeException refusal = null;
        if (inference) {
            var retry = history.recompute(command.retryOf(), input, verify);
            call = retry.call();
            error = retry.error();
            refusal = retry.refusal();
        } else {
            boolean stop = command.action() == Action.STOP || command.action() == Action.RESTART;
            error = python.worker().change(binding, stop, command.action() != Action.STOP).error();
        }
        // Persist the locked outcome before any later readiness probe can fail or see another process.
        var snapshot = python.worker().consumeRevision();
        var operation = new Operation("op-" + UUID.randomUUID(), command.action(), error == null ? "SUCCEEDED" : "FAILED",
            start, (System.nanoTime() - tick) / 1_000_000, command.retryOf(), error,
            command.action() != Action.STOP && !inference && !snapshot.ready() && "WORKER_NOT_READY".equals(error));
        Result result = new Result(operation, project(binding, snapshot, operation, target -> true), call);
        remember(key, new Accepted(binding, command, result));
        if (refusal != null) throw refusal;
        return result;
    }

    private synchronized Result replay(Key key, TrustedPlugin binding, Command request) {
        var prior = accepted.get(key);
        if (prior == null) return null;
        var original = prior.command();
        // Impact is recomputed server-side. A replay of the exact confirmed request performs no new write.
        if (!prior.binding().equals(binding) || original.action() != request.action()
            || !original.expectedRevision().equals(request.expectedRevision())
            || !Objects.equals(original.retryOf(), request.retryOf())) throw new Rejected(409, "请求标识已用于其他操作");
        return prior.result();
    }

    private synchronized void remember(Key key, Accepted value) {
        accepted.put(key, value);
        if (accepted.size() > REQUEST_LIMIT) accepted.remove(accepted.keySet().iterator().next());
    }
}
