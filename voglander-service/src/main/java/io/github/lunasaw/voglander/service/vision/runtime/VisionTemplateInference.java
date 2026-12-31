package io.github.lunasaw.voglander.service.vision.runtime;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import com.alibaba.fastjson2.JSON;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.python.VisionImageAssetReadClient;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPersonNodeExecutor;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionPersonConfidenceNodeExecutor;
import lombok.RequiredArgsConstructor;

/** Preview and trial share the same temporary image grant and the published node's exact configuration. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
final class VisionTemplateInference {
    private final Optional<VisionPythonPersonNodeExecutor> detector;
    private final VisionImageAssetReadClient images;

    record Observation(boolean hasPerson, double confidence, Instant observedAt) { }

    Observation observe(VisionNodeExecutionContext context, CompiledExecutionPlan plan, byte[] jpeg, Runnable check) {
        var predictor = detector.orElseThrow(VisionTemplateInference::unavailable);
        var config = VisionTemplateGraph.detectorConfig(plan);
        check.run();
        var result = images.withPreview(jpeg, grant -> predictor.execute(context,
            new VisionNodeInput(Map.of("imageAssetRef", grant.imageAssetRef(), "grant", grant), config), check));
        check.run();
        for (var node : plan.nodes()) {
            if (result.success() && node.kind() == NodeKind.PERSON_CONFIDENCE) {
                result = VisionPersonConfidenceNodeExecutor.filter(new VisionNodeInput(result.output(),
                    JSON.parseObject(node.configJson())));
            }
        }
        if (!result.success() || !(result.value("hasPerson") instanceof Boolean present)
            || !(result.value("confidence") instanceof Number confidence)
            || !(result.value("observedAt") instanceof String time)) throw unavailable();
        return new Observation(present, confidence.doubleValue(), Instant.parse(time));
    }

    void requireAvailable() {
        if (detector.isEmpty()) throw unavailable();
    }

    private static VisionRuntimeException unavailable() {
        return new VisionRuntimeException(VisionStableErrorCode.VISION_SOURCE_UNAVAILABLE);
    }
}
