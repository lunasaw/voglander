package io.github.lunasaw.voglander.manager.manager.vision.runtime;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineStatePort;
import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineRuntimeContext;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationCommand;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Service;

/** Application boundary for state CAS. Repository implementations can be swapped without exposing SQL to nodes. */
@Service
@ConditionalOnExpression("${voglander.vision-runtime.enabled:false} || ${voglander.vision.enabled:false}")
public class VisionPipelineStateManager {
    private final VisionPipelineStatePort statePort;

    public VisionPipelineStateManager(VisionPipelineStatePort statePort) {
        this.statePort = statePort;
    }

    public VisionPipelineState current(String taskId, String nodeId, String stateKey) {
        return statePort.current(taskId, nodeId, stateKey);
    }

    public VisionStateMutationResult apply(VisionStateMutationCommand command) {
        return statePort.mutate(command);
    }

    public VisionStateMutationResult apply(VisionStateMutationCommand command,
        VisionPipelineRuntimeContext context) {
        return statePort.mutate(command, context);
    }
}
