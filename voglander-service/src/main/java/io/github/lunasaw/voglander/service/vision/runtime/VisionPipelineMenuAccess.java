package io.github.lunasaw.voglander.service.vision.runtime;

/** Non-administrator menu availability. Resource requests always recheck the individual assignment. */
public interface VisionPipelineMenuAccess {
    boolean canEnter(long actorId);
}
