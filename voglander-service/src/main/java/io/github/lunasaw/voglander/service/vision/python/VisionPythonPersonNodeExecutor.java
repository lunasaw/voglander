package io.github.lunasaw.voglander.service.vision.python;

import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.PythonPluginExecutor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;

/** Bridges the yolo.person graph node to the controlled Python executor. */
@Component
@ConditionalOnProperty(name = {"voglander.vision-runtime.enabled", "voglander.vision-runtime.python.enabled"},
    havingValue = "true")
public final class VisionPythonPersonNodeExecutor implements VisionNodeExecutor {
    private final PythonPluginExecutor executor;
    private final Optional<TrustedPythonPluginCatalog> catalog;
    private final VisionPythonRuntimeProperties properties;

    public VisionPythonPersonNodeExecutor(PythonPluginExecutor executor,
        ObjectProvider<TrustedPythonPluginCatalog> catalog, VisionPythonRuntimeProperties properties) {
        this.executor = executor;
        this.catalog = Optional.ofNullable(catalog.getIfAvailable());
        this.properties = properties;
    }

    @Override public String kind() { return "yolo.person"; }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
        return execute(context, input, () -> { });
    }

    @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input, Runnable checkActive) {
        Object ref = input.values().get("imageAssetRef");
        Object grant = input.values().get("grant");
        if (!(ref instanceof String imageAssetRef) || !(grant instanceof ImageAccessGrant accessGrant)) {
            return VisionNodeResult.failure(VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID,
                "yolo.person requires a controlled image grant");
        }
        PythonWorkerTransport.PluginPin pin = catalog.flatMap(value -> value.findByInstanceId("yolo-person-default"))
            .map(TrustedPythonPluginCatalog.TrustedPlugin::pin).orElse(null);
        if (pin == null) return VisionNodeResult.failure(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID,
            "trusted yolo.person pin is unavailable");
        Map<String, Object> params = input.config().isEmpty() ? Map.of("confidenceMin", 0.65d) : input.config();
        return executor.execute(context, pin, imageAssetRef, accessGrant, params, properties.getJobTimeout(), checkActive);
    }
}
