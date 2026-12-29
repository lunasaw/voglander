package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.util.LinkedHashMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

/** Final graph node. It validates the result and leaves the atomic state/outbox write to the task handler. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionEventReporterNodeExecutor implements VisionNodeExecutor {
    @Override public String kind() { return "event.reporter"; }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        Object value = input.values().get("hasPerson");
        Object asset = input.values().get("imageAssetRef");
        if (!(value instanceof Boolean) || !(asset instanceof String) || ((String) asset).isBlank()) {
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID,
                "event.reporter requires hasPerson and imageAssetRef");
        }
        return VisionNodeResult.success(new LinkedHashMap<>(input.values()));
    }
}
