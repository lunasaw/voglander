package io.github.lunasaw.voglander.client.domain.vision;

/** Persistence-facing SPI for state CAS and event/retention atomicity. */
public interface VisionPipelineStatePort {
    VisionPipelineState current(String taskId, String nodeId, String stateKey);

    VisionStateMutationResult mutate(VisionStateMutationCommand command);

    default VisionStateMutationResult mutate(VisionStateMutationCommand command,
        VisionPipelineRuntimeContext context) {
        return mutate(command);
    }
}
