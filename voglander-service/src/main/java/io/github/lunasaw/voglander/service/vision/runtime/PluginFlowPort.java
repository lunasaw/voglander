package io.github.lunasaw.voglander.service.vision.runtime;

import java.util.Map;

import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Release;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Binding;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;

/** Dynamic capabilities and storage for the private designer domain. Writes join the caller's transaction. */
public interface PluginFlowPort {
    void requireAvailable(long actorId, String deviceId, String channelId, int intervalSeconds, CompiledExecutionPlan plan);

    Release publish(String owner, String orchestrationId, String releaseId, String taskName, CompiledExecutionPlan plan);

    Release published(String owner, String releaseId);

    void verifyBinding(String taskId, Binding binding);

    void saveResult(Claim claim, String frameId, String nodeId, Map<String, Object> summary);

    /** Observation only, after the claim owner has committed the frame. */
    void finishFrame(String taskId, String executionId, int attempt, String frameId, String errorCode);
}
