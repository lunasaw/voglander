package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.math.BigDecimal;
import java.util.LinkedHashMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;

/** Only narrows a valid observation. Detector failures must never become absence events. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionPersonConfidenceNodeExecutor implements VisionNodeExecutor {
    @Override public String kind() { return NodeKind.PERSON_CONFIDENCE.wireName(); }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        return filter(input);
    }

    public static VisionNodeResult filter(VisionNodeInput input) {
        var score = probability(input.values().get("confidence"));
        var threshold = probability(input.config().get("confidenceMin"));
        if (!(input.values().get("hasPerson") instanceof Boolean present) || score == null || threshold == null) {
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID, "invalid person observation");
        }
        var output = new LinkedHashMap<>(input.values());
        output.put("hasPerson", present && score.compareTo(threshold) >= 0);
        return VisionNodeResult.success(output);
    }

    private static BigDecimal probability(Object value) {
        if (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())) return null;
        var decimal = new BigDecimal(number.toString());
        return decimal.signum() >= 0 && decimal.compareTo(BigDecimal.ONE) <= 0 ? decimal : null;
    }
}
