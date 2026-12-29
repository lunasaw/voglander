package io.github.lunasaw.voglander.service.vision.python;

import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VisionPythonPluginExecutorTest {
    private static final Instant NOW = Instant.parse("2026-12-29T08:00:00Z");
    private static final PythonWorkerTransport.PluginPin PIN = new PythonWorkerTransport.PluginPin(
        "lunasaw.yolo-person", "yolo-person-default", "1.0.0", "a".repeat(64), "py311-cpu", "person-model-v1", "b".repeat(64));
    private static final VisionNodeExecutionContext CONTEXT = new VisionNodeExecutionContext("task_1", "exec_1", 1,
        "frame_1", NOW, new VisionNodeExecutionContext.Source("device_1", "channel_1"),
        new VisionNodeExecutionContext.Orchestration("release_1", "c".repeat(64)), 1, Set.of("IMAGE_ASSET_READ"));

    @Test
    void executesOnlyTrustedPinAndStrictResult() {
        var transport = new FakeTransport(PythonWorkerTransport.PythonWorkerResponse.success(Map.of(
            "hasPerson", true, "confidence", 0.91, "imageAssetRef", "img_1", "observedAt", NOW.toString())));
        var executor = executor(transport);
        var result = executor.execute(CONTEXT, PIN, "img_1", grant(NOW.plusSeconds(20)), Map.of("confidenceMin", 0.65), Duration.ofSeconds(1));
        assertTrue(result.isSuccess());
        assertEquals(true, result.value("hasPerson"));
        assertEquals(1, transport.calls);
    }

    @Test
    void mapsExpiredGrantAndInvalidOutputWithoutNegativeDetection() {
        var output = PythonWorkerTransport.PythonWorkerResponse.success(Map.of("hasPerson", false));
        var executor = executor(new FakeTransport(output));
        var expired = executor.execute(CONTEXT, PIN, "img_1", grant(NOW.minusSeconds(1)), Map.of("confidenceMin", 0.65), Duration.ofSeconds(1));
        assertEquals(VisionStableErrorCode.VISION_GRANT_EXPIRED, expired.errorCode());
        var invalid = executor(new FakeTransport(output)).execute(CONTEXT, PIN, "img_1", grant(NOW.plusSeconds(20)),
            Map.of("confidenceMin", 0.65), Duration.ofSeconds(1));
        assertEquals(VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID, invalid.errorCode());
    }

    @Test
    void rejectsUnknownPinAndUnsafeParametersBeforeWorker() {
        var transport = new FakeTransport(PythonWorkerTransport.PythonWorkerResponse.success(Map.of()));
        var executor = executor(transport);
        var unknown = new PythonWorkerTransport.PluginPin(PIN.pluginId(), "other-instance", PIN.version(), PIN.bundleSha256(),
            PIN.profile(), PIN.modelAssetId(), PIN.modelAssetSha256());
        var result = executor.execute(CONTEXT, unknown, "img_1", grant(NOW.plusSeconds(20)), Map.of("command", "rm -rf"), Duration.ofSeconds(1));
        assertEquals(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID, result.errorCode());
        assertEquals(0, transport.calls);
    }

    private static VisionPythonPluginExecutor executor(FakeTransport transport) {
        var properties = new VisionPythonRuntimeProperties();
        properties.setEnabled(true);
        return new VisionPythonPluginExecutor(transport, new ReadySupervisor(), pin -> Optional.of(new TrustedPythonPluginCatalog.TrustedPlugin(PIN, "d".repeat(64))), properties,
            Clock.fixed(NOW, ZoneOffset.UTC));
    }
    private static ImageAccessGrant grant(Instant expires) { return new ImageAccessGrant("img_1", "grant_token_123456", expires, 1); }

    private static final class ReadySupervisor implements PythonRuntimeSupervisor {
        @Override public void start(PythonWorkerTransport.PluginPin plugin) { }
        @Override public boolean isReady(PythonWorkerTransport.PluginPin plugin) { return true; }
        @Override public void stop(PythonWorkerTransport.PluginPin plugin) { }
    }
    private static final class FakeTransport implements PythonWorkerTransport {
        private final PythonWorkerResponse response;
        private int calls;
        private FakeTransport(PythonWorkerResponse response) { this.response = response; }
        @Override public PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout) { calls++; return response; }
    }
}
