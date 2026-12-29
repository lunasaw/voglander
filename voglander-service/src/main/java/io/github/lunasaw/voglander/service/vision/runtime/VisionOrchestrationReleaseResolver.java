package io.github.lunasaw.voglander.service.vision.runtime;

import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;

/** Resolves an immutable, already-authorized release for a pipeline task. */
@FunctionalInterface
public interface VisionOrchestrationReleaseResolver {
    CompiledExecutionPlan resolve(String releaseId, String releaseSha256, String planSha256);
}
