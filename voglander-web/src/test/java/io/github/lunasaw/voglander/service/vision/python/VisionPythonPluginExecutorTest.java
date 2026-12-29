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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    @Test
    void rejectsTaskOverridesWithValidPinAndNonNumericThresholdsBeforeWorker() {
        var transport = new FakeTransport(PythonWorkerTransport.PythonWorkerResponse.success(Map.of()));
        var executor = executor(transport);
        var grant = grant(NOW.plusSeconds(20));
        for (String field : List.of("plugin", "profile", "modelAsset", "input", "readGrant", "source",
            "orchestration", "fencingToken", "deadlineAt", "command", "secret", "path")) {
            var result = executor.execute(CONTEXT, PIN, "img_1", grant,
                Map.of("confidenceMin", 0.4, field, "untrusted"), Duration.ofSeconds(1));
            assertEquals(VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID, result.errorCode(), field);
        }
        for (Object threshold : List.of("0.65", false, -0.01, 1.01, Double.NaN, Double.POSITIVE_INFINITY)) {
            var result = executor.execute(CONTEXT, PIN, "img_1", grant,
                Map.of("confidenceMin", threshold), Duration.ofSeconds(1));
            assertEquals(VisionStableErrorCode.VISION_PLUGIN_INPUT_INVALID, result.errorCode());
        }
        var otherModel = new PythonWorkerTransport.PluginPin(PIN.pluginId(), PIN.pluginInstanceId(), PIN.version(),
            PIN.bundleSha256(), PIN.profile(), PIN.modelAssetId(), "f".repeat(64));
        var mismatch = executor.execute(CONTEXT, otherModel, "img_1", grant, Map.of(), Duration.ofSeconds(1));
        assertEquals(VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID, mismatch.errorCode());
        assertEquals(0, transport.calls);
    }

    @Test
    void mapsFailuresToStableCodesAndReleasesFrameForRetry() {
        var expected = Map.of(
            "GRANT_EXPIRED", VisionStableErrorCode.VISION_GRANT_EXPIRED,
            "ASSET_NOT_READY", VisionStableErrorCode.VISION_ASSET_NOT_READY,
            "ASSET_READ_FAILED", VisionStableErrorCode.VISION_ASSET_READ_FAILED,
            "OUTPUT_INVALID", VisionStableErrorCode.VISION_PLUGIN_OUTPUT_INVALID,
            "TIMEOUT", VisionStableErrorCode.VISION_PYTHON_WORKER_TIMEOUT,
            "PROTOCOL_INVALID", VisionStableErrorCode.VISION_PYTHON_PROTOCOL_INVALID,
            "PLUGIN_PIN_INVALID", VisionStableErrorCode.VISION_PLUGIN_PIN_INVALID,
            "INFERENCE_FAILED", VisionStableErrorCode.VISION_PYTHON_WORKER_UNAVAILABLE);
        expected.forEach((code, stable) -> {
            var transport = new FakeTransport(PythonWorkerTransport.PythonWorkerResponse.failure(code, "/private/secret"));
            var executor = executor(transport);
            for (int attempt = 0; attempt < 2; attempt++) {
                var result = executor.execute(CONTEXT, PIN, "img_1", grant(NOW.plusSeconds(20)), Map.of(), Duration.ofSeconds(1));
                assertEquals(stable, result.errorCode());
                assertEquals(stable.name(), result.diagnostic());
                assertTrue(result.output().isEmpty());
            }
            assertEquals(2, transport.calls);
        });
    }

    @Test
    void aWaitingClaimCannotStopTheCurrentPredictorOrSendItsJob() throws Exception {
        var active = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var supervisor = new ReadySupervisor();
        PythonWorkerTransport transport = (job, timeout) -> {
            assertEquals(CONTEXT.taskId(), job.context().taskId());
            active.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return success();
        };
        var executor = executor(transport, supervisor);
        var access = grant(NOW.plusSeconds(20));
        var first = new FutureTask<>(() -> executor.execute(CONTEXT, PIN, "img_1", access, Map.of(), Duration.ofSeconds(10)));
        new Thread(first, "vision-test-predictor").start();
        try {
            assertTrue(active.await(5, TimeUnit.SECONDS));
            var waiter = new VisionNodeExecutionContext("task_2", "exec_2", 1, "frame_2", NOW,
                CONTEXT.source(), CONTEXT.orchestration(), 1, CONTEXT.capabilities());
            var lost = new IllegalStateException("claim lost");
            assertSame(lost, assertThrows(IllegalStateException.class, () -> executor.execute(waiter, PIN,
                "img_1", access, Map.of(), Duration.ofSeconds(5), () -> { throw lost; })));
            assertEquals(1, supervisor.starts);
            assertEquals(0, supervisor.stops);
        } finally {
            release.countDown();
        }
        assertTrue(first.get(5, TimeUnit.SECONDS).isSuccess());
        assertEquals(0, supervisor.stops);
    }

    @Test
    void discardsALateSuccessWithoutInterruptingTheHandlerOrItsNextClaim() {
        var supervisor = new ReadySupervisor();
        var transport = new FakeTransport(success());
        var executor = executor(transport, supervisor);
        transport.beforeReply = () -> executor.cancel(CONTEXT.taskId(), CONTEXT.frameId());
        var result = executor.execute(CONTEXT, PIN, "img_1", grant(NOW.plusSeconds(20)), Map.of(), Duration.ofSeconds(1));
        assertEquals(VisionStableErrorCode.VISION_RUNTIME_REVOKED, result.errorCode());
        assertTrue(result.output().isEmpty());
        assertEquals(1, supervisor.stops);
        transport.beforeReply = () -> executor.cancel("task_2", CONTEXT.frameId());
        assertTrue(executor.execute(CONTEXT, PIN, "img_1", grant(NOW.plusSeconds(20)), Map.of(), Duration.ofSeconds(1)).isSuccess());
        assertEquals(1, supervisor.stops);
    }

    private static PythonWorkerTransport.PythonWorkerResponse success() {
        return PythonWorkerTransport.PythonWorkerResponse.success(Map.of("hasPerson", true, "confidence", 0.91,
            "imageAssetRef", "img_1", "observedAt", NOW.toString()));
    }

    private static VisionPythonPluginExecutor executor(FakeTransport transport) {
        return executor(transport, new ReadySupervisor());
    }

    private static VisionPythonPluginExecutor executor(PythonWorkerTransport transport, ReadySupervisor supervisor) {
        var properties = new VisionPythonRuntimeProperties();
        properties.setEnabled(true);
        return new VisionPythonPluginExecutor(transport, supervisor, pin -> Optional.of(new TrustedPythonPluginCatalog.TrustedPlugin(PIN, "d".repeat(64))), properties,
            Clock.fixed(NOW, ZoneOffset.UTC));
    }
    private static ImageAccessGrant grant(Instant expires) { return new ImageAccessGrant("img_1", "grant_token_123456", expires, 1); }

    private static final class ReadySupervisor implements PythonRuntimeSupervisor {
        private int starts;
        private int stops;
        @Override public void start(PythonWorkerTransport.PluginPin plugin) { starts++; }
        @Override public boolean isReady(PythonWorkerTransport.PluginPin plugin) { return true; }
        @Override public void stop(PythonWorkerTransport.PluginPin plugin) { stops++; }
    }
    private static final class FakeTransport implements PythonWorkerTransport {
        private final PythonWorkerResponse response;
        private int calls;
        private Runnable beforeReply = () -> { };
        private FakeTransport(PythonWorkerResponse response) { this.response = response; }
        @Override public PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout) {
            calls++;
            beforeReply.run();
            return response;
        }
    }
}
