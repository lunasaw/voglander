package io.github.lunasaw.voglander.service.vision.python;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionOrchestrationManager.Release;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.service.vision.runtime.VisionReleaseService;
import io.github.lunasaw.voglander.service.vision.runtime.VisionRuntimeException;

class ConfiguredTrustedPythonPluginCatalogTest {
    private static final String INSTANCE = "yolo-person-default";
    private static final String MPS = "py311-mps-yolo-pose";

    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"presence","revision":1,
         "displayName":"Presence","entryNode":"snap","exitNodes":["report"],
         "nodes":[{"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"},
                  {"id":"person","kind":"yolo.person","plugin":{"id":"lunasaw.yolo-person",
                  "version":"1.0.0","profile":"py311-mps-yolo-pose"}},{"id":"report","kind":"event.reporter"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
                  {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
                  {"from":"person","to":"report","fromPort":"result","toPort":"result"}]}
        """;

    @TempDir Path directory;

    @Test
    void returnsConfiguredHashPinnedPlugin() throws Exception {
        var properties = mpsProperties();
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);

        var result = catalog.findByInstanceId(INSTANCE).orElseThrow();
        assertEquals(MPS, result.pin().profile());
        assertEquals(properties.getBundleSha256(), result.pin().bundleSha256());
        assertEquals(properties.getModelAssetSha256(), result.pin().modelAssetSha256());
        assertEquals(properties.getManifestSha256(), result.manifestSha256());
        assertTrue(catalog.findByInstanceId("other").isEmpty());
    }

    @Test
    void rejectsMpsPinsWithoutLocalArtifacts() {
        var properties = cpuProperties();
        properties.setProfile(MPS);
        properties.setAccelerator("mps");
        assertUnavailable(properties);
    }

    @Test
    void requiresManifestPathEvenWithPinnedWorkerAndModel() throws Exception {
        var properties = mpsProperties();
        properties.setManifestPath(null);
        assertUnavailable(properties);
    }

    @Test
    void preservesCpuProtocolPinsWithoutLocalArtifacts() {
        var properties = cpuProperties();
        properties.setModelAssetId("person-model-v1");
        var result = new ConfiguredTrustedPythonPluginCatalog(properties).findByInstanceId(INSTANCE).orElseThrow();

        assertEquals("py311-cpu", result.pin().profile());
        assertEquals("person-model-v1", result.pin().modelAssetId());
        assertEquals("a".repeat(64), result.pin().modelAssetSha256());
        assertEquals("c".repeat(64), result.manifestSha256());
    }

    @Test
    void rejectsIncompleteOrUnsafePin() {
        var properties = cpuProperties();
        properties.setModelAssetSha256("../model");
        assertUnavailable(properties);
    }

    @Test
    void rejectsProfileAcceleratorMismatchInEitherDirection() throws Exception {
        var cpu = cpuProperties();
        cpu.setAccelerator("mps");
        assertUnavailable(cpu);
        var mps = mpsProperties();
        mps.setAccelerator("cpu");
        assertUnavailable(mps);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "version", "instance", "asset", "command", "bundleSha256", "modelAssetSha256"})
    void rejectsUntrustedConfigurationEvenWithMatchingManifest(String field) throws Exception {
        var properties = mpsProperties();
        switch (field) {
            case "id" -> properties.setPluginId("other.plugin");
            case "version" -> properties.setPluginVersion("2.0.0");
            case "instance" -> properties.setPluginInstanceId("other-instance");
            case "asset" -> properties.setModelAssetId("other-model");
            case "command" -> properties.setWorkerCommand(List.of("/usr/bin/python3", "-c", "pass"));
            case "bundleSha256" -> properties.setBundleSha256("0".repeat(64));
            case "modelAssetSha256" -> properties.setModelAssetSha256("0".repeat(64));
            default -> throw new AssertionError(field);
        }
        writeManifest(properties, declaration(properties).toJSONString());
        assertUnavailable(properties);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "version", "profile", "bundleSha256", "modelAssetSha256", "command", "url"})
    void rejectsMisboundOrExtraManifestFieldsEvenWithCorrectDigest(String field) throws Exception {
        var properties = mpsProperties();
        var manifest = declaration(properties);
        manifest.put(field, "url".equals(field) ? "https://example.invalid/model.pt" : "unexpected");
        writeManifest(properties, manifest.toJSONString());
        assertUnavailable(properties);
    }

    @Test
    void rejectsAmbiguousOrMalformedManifest() throws Exception {
        var properties = mpsProperties();
        var json = declaration(properties).toJSONString();
        for (String text : List.of("not-json", json + "{}", "{\"id\":null," + json.substring(1),
            "{\"id\":\"other\"," + json.substring(1))) {
            writeManifest(properties, text);
            assertUnavailable(properties);
        }
    }

    @Test
    void verifiesManifestBytesWithoutNormalizingJson() throws Exception {
        var properties = mpsProperties();
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        String json = declaration(properties).toJSONString();
        Files.writeString(Path.of(properties.getManifestPath()), json + "\n");
        assertTrue(catalog.findByInstanceId(INSTANCE).isEmpty());
        writeManifest(properties, json + "\n");
        assertTrue(new ConfiguredTrustedPythonPluginCatalog(properties).findByInstanceId(INSTANCE).isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"realtime_worker.py", "yolo26n-pose.pt", "plugin.json"})
    void rechecksDisappearanceReplacementAndSymlinkAfterSuccessfulLookup(String name) throws Exception {
        var properties = mpsProperties();
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        var file = directory.resolve(name);
        var original = directory.resolve("original");
        assertTrue(catalog.findByInstanceId(INSTANCE).isPresent());

        Files.move(file, original);
        assertTrue(catalog.findByInstanceId(INSTANCE).isEmpty());
        Files.createSymbolicLink(file, original);
        assertTrue(catalog.findByInstanceId(INSTANCE).isEmpty());
        Files.delete(file);
        Files.writeString(file, "replacement");
        assertTrue(catalog.findByInstanceId(INSTANCE).isEmpty());
        Files.move(original, file, StandardCopyOption.REPLACE_EXISTING);
        assertTrue(catalog.findByInstanceId(INSTANCE).isPresent());
    }

    @Test
    void rejectsInPlaceModelRewriteEvenIfSizeAndMtimeAreRestored() throws Exception {
        var properties = mpsProperties();
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        var model = Path.of(properties.getModelPath());
        var modified = Files.getLastModifiedTime(model);
        assertTrue(catalog.findByInstanceId(INSTANCE).isPresent());
        assertTrue(catalog.findByInstanceId(INSTANCE).isPresent());

        Files.writeString(model, "other");
        Files.setLastModifiedTime(model, modified);
        assertTrue(catalog.findByInstanceId(INSTANCE).isEmpty());
    }

    @Test
    void rejectsInvalidLocalPathsAndLinkedDirectories() throws Exception {
        var properties = mpsProperties();
        var model = Path.of(properties.getModelPath());
        var linked = Files.createSymbolicLink(directory.resolve("linked"), directory);
        var wrongType = Files.copy(model, directory.resolve("model.bin"));
        for (String path : List.of("", "model.pt", "https://example.invalid/model.pt", "bad\0name.pt",
            directory.toString(), linked.resolve(model.getFileName()).toString(), wrongType.toString(),
            directory.resolve("./yolo26n-pose.pt").toString())) {
            properties.setModelPath(path);
            assertUnavailable(properties);
        }
    }

    @Test
    void refusesPublicationBeforePersistenceWhenWorkerChanges() throws Exception {
        var properties = mpsProperties();
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        var manager = mock(VisionOrchestrationManager.class);
        var releases = new VisionReleaseService(manager, Optional.of(catalog));
        assertTrue(catalog.findByInstanceId(INSTANCE).isPresent());
        Files.writeString(Path.of(properties.getWorkerScript()), "# replaced");
        var failure = assertThrows(VisionRuntimeException.class, () -> releases.publish(17, 0, GRAPH));
        assertEquals(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID, failure.code());
        verifyNoInteractions(manager);
    }

    @Test
    void revalidatesPublishedReleaseWhenModelDisappears() throws Exception {
        var properties = mpsProperties();
        var manager = mock(VisionOrchestrationManager.class);
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        var releases = new VisionReleaseService(manager, Optional.of(catalog));
        var plan = new OrchestrationCompiler().compile(GRAPH);
        var release = new Release("17", "presence", "release-1", 1, plan.normalizedGraphJson(),
            plan.graphSha256(), plan.planJson(), plan.planSha256());
        when(manager.published(release.releaseId())).thenReturn(release);
        when(manager.matches(any())).thenReturn(true);
        var resolved = releases.resolve(release.releaseId(), release.graphSha256(), release.planSha256());
        assertEquals(plan.planJson(), resolved.planJson());

        Files.delete(Path.of(properties.getModelPath()));
        var failure = assertThrows(VisionRuntimeException.class,
            () -> releases.resolve(release.releaseId(), release.graphSha256(), release.planSha256()));
        assertEquals(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID, failure.code());
    }

    private static void assertUnavailable(VisionPythonRuntimeProperties properties) {
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        assertTrue(catalog.findByInstanceId(properties.getPluginInstanceId()).isEmpty());
    }

    private static VisionPythonRuntimeProperties cpuProperties() {
        var properties = new VisionPythonRuntimeProperties();
        properties.setEnabled(true);
        properties.setBundleSha256("b".repeat(64));
        properties.setModelAssetSha256("a".repeat(64));
        properties.setManifestSha256("c".repeat(64));
        return properties;
    }

    private VisionPythonRuntimeProperties mpsProperties() throws Exception {
        var properties = new VisionPythonRuntimeProperties();
        properties.setEnabled(true);
        properties.setProfile(MPS);
        properties.setAccelerator("mps");
        var script = Files.writeString(directory.resolve("realtime_worker.py"), "# test worker");
        var model = Files.writeString(directory.resolve("yolo26n-pose.pt"), "model");
        properties.setWorkerScript(script.toString());
        properties.setBundleSha256(sha256(script));
        properties.setModelPath(model.toString());
        properties.setModelAssetSha256(sha256(model));
        writeManifest(properties, declaration(properties).toJSONString());
        return properties;
    }

    private static JSONObject declaration(VisionPythonRuntimeProperties properties) {
        return JSONObject.of("id", properties.getPluginId(), "version", properties.getPluginVersion(),
            "profile", properties.getProfile(), "bundleSha256", properties.getBundleSha256(),
            "modelAssetSha256", properties.getModelAssetSha256());
    }

    private void writeManifest(VisionPythonRuntimeProperties properties, String text) throws Exception {
        var manifest = Files.writeString(directory.resolve("plugin.json"), text);
        properties.setManifestPath(manifest.toString());
        properties.setManifestSha256(sha256(manifest));
    }

    private static String sha256(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
}
