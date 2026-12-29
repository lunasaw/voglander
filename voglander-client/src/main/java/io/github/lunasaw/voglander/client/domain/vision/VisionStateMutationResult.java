package io.github.lunasaw.voglander.client.domain.vision;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCodeEnum;

/** Result of a compare-and-set state mutation. */
public record VisionStateMutationResult(Status status, VisionPipelineState state,
                                        String eventId, VisionStableErrorCodeEnum errorCode) {
    public enum Status { BASELINED, CHANGED, UNCHANGED, DUPLICATE, REJECTED }

    public boolean accepted() {
        return status == Status.BASELINED || status == Status.CHANGED || status == Status.UNCHANGED
            || status == Status.DUPLICATE;
    }
}
