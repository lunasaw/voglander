package io.github.lunasaw.voglander.service.vision.flow;

import static io.github.lunasaw.voglander.service.vision.flow.PluginFlowAccess.*;
import static io.github.lunasaw.voglander.service.vision.flow.PluginFlowTasks.*;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPluginFlowManager.Task;
import io.github.lunasaw.voglander.service.vision.orchestration.CanonicalJsonHasher;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations.Action;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations.Command;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations.Operation;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations.RetryTarget;
import io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations.Worker;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import lombok.RequiredArgsConstructor;

/** A confirmation binds the current process AND every affected binding, even beyond the visible first 100. */
@Service
@RequiredArgsConstructor
public class PluginFlowInstances {
    private final PluginFlowAccess access;
    private final VisionPluginFlowManager records;
    private final VisionPluginOperations operations;

    public record Affected(String taskId, String taskName, String state, String deviceName, String channelName) {}
    public record Instance(String pluginId, String version, String instanceId, Worker worker,
                           String revision, List<Affected> affected, long total, String disabled) {}
    private record Impact(List<Affected> visible, long total, String revision, boolean complete) {}

    public Instance read(long actor, String id) {
        access.admin(actor);
        if (!INSTANCE.equals(id)) throw missing();
        var binding = access.trusted().orElse(null);
        var impact = impact(binding);
        Worker worker = binding == null ? null : operations.worker(binding, retry -> eligible(binding, retry));
        String reason = access.disabledReason(binding != null);
        if (reason == null && !impact.complete()) reason = "共享任务绑定已变化，无法确认影响范围";
        access.admin(actor);
        return new Instance(NodeKind.YOLO_PERSON.defaultPluginId(), "1.0.0", id, worker,
            worker == null ? impact.revision() : VisionPluginOperations.revision(worker, impact.revision()),
            impact.visible(), impact.total(), reason);
    }

    public Operation control(long actor, String id, String requestId, Action action, String revision,
                             String retryOf, boolean confirmed) {
        access.admin(actor);
        if (!INSTANCE.equals(id)) throw missing();
        access.requireControl();
        var binding = access.trusted().orElseThrow(PluginFlowAccess::unavailable);
        var impact = impact(binding);
        if (!impact.complete()) throw conflict();
        var command = new Command(actor, requestId, action, revision, impact.revision(), retryOf, confirmed);
        var result = operations.control(binding, command, this::recheck);
        // A replay cannot bypass a revocation that happened while waiting on the process lock.
        access.admin(actor);
        access.requireControl();
        return result.operation();
    }

    private void recheck(TrustedPlugin binding, Command command, RetryTarget retry) {
        access.admin(command.actorId());
        access.requireControl();
        if (access.trusted().filter(binding::equals).isEmpty()) throw conflict();
        var current = impact(binding);
        if (!current.complete() || !current.revision().equals(command.impactRevision())) throw conflict();
        if (retry != null && !eligible(binding, retry)) throw conflict();
    }

    private boolean eligible(TrustedPlugin binding, RetryTarget retry) {
        var task = records.task(retry.taskId());
        return task != null && task.designer() && matches(task, binding)
            && task.binding().release().equals(retry.releaseId()) && task.binding().graphSha().equals(retry.graphSha256())
            && task.binding().device().equals(retry.deviceId()) && task.binding().channel().equals(retry.channelId())
            && plan(task).nodes().stream().anyMatch(n -> n.id().equals(retry.nodeId()) && n.kind() == NodeKind.YOLO_PERSON)
            && records.live(retry.taskId(), retry.executionId(), retry.attempt());
    }

    private Impact impact(TrustedPlugin binding) {
        var visible = new ArrayList<Affected>();
        // Include immutable pin fields without disclosing them. Fold one bounded batch at a time.
        String revision = CanonicalJsonHasher.sha256(binding == null ? INSTANCE : JSON.toJSONString(binding));
        long scanned = 0;
        long total = 0;
        String before = null;
        boolean complete = true;
        while (true) {
            var rows = records.batch(before, true);
            for (Task task : rows) {
                scanned++;
                if (references(task).stream().noneMatch(ref -> INSTANCE.equals(ref.instanceId()))) continue;
                var b = task.binding();
                if (binding != null && !matches(task, binding)) {
                    complete = false;
                    continue;
                }
                total++;
                if (visible.size() < 100) {
                    visible.add(new Affected(task.taskId(), task.name(), task.state(), task.deviceName(), task.channelName()));
                }
                // Do not bind a confirmation to telemetry, progress ticks or heartbeat timestamps.
                revision = CanonicalJsonHasher.sha256(JSON.toJSONString(List.of(revision, task.taskId(), task.name(),
                    task.state(), b.owner(), b.device(), b.channel(), b.release(), b.graphSha(), b.planSha(), task.fence())));
            }
            if (rows.size() < 100) break;
            before = rows.get(rows.size() - 1).taskId();
        }
        return new Impact(List.copyOf(visible), total, revision, complete && scanned == records.activeCount());
    }
}
