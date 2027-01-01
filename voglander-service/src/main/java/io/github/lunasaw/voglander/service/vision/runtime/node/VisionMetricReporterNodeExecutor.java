package io.github.lunasaw.voglander.service.vision.runtime.node;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

/** Project only valid scalar measurements. The claim owner commits the final result. */
@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionMetricReporterNodeExecutor implements VisionNodeExecutor {
    @Override public String kind() { return "metric.reporter"; }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        boolean threshold = input.values().containsKey("threshold") || input.values().containsKey("belowThreshold");
        if (!input.config().isEmpty()) return invalid();
        var result = project(context, input.values(), input.values().get("threshold"));
        if (threshold && (!(input.values().get("belowThreshold") instanceof Boolean below)
            || !below.equals(result.value("belowThreshold")))) return invalid();
        return result;
    }

    static VisionNodeResult project(VisionNodeExecutionContext context, Map<String,Object> values, Object threshold) {
        BigDecimal value = number(values.get("value"));
        if (!(values.get("metric") instanceof String metric) || !Set.of("brightness", "contrast").contains(metric)
            || !context.observedAt().toString().equals(values.get("observedAt")) || value == null) return invalid();
        var output = new LinkedHashMap<String,Object>();
        output.put("metric", metric);
        output.put("value", values.get("value"));
        output.put("observedAt", context.observedAt().toString());
        if (threshold != null) {
            BigDecimal limit = number(threshold);
            if (limit == null) return invalid();
            output.put("threshold", threshold);
            output.put("belowThreshold", value.compareTo(limit) < 0);
        }
        return VisionNodeResult.success(output);
    }

    private static BigDecimal number(Object input) {
        if (!(input instanceof Number number) || !Double.isFinite(number.doubleValue())) return null;
        var value = new BigDecimal(number.toString());
        return value.signum() < 0 || value.compareTo(BigDecimal.valueOf(255)) > 0 ? null : value;
    }

    static VisionNodeResult invalid() {
        return VisionNodeResult.failure(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID, "invalid image metric");
    }
}
