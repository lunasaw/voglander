package io.github.lunasaw.voglander.service.vision.runtime.node;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.intergration.wrapper.image.config.ImageProperties;

@Component
@ConditionalOnProperty(name = "voglander.vision-runtime.enabled", havingValue = "true")
public final class VisionBrightnessNodeExecutor extends VisionImageMetricNodeExecutor {
    public VisionBrightnessNodeExecutor(AssetReadClient assets, ImageProperties properties) {
        super(assets, properties, "brightness");
    }
}
