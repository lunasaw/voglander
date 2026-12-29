package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Supplies the one locally configured, hash-pinned Python plugin to the Runtime.
 *
 * <p>The values are application configuration and never come from a task payload. An incomplete
 * or malformed pin produces an empty catalog so the node fails closed with a stable pin error.</p>
 */
@Service
@ConditionalOnProperty(name = {"voglander.vision-runtime.enabled", "voglander.vision-runtime.python.enabled"},
    havingValue = "true")
public final class ConfiguredTrustedPythonPluginCatalog implements TrustedPythonPluginCatalog {
    private static final Pattern SAFE_VALUE = Pattern.compile("[A-Za-z0-9_.-]{1,128}");
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    private final Optional<TrustedPlugin> plugin;

    public ConfiguredTrustedPythonPluginCatalog(VisionPythonRuntimeProperties properties) {
        this.plugin = build(properties);
    }

    @Override
    public Optional<TrustedPlugin> findByInstanceId(String pluginInstanceId) {
        return plugin.filter(value -> value.pin().pluginInstanceId().equals(pluginInstanceId));
    }

    private static Optional<TrustedPlugin> build(VisionPythonRuntimeProperties properties) {
        if (properties == null || !safe(properties.getPluginId()) || !safe(properties.getPluginInstanceId())
            || !safe(properties.getPluginVersion()) || !safe(properties.getModelAssetId())
            || !sha(properties.getBundleSha256()) || !sha(properties.getModelAssetSha256())
            || !sha(properties.getManifestSha256()) || properties.getProfile().isBlank()) {
            return Optional.empty();
        }
        var pin = new PythonWorkerTransport.PluginPin(properties.getPluginId(), properties.getPluginInstanceId(),
            properties.getPluginVersion(), properties.getBundleSha256(), properties.getProfile(),
            properties.getModelAssetId(), properties.getModelAssetSha256());
        return Optional.of(new TrustedPlugin(pin, properties.getManifestSha256()));
    }

    private static boolean safe(String value) {
        return value != null && SAFE_VALUE.matcher(value).matches();
    }

    private static boolean sha(String value) {
        return value != null && SHA256.matcher(value).matches();
    }
}
