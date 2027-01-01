package io.github.lunasaw.voglander.service.vision.runtime.node;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;

@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionMetricThresholdNodeExecutor implements VisionNodeExecutor {
    @Override public String kind() { return "metric.threshold"; }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        if (input.config().size() != 1 || !input.config().containsKey("threshold")) {
            return VisionMetricReporterNodeExecutor.invalid();
        }
        return VisionMetricReporterNodeExecutor.project(context, input.values(), input.config().get("threshold"));
    }
}
