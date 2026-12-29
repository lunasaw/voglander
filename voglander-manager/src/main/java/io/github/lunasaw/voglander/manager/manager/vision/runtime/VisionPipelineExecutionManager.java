package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import java.time.LocalDateTime;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineCheckpointDO;
import io.github.lunasaw.voglander.repository.entity.vision.VisionPipelineTaskDO;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineCheckpointMapper;
import io.github.lunasaw.voglander.repository.mapper.vision.VisionPipelineTaskMapper;
import lombok.RequiredArgsConstructor;

/** Serializes checkpoints and progress with the current database claim. No I/O is performed under the row lock. */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public class VisionPipelineExecutionManager {
    private final VisionPipelineTaskMapper tasks;
    private final VisionPipelineCheckpointMapper checkpoints;

    public record Binding(String owner, String orchestration, String release, String graphSha, String planSha,
                          String device, String channel, String mode, int intervalSeconds, int frameTtlSeconds) { }
    public record Claim(String taskId, String executionId, int attempt, long scheduleVersion, String token) {
        @Override public String toString() { return "VisionClaim[" + taskId + ", attempt=" + attempt + "]"; }
    }
    public record Recovery(String frameId, String assetId, LocalDateTime observedAt) { }
    public record Session(Binding binding, Recovery recovery, long frameCount) { }

    public static final class LostClaim extends RuntimeException { }
    public static final class AccessRevoked extends RuntimeException { }

    @Transactional
    public boolean renew(String executionId, String token, LocalDateTime now, LocalDateTime until) {
        String taskId = tasks.pipelineForExecution(executionId, token, now);
        if (taskId == null || !tasks.hasAccess(taskId)) return false;
        // The caller may have waited for a database writer after preparing the heartbeat.
        LocalDateTime checkedAt = LocalDateTime.now();
        if (now.isAfter(checkedAt)) checkedAt = now;
        return until.isAfter(checkedAt) && tasks.renew(taskId, executionId, token, checkedAt, until) == 1;
    }

    public boolean accessRevoked(Claim claim) {
        return !tasks.hasAccess(claim.taskId());
    }

    public void bind(String taskId, Binding binding, String deviceName, String channelName) {
        var task = new VisionPipelineTaskDO();
        task.setTaskId(taskId);
        task.setOrchestrationId(binding.orchestration());
        task.setReleaseId(binding.release());
        task.setReleaseSha256(binding.graphSha());
        task.setPlanSha256(binding.planSha());
        task.setDeviceId(binding.device());
        task.setChannelId(binding.channel());
        task.setDeviceNameSnapshot(deviceName);
        task.setChannelNameSnapshot(channelName);
        task.setSourceMode(binding.mode());
        task.setIntervalSeconds(binding.intervalSeconds());
        task.setFrameTtlSeconds(binding.frameTtlSeconds());
        task.setCreateTime(LocalDateTime.now());
        task.setUpdateTime(task.getCreateTime());
        if (tasks.insert(task) != 1) throw new IllegalStateException("Vision pipeline binding was not persisted");
    }

    @Transactional
    public Session start(Claim claim) {
        if (tasks.acquire(claim.taskId(), claim.executionId(), claim.token(), claim.attempt(),
            claim.scheduleVersion(), LocalDateTime.now()) != 1) throw new LostClaim();
        var task = tasks.selectById(claim.taskId());
        var binding = new Binding(tasks.owner(claim.taskId()), task.getOrchestrationId(), task.getReleaseId(),
            task.getReleaseSha256(), task.getPlanSha256(), task.getDeviceId(), task.getChannelId(),
            task.getSourceMode(), task.getIntervalSeconds(), task.getFrameTtlSeconds());
        var row = checkpoints.forTask(claim.taskId());
        Recovery recovery = null;
        if (row != null && "READY".equals(row.getCheckpointStatus()) && claim.executionId().equals(row.getExecutionId())
            && row.getFencingToken() < claim.attempt() && task.getPlanSha256().equals(row.getInputSha256())
            && row.getImageAssetId() != null
            && tasks.canRecover(claim.taskId(), row.getFrameId(), row.getImageAssetId(), LocalDateTime.now()) == 1) {
            recovery = new Recovery(row.getFrameId(), row.getImageAssetId(), row.getUpdateTime());
        }
        return new Session(binding, recovery, task.getLastFrameSeq());
    }

    @Transactional
    public void ready(Claim claim, String frame, String node, String assetId, String planSha) {
        var now = lock(claim);
        if (accessRevoked(claim)) throw new AccessRevoked();
        var row = checkpoints.forTask(claim.taskId());
        boolean insert = row == null;
        if (insert) {
            row = new VisionPipelineCheckpointDO();
            row.setCheckpointId(UUID.randomUUID().toString());
            row.setTaskId(claim.taskId());
            row.setVersion(0);
        } else {
            row.setVersion(row.getVersion() + 1);
        }
        row.setCheckpointStatus("READY");
        row.setFrameId(frame);
        row.setExecutionId(claim.executionId());
        row.setImageAssetId(assetId);
        row.setCompletedNodeId(node);
        row.setFencingToken((long) claim.attempt());
        row.setInputSha256(planSha);
        row.setUpdateTime(now);
        if ((insert ? checkpoints.insert(row) : checkpoints.updateById(row)) != 1
            || tasks.updateLatest(claim.taskId(), claim.attempt(), frame, assetId, now) != 1) throw new LostClaim();
    }

    @Transactional
    public void finish(Claim claim, String frame, String error, boolean blocked) {
        var now = lock(claim);
        if (blocked) {
            if (tasks.block(claim.taskId(), claim.attempt(), error, now) != 1) throw new LostClaim();
            checkpoints.retirePending(claim.taskId(), claim.executionId(), claim.attempt(), "FAILED", now);
            return;
        }
        String health = error == null ? "HEALTHY" : "DEGRADED";
        if (tasks.finish(claim.taskId(), claim.attempt(), health, error, error == null ? 1 : 0, now) != 1) {
            throw new LostClaim();
        }
        if (frame != null) {
            checkpoints.finish(claim.taskId(), frame, claim.attempt(), error == null ? "COMPLETED" : "FAILED", now);
        }
    }

    private LocalDateTime lock(Claim claim) {
        var now = LocalDateTime.now();
        if (tasks.lockOwned(claim.taskId(), claim.executionId(), claim.token(), claim.attempt(),
            claim.scheduleVersion(), now) != 1) throw new LostClaim();
        return now;
    }
}
