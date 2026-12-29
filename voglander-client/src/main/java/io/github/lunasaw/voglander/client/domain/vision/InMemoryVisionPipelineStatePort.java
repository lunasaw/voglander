package io.github.lunasaw.voglander.client.domain.vision;

/** Deterministic local provider for tests and single-runtime development. */
public final class InMemoryVisionPipelineStatePort implements VisionPipelineStatePort {
    private final VisionPipelineStateMachine machine = new VisionPipelineStateMachine();

    public void acquireLease(String taskId, long fencingToken) {
        machine.acquireLease(taskId, fencingToken);
    }

    @Override
    public VisionPipelineState current(String taskId, String nodeId, String stateKey) {
        return machine.current(taskId, nodeId, stateKey);
    }

    @Override
    public VisionStateMutationResult mutate(VisionStateMutationCommand command, VisionPipelineRuntimeContext context) {
        if (context == null || context.attempt() != command.fencingToken()) {
            throw new IllegalArgumentException("a matching claim is required");
        }
        return mutate(command);
    }

    VisionStateMutationResult mutate(VisionStateMutationCommand command) {
        return machine.apply(command.taskId(), command.nodeId(), command.stateKey(), command.observed(),
            command.expectedVersion(), command.fencingToken(), command.transitionKey(), command.transitionDigest(),
            command.eventId(), command.observedAt());
    }
}
