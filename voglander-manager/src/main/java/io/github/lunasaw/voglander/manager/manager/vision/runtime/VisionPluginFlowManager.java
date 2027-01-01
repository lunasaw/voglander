package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.common.constant.task.TaskConstant;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Release;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Binding;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.LostClaim;
import io.github.lunasaw.voglander.repository.entity.vision.VisionOrchestrationDO;
import io.github.lunasaw.voglander.repository.entity.vision.VisionOrchestrationRevisionDO;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineStateDO;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionOrchestrationRevisionMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineStateMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineTaskMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPluginFlowMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionTemplateMapper;
import lombok.RequiredArgsConstructor;

/** Revision ownership and latest results for designer tasks. History is deliberately independent of Python. */
@Service
@RequiredArgsConstructor
public class VisionPluginFlowManager {
    private static final String RESULT = "flowResult";
    private final VisionPluginFlowMapper flows;
    private final VisionOrchestrationMapper roots;
    private final VisionOrchestrationRevisionMapper revisions;
    private final VisionTemplateMapper cameras;
    private final VisionPipelineTaskMapper tasks;
    private final VisionPipelineStateMapper states;

    public record Camera(String deviceId, String channelId, String deviceName, String channelName) {
        public static boolean supported(String value) {
            return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
        }
    }

    public record Task(String taskId, String name, boolean designer, String state, int version, Binding binding,
                       String graph, String plan, String deviceName, String channelName, String health,
                       long frames, LocalDateTime lastFrameAt, String payload, long fence) {
        @Override public String toString() { return "PluginFlowTask[" + taskId + "]"; }
    }

    public record Execution(String id, int attempt, String state, LocalDateTime started, LocalDateTime finished,
                            String errorCode) {}

    public boolean enabled(long actor) {
        return actor == 1L && flows.administrator() == 1;
    }

    public List<Camera> channels() {
        return flows.channels().stream().filter(row -> row.online() && Camera.supported(row.deviceId())
            && Camera.supported(row.channelId())).map(row -> new Camera(row.deviceId(), row.channelId(),
                row.deviceName(), row.channelName())).toList();
    }

    public boolean online(String device, String channel) {
        if (!Camera.supported(device) || !Camera.supported(channel)) return false;
        var row = cameras.camera(device, channel);
        return row != null && row.online() && device.equals(row.deviceId()) && channel.equals(row.channelId());
    }

    /** First database access of an acceptance transaction, even when no template has been published. */
    public void reserveCreation() {
        cameras.lockPublisher();
        cameras.reserveWriter();
    }

    public Release published(String owner, String releaseId) {
        var row = flows.published(owner, releaseId);
        if (row == null || !owner.equals(row.owner()) || !releaseId.equals(row.releaseId())) return null;
        return new Release(row.owner(), row.templateId(), row.releaseId(), row.revision(),
            row.graph(), row.graphSha(), row.plan(), row.planSha());
    }

    /** Joins the creation transaction. A concurrent winner is checked outside the rolled back transaction. */
    @Transactional(rollbackFor = Exception.class)
    public Release publish(Release release, String taskName) {
        if (!"1".equals(release.owner()) || release.revision() != 1) throw new VisionOrchestrationManager.RevisionConflict();
        var existing = published(release.owner(), release.releaseId());
        if (existing != null) {
            if (!existing.equals(release)) throw new VisionOrchestrationManager.RevisionConflict();
            return existing;
        }
        var now = LocalDateTime.now();
        var root = new VisionOrchestrationDO();
        root.setOrchestrationId(release.orchestrationId());
        root.setOwnerType(TaskConstant.VISION_PLUGIN_FLOW_KEY);
        root.setOwnerId(release.owner());
        root.setName(taskName);
        root.setDraftRevision(1);
        root.setPublishedRevisionId(release.releaseId());
        root.setState("ACTIVE");
        root.setVersion(1);
        root.setCreateTime(now);
        root.setUpdateTime(now);
        if (roots.insert(root) != 1) throw new VisionOrchestrationManager.RevisionConflict();
        var revision = new VisionOrchestrationRevisionDO();
        revision.setRevisionId(release.releaseId());
        revision.setOrchestrationId(release.orchestrationId());
        revision.setRevisionNo(1);
        revision.setState("PUBLISHED");
        revision.setGraphJson(release.graph());
        revision.setCompiledPlanJson(release.plan());
        revision.setGraphSha256(release.graphSha256());
        revision.setPlanSha256(release.planSha256());
        revision.setCreatedBy(release.owner());
        revision.setCreatedAt(now);
        revision.setPublishedAt(now);
        if (revisions.insert(revision) != 1) throw new VisionOrchestrationManager.RevisionConflict();
        return release;
    }

