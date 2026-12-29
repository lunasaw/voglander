package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.time.Instant;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VisionEventReporterNodeExecutorTest {
    private final VisionEventReporterNodeExecutor node = new VisionEventReporterNodeExecutor();
    private final VisionNodeExecutionContext context = new VisionNodeExecutionContext("task_1", "exec_1", 1,
        "frame_1", Instant.parse("2026-12-29T08:00:00Z"),
        new VisionNodeExecutionContext.Source("device_1", "channel_1"),
        new VisionNodeExecutionContext.Orchestration("release_1", "a".repeat(64)), 1, Set.of());

    @Test
    void acceptsOnlyACompletedPersonResultWithAssetEvidence() {
        var accepted = node.execute(context, new VisionNodeInput(
            Map.of("hasPerson", true, "imageAssetRef", "img_123"), Map.of()));
        assertEquals(true, accepted.success());
        var rejected = node.execute(context, new VisionNodeInput(Map.of("hasPerson", false), Map.of()));
        assertEquals(false, rejected.success());
        assertEquals(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID, rejected.errorCode());
    }
}
