package io.github.lunasaw.voglander.service.vision.runtime;

/** Checks the current account and its review grant for the actual task binding. */
public interface VisionPipelineReviewAccess {
    boolean canReview(long actorId, String taskId);
}
