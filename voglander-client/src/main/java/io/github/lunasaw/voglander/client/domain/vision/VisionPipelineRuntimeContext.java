package io.github.lunasaw.voglander.client.domain.vision;

import java.time.Instant;

/**
 * Trusted facts for one claimed VISION_PIPELINE execution.  The claim token is
 * only used for the lease check and is never copied to an event or an outbox.
 */
public record VisionPipelineRuntimeContext(String siteKey, String executionId, long attempt,
                                           String frameId, String claimToken, long scheduleVersion,
                                           Instant now) {
    public VisionPipelineRuntimeContext {
        if (siteKey == null || siteKey.isBlank() || executionId == null || executionId.isBlank()
            || attempt < 1 || frameId == null || frameId.isBlank() || claimToken == null || claimToken.isBlank()
            || scheduleVersion < 1 || now == null) {
            throw new IllegalArgumentException("invalid vision runtime context");
        }
    }

    @Override public String toString() {
        return "VisionPipelineRuntimeContext[executionId=" + executionId + ", attempt=" + attempt
            + ", frameId=" + frameId + ", scheduleVersion=" + scheduleVersion + "]";
    }
}
