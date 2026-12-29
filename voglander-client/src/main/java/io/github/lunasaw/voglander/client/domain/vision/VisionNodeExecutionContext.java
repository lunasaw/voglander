package io.github.lunasaw.voglander.client.domain.vision;

import java.time.Instant;
import java.util.Map;

/** Platform-created node context. It contains references, never host paths or secrets. */
public record VisionNodeExecutionContext(
    String taskId,
    String executionId,
    String frameId,
    String nodeId,
    long fencingToken,
    String imageAssetRef,
    Instant observedAt,
    Map<String, Object> attributes) {

    public VisionNodeExecutionContext {
        if (taskId == null || taskId.isBlank() || executionId == null || executionId.isBlank()
            || frameId == null || frameId.isBlank() || nodeId == null || nodeId.isBlank()) {
            throw new IllegalArgumentException("task, execution, frame and node ids are required");
        }
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }
}
