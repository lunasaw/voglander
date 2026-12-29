package io.github.lunasaw.voglander.service.vision.python;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ConfiguredTrustedPythonPluginCatalogTest {

    @Test
    void returnsConfiguredHashPinnedPlugin() {
        VisionPythonRuntimeProperties properties = validProperties();
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);

        var result = catalog.findByInstanceId("yolo-person-default");
        assertTrue(result.isPresent());
        assertEquals("py311-mps-yolo-pose", result.get().pin().profile());
        assertEquals("a".repeat(64), result.get().pin().modelAssetSha256());
        assertEquals("c".repeat(64), result.get().manifestSha256());
        assertTrue(catalog.findByInstanceId("other").isEmpty());
    }

    @Test
    void rejectsIncompleteOrUnsafePin() {
        VisionPythonRuntimeProperties properties = validProperties();
        properties.setModelAssetSha256("../model");
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        assertTrue(catalog.findByInstanceId("yolo-person-default").isEmpty());
    }

    private static VisionPythonRuntimeProperties validProperties() {
        VisionPythonRuntimeProperties properties = new VisionPythonRuntimeProperties();
        properties.setEnabled(true);
        properties.setProfile("py311-mps-yolo-pose");
        properties.setPluginId("lunasaw.yolo-person");
        properties.setPluginInstanceId("yolo-person-default");
        properties.setPluginVersion("1.0.0");
        properties.setBundleSha256("b".repeat(64));
        properties.setModelAssetId("yolo26n-pose");
        properties.setModelAssetSha256("a".repeat(64));
        properties.setManifestSha256("c".repeat(64));
        return properties;
    }
}