    public Task task(String id) {
        var rows = flows.rows(id, null, false, 1);
        return rows.size() == 1 && id.equals(rows.get(0).taskId()) ? task(rows.get(0)) : null;
    }

    public List<Task> batch(String before, boolean active) {
        return flows.rows(null, before, active, 100).stream().map(VisionPluginFlowManager::task).toList();
    }

    public long activeCount() { return flows.activeCount(); }

    private static Task task(VisionPluginFlowMapper.Row row) {
        var binding = new Binding(row.owner(), row.orchestration(), row.release(), row.graphSha(), row.planSha(),
            row.device(), row.channel(), "DEVICE_CHANNEL", row.interval(), row.ttl());
        return new Task(row.taskId(), row.taskName(), TaskConstant.VISION_PLUGIN_FLOW_KEY.equals(row.key()),
            row.state(), row.version(), binding, row.graph(), row.plan(), row.deviceName(), row.channelName(),
            row.health(), row.frames(), row.lastFrameAt(), row.payload(), row.fence());
    }

    public List<Execution> executions(String taskId) {
        return flows.executions(taskId).stream().map(row -> new Execution(row.id(), row.attempt(), row.state(),
            row.started(), row.finished(), row.failure())).toList();
    }

    public boolean live(String taskId, String executionId, int attempt) {
        return tasks.activeDesigner(taskId) == 1 && flows.live(taskId, executionId, attempt, LocalDateTime.now()) == 1;
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveResult(Claim claim, String frame, String node, String value, LocalDateTime observed) {
        String task = claim.taskId();
        var now = LocalDateTime.now();
        if (tasks.lockOwned(task, claim.executionId(), claim.token(), claim.attempt(), claim.scheduleVersion(), now) != 1) {
            throw new LostClaim();
        }
        if (tasks.activeDesigner(task) != 1) throw new VisionPipelineExecutionManager.AccessRevoked();
        var binding = tasks.selectById(task);
        if (binding == null || binding.getLatestAssetId() == null
            || flows.checkpoint(task, claim.executionId(), claim.attempt(), frame,
                binding.getLatestAssetId(), binding.getPlanSha256()) != 1
            || tasks.canRecover(task, frame, binding.getLatestAssetId(), LocalDateTime.now()) != 1) throw new LostClaim();
        var current = states.selectByIdentity(task, node, RESULT);
        String digest = VisionPipelineState.sha256(value);
        if (current != null && current.getFencingToken() > claim.attempt()) throw new LostClaim();
        if (current != null && digest.equals(current.getValueSha256())) return;
        var target = new VisionPipelineStateDO();
        target.setStateId(current == null ? UUID.randomUUID().toString() : current.getStateId());
        target.setTaskId(task);
        target.setNodeId(node);
        target.setStateKey(RESULT);
        target.setValueType("JSON");
        target.setValueJson(value);
        target.setValueSha256(digest);
        target.setLastObservedAt(observed);
        target.setFencingToken((long) claim.attempt());
        target.setVersion(current == null ? 0L : current.getVersion());
        target.setUpdateTime(now);
        if ((current == null ? states.insert(target) : states.updateCas(target)) != 1) throw new LostClaim();
    }
}
