package io.github.lunasaw.voglander.service.vision.runtime;

import static io.github.lunasaw.voglander.service.vision.runtime.VisionPluginOperations.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.client.vision.VisionNodeInput;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.image.ImageAssetSourceDTO;
import io.github.lunasaw.voglander.service.vision.orchestration.CompiledExecutionPlan;
import io.github.lunasaw.voglander.service.vision.orchestration.NodeKind;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationGraph;
import io.github.lunasaw.voglander.service.vision.python.ConfiguredTrustedPythonPluginCatalog;
import io.github.lunasaw.voglander.service.vision.python.LocalPythonRuntimeSupervisor;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPersonNodeExecutor;
import io.github.lunasaw.voglander.client.vision.PythonRuntimeSupervisor;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerJob;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerResponse;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.client.vision.VisionNodeResult;
import io.github.lunasaw.voglander.manager.manager.ImageAssetManager;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog.TrustedPlugin;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPluginExecutor;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonRuntimeProperties;
import io.github.lunasaw.voglander.web.api.runtime.SharedApifox;

class VisionPluginOperationsTest {
    private static final String INSTANCE = "yolo-person-default";
    private static final String IMPACT = "two-active-tasks";
    private static final Instant NOW = Instant.parse("2027-01-01T00:00:00Z");
    private static final PluginPin PIN = new PluginPin("lunasaw.yolo-person", INSTANCE, "1.0.0",
        "a".repeat(64), "py311-cpu", "person-model", "b".repeat(64));
    private static final TrustedPlugin TRUSTED = new TrustedPlugin(PIN, "c".repeat(64));
    private static final Guard AUTHORIZED = (binding, command, target) -> assertEquals(TRUSTED, binding);
    private final TestClock clock = new TestClock();
    private final ImageAssetManager assets = mock(ImageAssetManager.class);
    private final ProcessStub process = new ProcessStub();
    private final VisionPythonPluginExecutor python = executor(process);
    private final VisionPluginOperations operations = new VisionPluginOperations(python, assets, clock);

    private VisionPythonPluginExecutor executor(PythonWorkerTransport transport) {
        var properties = new VisionPythonRuntimeProperties();
        properties.setEnabled(true);
        return new VisionPythonPluginExecutor(transport, process,
            id -> Optional.of(TRUSTED).filter(p -> INSTANCE.equals(id)), properties, clock);
    }

    private static final String SYNTHETIC_MODEL = "synthetic model";

    private static VisionPythonRuntimeProperties localSettings(Path directory) throws Exception {
        var settings = new VisionPythonRuntimeProperties();
        settings.setEnabled(true);
        var ownerOnly = PosixFilePermissions.fromString("rwx------");
        Files.setPosixFilePermissions(directory, ownerOnly);
        settings.setSocket(directory.resolve("worker.sock").toString());
        var executable = Files.writeString(directory.resolve("python"), "# synthetic interpreter");
        settings.setPythonExecutable(Files.setPosixFilePermissions(executable, ownerOnly).toString());
        var script = Path.of("..", "plugins", "vision-runtime", "realtime_worker.py").toAbsolutePath().normalize();
        settings.setWorkerScript(script.toString());
        settings.setBundleSha256(sha256(Files.readAllBytes(script)));
        settings.setModelAssetId(PIN.modelAssetId());
        settings.setModelAssetSha256(sha256(SYNTHETIC_MODEL.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        settings.setManifestSha256(TRUSTED.manifestSha256());
        return settings;
    }

    private static String sha256(byte[] contents) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(contents));
    }

    private VisionPluginOperations localOperations(VisionPythonRuntimeProperties settings) {
        var catalog = new ConfiguredTrustedPythonPluginCatalog(settings);
        // The legacy CPU protocol entry remains addressable, independently of designer availability.
        var legacy = catalog.findByInstanceId(INSTANCE).orElseThrow();
        assertEquals(settings.getModelAssetSha256(), legacy.pin().modelAssetSha256());
        var local = new VisionPythonPluginExecutor(process, new LocalPythonRuntimeSupervisor(settings),
            catalog, settings, clock);
        return new VisionPluginOperations(local, assets, clock);
    }

    private static List<String> explicitCommand(VisionPythonRuntimeProperties settings, Path model) {
        return List.of(settings.getPythonExecutable(), settings.getWorkerScript(), "--socket", settings.getSocket(),
            "--model-path", model.toString(), "--expected-bundle-sha256", settings.getBundleSha256(),
            "--expected-model-asset-id", settings.getModelAssetId(),
            "--expected-model-asset-sha256", settings.getModelAssetSha256());
    }

    @Test
    void bundledCpuScriptRequiresAModelForTheDesigner(@TempDir Path directory) throws Exception {
        var settings = localSettings(directory);
        var local = localOperations(settings);
        var pin = new ConfiguredTrustedPythonPluginCatalog(settings).findByInstanceId(INSTANCE).orElseThrow();
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertEquals("UNAVAILABLE", local.worker(pin).state());
        assertTrue(local.worker(pin).actions().isEmpty());
        assertThrows(Rejected.class, () -> local.control(pin, command(Action.START, null),
            (binding, command, target) -> fail()));
        var model = directory.resolve("synthetic.pt");
        settings.setModelPath(model.toString());
        assertTrue(local.trusted(INSTANCE).isEmpty());
        Files.writeString(model, SYNTHETIC_MODEL);
        assertEquals(pin, local.trusted(INSTANCE).orElseThrow());
        assertEquals(sample("flowInstanceIdle").required("state").asText(), local.worker(pin).state());
        var explicit = new ArrayList<>(explicitCommand(settings, model));
        explicit.set(4, "--model-path=" + model);
        explicit.remove(5);
        settings.setWorkerCommand(explicit);
        assertEquals(pin, local.trusted(INSTANCE).orElseThrow());
        explicit.add("--fixture");
        settings.setWorkerCommand(explicit);
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertTrue(process.jobs.isEmpty());
    }

    @Test
    void bundledCpuModelRechecksRewritesAndReplacementsEvenWithRestoredMtime(@TempDir Path directory) throws Exception {
        var settings = localSettings(directory);
        var model = Files.writeString(directory.resolve("synthetic.pt"), SYNTHETIC_MODEL);
        settings.setModelPath(model.toString());
        var local = localOperations(settings);
        var pin = local.trusted(INSTANCE).orElseThrow();
        assertEquals(pin, local.trusted(INSTANCE).orElseThrow());
        var mtime = Files.getLastModifiedTime(model);
        Files.writeString(model, "different model");
        Files.setLastModifiedTime(model, mtime);
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertTrue(local.worker(pin).actions().isEmpty());
        Files.writeString(model, SYNTHETIC_MODEL);
        assertEquals(pin, local.trusted(INSTANCE).orElseThrow());
        var replacement = Files.writeString(directory.resolve("replacement.pt"), "different model");
        Files.setLastModifiedTime(replacement, mtime);
        Files.move(replacement, model, StandardCopyOption.REPLACE_EXISTING);
        assertTrue(local.trusted(INSTANCE).isEmpty());
        Files.delete(model);
        Files.createSymbolicLink(model, Files.writeString(replacement, SYNTHETIC_MODEL));
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertTrue(process.jobs.isEmpty());
    }

    @Test
    void explicitBundledCommandChecksItsOwnModelAndArgumentLimit(@TempDir Path directory) throws Exception {
        var settings = localSettings(directory);
        var copy = Files.copy(Path.of(settings.getWorkerScript()), directory.resolve("realtime_worker.py"));
        settings.setWorkerScript(copy.toString());
        var model = Files.writeString(directory.resolve("synthetic.pt"), SYNTHETIC_MODEL);
        var other = Files.writeString(directory.resolve("other.pt"), "different model");
        settings.setModelPath(other.toString());
        var command = explicitCommand(settings, model);
        settings.setWorkerCommand(command);
        var local = localOperations(settings);
        assertEquals(12, command.size());
        assertTrue(local.trusted(INSTANCE).isPresent());
        var oversized = new ArrayList<>(command);
        oversized.addAll(1, List.of("-I", "-B"));
        settings.setWorkerCommand(oversized);
        assertTrue(local.trusted(INSTANCE).isEmpty());
        settings.setModelPath(model.toString());
        settings.setWorkerCommand(explicitCommand(settings, other));
        assertTrue(local.trusted(INSTANCE).isEmpty());
        settings.setWorkerCommand(command);
        assertTrue(local.trusted(INSTANCE).isPresent());
        Files.writeString(copy, "# replaced worker at the same configured path");
        assertTrue(local.trusted(INSTANCE).isEmpty());
        Files.delete(copy);
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertTrue(process.jobs.isEmpty());
    }

    @Test
    void unusableLocalExecutableScriptAndCommandAreRejectedBeforeLaunch(@TempDir Path directory) throws Exception {
        var settings = localSettings(directory);
        settings.setModelPath(Files.writeString(directory.resolve("synthetic.pt"), SYNTHETIC_MODEL).toString());
        var script = settings.getWorkerScript();
        var local = localOperations(settings);
        assertTrue(local.trusted(INSTANCE).isPresent());
        settings.setWorkerScript(directory.resolve("realtime_worker.py").toString());
        assertTrue(local.trusted(INSTANCE).isEmpty());
        settings.setWorkerScript(script);
        var interpreter = settings.getPythonExecutable();
        var socket = settings.getSocket();
        settings.setSocket(directory.resolve("absent").resolve("worker.sock").toString());
        assertTrue(local.trusted(INSTANCE).isEmpty());
        settings.setSocket(socket);
        for (var command : List.of(List.of(interpreter), List.of(interpreter, " "), List.of(interpreter, "--input=bad\0name"),
            List.of(interpreter, "x".repeat(513)), List.of("relative", "--detect"),
            List.of(directory.resolve("missing").toString(), "--detect"))) {
            settings.setWorkerCommand(command);
            assertTrue(local.trusted(INSTANCE).isEmpty());
        }
        settings.setWorkerCommand(List.of());
        Files.setPosixFilePermissions(Path.of(interpreter), PosixFilePermissions.fromString("rw-------"));
        assertTrue(local.trusted(INSTANCE).isEmpty());
        Files.delete(Path.of(interpreter));
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertTrue(process.jobs.isEmpty());
    }

    @Test
    void explicitFixtureAndModelFreeOverridesCannotAdvertiseDetection(@TempDir Path directory) throws Exception {
        var settings = localSettings(directory);
        settings.setWorkerCommand(List.of(settings.getPythonExecutable(), "-I", settings.getWorkerScript(),
            "--socket", settings.getSocket(), "--fixture"));
        var local = localOperations(settings);
        assertTrue(local.trusted(INSTANCE).isEmpty());
        settings.setWorkerCommand(List.of(settings.getPythonExecutable(), settings.getWorkerScript(),
            "--socket", settings.getSocket()));
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertTrue(process.jobs.isEmpty());
    }

    @Test
    void trustedCustomCpuCommandsScriptsAndInjectedSupervisorsKeepTheirOwnModelContract(@TempDir Path directory)
        throws Exception {
        var settings = localSettings(directory);
        var custom = Files.writeString(directory.resolve("realtime_worker.py"), "# independent detector");
        var executable = Files.copy(Path.of(settings.getPythonExecutable()), directory.resolve("custom"),
            StandardCopyOption.COPY_ATTRIBUTES);
        settings.setBundleSha256(sha256(Files.readAllBytes(custom)));
        settings.setWorkerCommand(List.of(executable.toString(), "--detect"));
        var local = localOperations(settings);
        assertTrue(local.trusted(INSTANCE).isPresent());
        settings.setWorkerCommand(List.of(executable.toString(), "--metadata", settings.getWorkerScript()));
        assertTrue(local.trusted(INSTANCE).isPresent());
        settings.setWorkerScript(custom.toString());
        settings.setWorkerCommand(List.of());
        assertTrue(local.trusted(INSTANCE).isPresent());
        settings.setSocket("");
        assertTrue(local.trusted(INSTANCE).isEmpty());
        assertEquals(TRUSTED, operations.trusted(INSTANCE).orElseThrow());
    }

    private static JsonNode sample(String name) throws Exception {
        boolean write = name.startsWith("flowOperation");
        String path = name.startsWith("flowDetail") ? "tasks/{taskId}" : "instances/{instanceId}";
        var response = SharedApifox.response("page:VisionPlugins:" + name, write ? "POST" : "GET",
            "/api/v1/vision/plugin-flows/" + path + (write ? "/control" : ""));
        return new ObjectMapper().readTree(response.body()).required("data");
    }

    private Command command(Action action, String retryOf) {
        return new Command(1, UUID.randomUUID().toString(), action, revision(operations.worker(TRUSTED), IMPACT),
            IMPACT, retryOf, true);
    }

    private Result submit(Action action, String retryOf) {
        return operations.control(TRUSTED, command(action, retryOf), AUTHORIZED);
    }

    private static VisionNodeExecutionContext context(String frame) {
        return new VisionNodeExecutionContext("task_1", "exec_1", 1, frame, NOW,
            new VisionNodeExecutionContext.Source("device_1", "channel_1"),
            new VisionNodeExecutionContext.Orchestration("release_1", "d".repeat(64)), 1, Set.of());
    }

    private static ImageAccessGrant grant() {
        return new ImageAccessGrant("image_1", "grant_" + UUID.randomUUID(), NOW.plusSeconds(40), 1);
    }

    private VisionNodeResult infer(String frame) {
        return python.execute(context(frame), PIN, "image_1", grant(), Map.of(), Duration.ofSeconds(1));
    }

    @Test
    void lifecycleReadbackAndManualStopFenceEveryInference() throws Exception {
        assertEquals(sample("flowInstanceIdle").required("state").asText(), operations.worker(TRUSTED).state());
        var first = submit(Action.START, null);
        assertTrue(first.worker().ready());
        var restarted = submit(Action.RESTART, null);
        assertEquals(first.worker().generation() + 1, restarted.worker().generation());
        assertEquals(List.of("start", "stop", "start"), process.changes);
        var stop = command(Action.STOP, null);
        var stopped = operations.control(TRUSTED, stop, AUTHORIZED);
        assertEquals(sample("flowInstanceStopped").required("state").asText(), stopped.worker().state());
        assertEquals(stopped, operations.control(TRUSTED, stop, AUTHORIZED));
        assertEquals(stopped, operations.result(1, INSTANCE, stop.requestId()).orElseThrow());
        assertTrue(operations.result(2, INSTANCE, stop.requestId()).isEmpty());
        assertFalse(infer("frame_2").success());
        assertFalse(infer("frame_3").success());
        assertEquals(List.of("start", "stop", "start", "stop"), process.changes);
        assertTrue(process.jobs.isEmpty());
        assertTrue(submit(Action.START, null).worker().ready());
        assertTrue(infer("frame_4").success());
        assertEquals(1, process.jobs.size());
    }

    @Test
    void failedRestartCanOnlyBeRetriedByItsOutstandingOperation() throws Exception {
        submit(Action.START, null);
        process.canStart = false;
        var failure = submit(Action.RESTART, null);
        var expected = sample("flowOperationFailed").required("operation");
        assertEquals(expected.required("state").asText(), failure.operation().state());
        assertEquals(expected.required("errorCode").asText(), failure.operation().errorCode());
        assertTrue(failure.operation().retryable());
        assertFalse(failure.worker().ready());
        process.canStart = true;
        var retry = submit(Action.RETRY, failure.operation().operationId());
        assertEquals(sample("flowOperationRetry").requiredAt("/operation/state").asText(), retry.operation().state());
        assertEquals(failure.operation().operationId(), retry.operation().retryOf());
        assertTrue(retry.worker().ready());
        assertFalse(retry.worker().operations().get(1).retryable());
        assertEquals(409, assertThrows(Rejected.class,
            () -> submit(Action.RETRY, failure.operation().operationId())).status());
        assertEquals(List.of("start", "stop", "start", "start"), process.changes);
    }

    private static OrchestrationGraph.Node node(String id, NodeKind kind) {
        return new OrchestrationGraph.Node(id, kind, null, null);
    }

    private static VisionNodeExecutor builtin(NodeKind kind, Map<String, Object> output) {
        return new VisionNodeExecutor() {
            @Override public String kind() { return kind.wireName(); }
            @Override public VisionNodeResult execute(VisionNodeExecutionContext context, VisionNodeInput input) {
                return VisionNodeResult.success(output);
            }
        };
    }

    private static final List<OrchestrationGraph.Node> NODES = List.of(node("source", NodeKind.ZLM_GET_SNAP),
        node("store", NodeKind.IMAGE_ASSET_STORE), node("yolo", NodeKind.YOLO_PERSON),
        node("confidence", NodeKind.PERSON_CONFIDENCE), node("event", NodeKind.EVENT_REPORTER));
    private static final CompiledExecutionPlan PLAN = new CompiledExecutionPlan("test_chain", "d".repeat(64),
        "e".repeat(64), "", "", NODES, List.of());

    private VisionPipelineFrameRuntime runtime(ImageAccessGrant access) {
        var providers = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
        providers.registerSingleton("catalog", (TrustedPythonPluginCatalog) id -> Optional.of(TRUSTED));
        var detector = new VisionPythonPersonNodeExecutor(python,
            providers.getBeanProvider(TrustedPythonPluginCatalog.class), new VisionPythonRuntimeProperties());
        return new VisionPipelineFrameRuntime(List.of(builtin(NodeKind.ZLM_GET_SNAP, Map.of()),
            builtin(NodeKind.IMAGE_ASSET_STORE, Map.of("grant", access, "imageAssetRef", "image_1")),
            detector, builtin(NodeKind.PERSON_CONFIDENCE, Map.of()), builtin(NodeKind.EVENT_REPORTER, Map.of())), operations);
    }

    private ImageAssetDTO allowAsset() {
        var asset = new ImageAssetDTO();
        asset.setAssetId("image_1");
        asset.setOwnerId("task_1");
        asset.setOwnerType("VISION_PIPELINE");
        asset.setStatus("AVAILABLE");
        asset.setChecksum("a".repeat(64));
        asset.setExpiresAt(LocalDateTime.ofInstant(NOW.plusSeconds(300), ZoneId.systemDefault()));
        var source = new ImageAssetSourceDTO();
        source.setAssetId("image_1");
        source.setSourceType("VISION_FRAME");
        source.setSourceTaskId("task_1");
        source.setSourceEntityId("frame_1");
        source.setSourceMetadata(com.alibaba.fastjson2.JSONObject.of("executionId", "exec_1",
            "deviceId", "device_1", "channelId", "channel_1", "fencingToken", 1));
        when(assets.getByAssetId("image_1")).thenReturn(asset);
        when(assets.getSourceByAssetId("image_1")).thenReturn(source);
        return asset;
    }

    private List<Call> calls() { return operations.history("task_1", "exec_1").calls(); }

    private Call failedFrame() {
        process.failures.add("WORKER_UNAVAILABLE");
        process.failures.add("TIMEOUT");
        try (var runtime = runtime(grant())) {
            var failure = assertThrows(VisionRuntimeException.class, () -> runtime.execute(PLAN, context("frame_1")));
            assertTrue(calls().stream().noneMatch(Call::retryable));
            operations.finishFrame("task_1", "exec_1", 1, "frame_1", failure.code().name());
        }
        return calls().get(3);
    }

    @Test
    void observesActualAttemptsAndRecomputesTheSameTrustedInputOnlyOnce() throws Exception {
        allowAsset();
        var failed = failedFrame();
        var expected = sample("flowDetailFailure").required("records");
        assertEquals(expected.size(), calls().size());
        for (int i = 0; i < expected.size(); i++) {
            var actual = calls().get(i);
            var row = expected.get(i);
            assertEquals(row.required("source").asText(), actual.origin());
            assertEquals(row.required("state").asText(), actual.state());
            assertEquals(row.required("retryable").asBoolean(), actual.retryable());
            assertEquals(row.path("errorCode").asText(null), actual.errorCode());
        }
        assertEquals(calls().get(2).runId(), failed.retryOf());
        assertTrue(operations.worker(TRUSTED).actions().contains(Action.RETRY));
        var retry = command(Action.RETRY, failed.runId());
        var result = operations.control(TRUSTED, retry, (binding, command, target) -> {
            assertEquals("task_1", target.taskId());
            assertEquals("exec_1", target.executionId());
            assertEquals("frame_1", target.frameId());
        });
        assertEquals(sample("flowOperationRecompute").requiredAt("/operation/state").asText(), result.operation().state());
        assertEquals(failed.runId(), result.call().retryOf());
        assertEquals("MANUAL", result.call().origin());
        assertEquals(3, process.jobs.size());
        assertEquals(process.jobs.get(1).context(), process.jobs.get(2).context());
        assertEquals(process.jobs.get(1).params(), process.jobs.get(2).params());
        assertNotEquals(process.jobs.get(1).grant().token(), process.jobs.get(2).grant().token());
        assertEquals(process.jobs.get(1).grant().expiresAt(), process.jobs.get(2).grant().expiresAt());
        assertEquals(7, calls().size());
        assertFalse(calls().get(3).retryable());
        assertEquals("FAILED", calls().get(3).state());
        assertEquals("FAILED", calls().get(6).frameState());
        assertFalse(calls().toString().contains("image_1"));
        assertFalse(calls().toString().contains("grant_"));
        assertEquals(result, operations.control(TRUSTED, retry, AUTHORIZED));
        assertThrows(Rejected.class, () -> submit(Action.RETRY, failed.runId()));
        assertEquals(3, process.jobs.size());
        assertTrue(operations.history("other_task", "exec_1").calls().isEmpty());
        assertTrue(operations.history("task_1", "previous").calls().isEmpty());
    }

    @Test
    void refusesRevokedLeaseChangedAssetOrStaleRevisionWithoutCallingTransport() {
        var asset = allowAsset();
        var failed = failedFrame();
        var cmd = command(Action.RETRY, failed.runId());
        assertThrows(SecurityException.class, () -> operations.control(TRUSTED, cmd,
            (binding, command, target) -> { throw new SecurityException(); }));
        asset.setOwnerId("other_task");
        assertThrows(Rejected.class, () -> operations.control(TRUSTED, cmd, AUTHORIZED));
        assertEquals(2, process.jobs.size());
        assertTrue(operations.worker(TRUSTED).operations().isEmpty());
    }

    @Test
    void recoveredAutoRetryNeverOpensManualRetryAndHistoryIsBounded() {
        process.failures.add("TIMEOUT");
        try (var runtime = runtime(grant())) {
            runtime.execute(PLAN, context("frame_1"));
            operations.finishFrame("task_1", "exec_1", 1, "frame_1", null);
            var first = calls().get(2);
            assertEquals("AUTO", calls().get(3).origin());
            assertEquals("SUCCEEDED", calls().get(3).state());
            assertThrows(Rejected.class, () -> submit(Action.RETRY, first.runId()));
            var c = context("frame_2");
            try (var reclaimed = runtime(new ImageAccessGrant("image_1", "grant_" + UUID.randomUUID(), NOW.plusSeconds(40), 2))) {
                reclaimed.execute(PLAN, new VisionNodeExecutionContext(c.taskId(), c.executionId(), 2, c.frameId(),
                    c.observedAt(), c.source(), c.orchestration(), 2, Set.of()));
            }
            assertEquals(Set.of(1, 2), calls().stream().map(Call::attempt).collect(java.util.stream.Collectors.toSet()));
            for (int i = 3; i <= 44; i++) runtime.execute(PLAN, context("frame_" + i));
            var history = operations.history("task_1", "exec_1");
            assertEquals(200, history.calls().size());
            assertTrue(history.truncated());
            assertTrue(history.calls().stream().noneMatch(call -> call.frameId().equals("frame_1")));
        }
    }

    @Test
    void staleImpactWrongPinAndMissingConfirmationCannotChangeTheWorker() {
        var original = command(Action.START, null);
        var changed = new Command(1, original.requestId(), Action.START, original.expectedRevision(), "changed-101st",
            null, true);
        assertEquals(409, assertThrows(Rejected.class, () -> operations.control(TRUSTED, changed, AUTHORIZED)).status());
        var unconfirmed = new Command(1, original.requestId(), Action.START, original.expectedRevision(), IMPACT,
            null, false);
        assertEquals(400, assertThrows(Rejected.class, () -> operations.control(TRUSTED, unconfirmed, AUTHORIZED)).status());
        assertThrows(Rejected.class, () -> operations.control(new TrustedPlugin(PIN, "0".repeat(64)), original, AUTHORIZED));
        assertThrows(SecurityException.class, () -> operations.control(TRUSTED, original,
            (binding, command, target) -> { throw new SecurityException(); }));
        assertTrue(process.changes.isEmpty());
        assertTrue(operations.worker(TRUSTED).operations().isEmpty());
        var result = operations.control(TRUSTED, original, AUTHORIZED);
        assertEquals(result, operations.control(TRUSTED, changed, AUTHORIZED));
        var conflict = new Command(1, original.requestId(), Action.STOP, original.expectedRevision(), IMPACT, null, true);
        assertThrows(Rejected.class, () -> operations.control(TRUSTED, conflict, AUTHORIZED));
        var old = command(Action.STOP, null);
        submit(Action.RESTART, null);
        assertThrows(Rejected.class, () -> operations.control(TRUSTED, old, AUTHORIZED));
        assertEquals(List.of("start", "stop", "start"), process.changes);
    }

    @Test
    void inFlightInferenceRejectsControlWithoutInterruptingThePredictor() throws Exception {
        var active = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var local = executor((job, timeout) -> {
            active.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return process.execute(job, timeout);
        });
        var ops = new VisionPluginOperations(local, assets, clock);
        var task = new FutureTask<>(() -> local.execute(context("busy"), PIN, "image_1", grant(),
            Map.of(), Duration.ofSeconds(5)));
        new Thread(task, "inference-guard-test").start();
        try {
            assertTrue(active.await(3, TimeUnit.SECONDS));
            assertTrue(ops.worker(TRUSTED).busy());
            assertEquals(409, assertThrows(Rejected.class,
                () -> ops.control(TRUSTED, command(Action.STOP, null), AUTHORIZED)).status());
            assertEquals(List.of("start"), process.changes);
        } finally {
            release.countDown();
        }
        assertTrue(task.get(3, TimeUnit.SECONDS).success());
        assertTrue(ops.worker(TRUSTED).ready());
    }

    @Test
    void inferenceAlreadyQueuedDuringStopCannotRelaunchTheWorker() throws Exception {
        submit(Action.START, null);
        var stopping = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var waiting = new CountDownLatch(1);
        process.onStop = () -> {
            stopping.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
        };
        var request = command(Action.STOP, null);
        var stop = new FutureTask<>(() -> operations.control(TRUSTED, request, AUTHORIZED));
        var frame = new FutureTask<>(() -> python.execute(context("queued"), PIN, "image_1", grant(),
            Map.of(), Duration.ofSeconds(5), waiting::countDown));
        new Thread(stop, "stop-predictor-test").start();
        try {
            assertTrue(stopping.await(3, TimeUnit.SECONDS));
            new Thread(frame, "queued-inference-test").start();
            assertTrue(waiting.await(3, TimeUnit.SECONDS));
            assertFalse(frame.isDone());
        } finally {
            release.countDown();
        }
        assertEquals("STOPPED", stop.get(3, TimeUnit.SECONDS).worker().state());
        var blocked = frame.get(3, TimeUnit.SECONDS);
        assertFalse(blocked.success());
        assertEquals("VISION_PYTHON_WORKER_UNAVAILABLE", blocked.errorCode().name());
        assertEquals(List.of("start", "stop"), process.changes);
        assertTrue(process.jobs.isEmpty());
    }

    @Test
    void recoveredWorkerInvalidatesFailedStartAndOperationsHaveAnIndependentLimit() {
        process.canStart = false;
        var failed = submit(Action.START, null);
        process.canStart = true;
        assertTrue(infer("sample").success());
        assertFalse(operations.worker(TRUSTED).operations().get(0).retryable());
        assertThrows(Rejected.class, () -> submit(Action.RETRY, failed.operation().operationId()));
        for (int i = 0; i < 33; i++) submit(Action.RESTART, null);
        assertEquals(32, operations.worker(TRUSTED).operations().size());
        assertTrue(operations.worker(TRUSTED).operations().stream().noneMatch(Operation::retryable));
        var fresh = new VisionPluginOperations(null, null, clock);
        assertTrue(fresh.trusted(INSTANCE).isEmpty());
        assertEquals("UNAVAILABLE", fresh.worker(TRUSTED).state());
        assertTrue(fresh.worker(TRUSTED).operations().isEmpty());
        assertTrue(fresh.history("task_1", "exec_1").calls().isEmpty());
    }

    @Test
    void expiryAtOriginalGrantBoundaryClosesBothRetrySurfaces() {
        allowAsset();
        var failure = failedFrame();
        var retry = command(Action.RETRY, failure.runId());
        clock.now = NOW.plusSeconds(40).minusMillis(1);
        assertTrue(calls().get(3).retryable());
        clock.now = NOW.plusSeconds(40);
        assertFalse(calls().get(3).retryable());
        assertFalse(operations.worker(TRUSTED).actions().contains(Action.RETRY));
        assertThrows(Rejected.class, () -> operations.control(TRUSTED, retry, AUTHORIZED));
        assertEquals(2, process.jobs.size());
    }

    @Test
    void changedChecksumRevokesTheOriginalFailureWithoutExecutingAgain() {
        var asset = allowAsset();
        var failure = failedFrame();
        asset.setChecksum("b".repeat(64));
        assertFalse(calls().get(3).retryable());
        assertFalse(operations.worker(TRUSTED).actions().contains(Action.RETRY));
        assertThrows(Rejected.class, () -> submit(Action.RETRY, failure.runId()));
        assertEquals(2, process.jobs.size());
    }

    @Test
    void recoveredAssetIsSkippedNotInventedAndRevocationNeverFakesACommit() {
        try (var runtime = runtime(grant())) {
            var control = new VisionPipelineFrameRuntime.FrameControl() {
                @Override public String readyAsset() { return "image_1"; }
            };
            runtime.execute(PLAN, context("frame_1"), control);
            assertEquals("SKIPPED", calls().get(0).state());
            assertEquals("SKIPPED", calls().get(1).state());
            assertTrue(calls().stream().allMatch(row -> row.frameState() == null));
            operations.finishFrame("task_1", "exec_1", 1, "frame_1", "VISION_FENCING_TOKEN_STALE");
            assertTrue(calls().stream().noneMatch(Call::retryable));
            assertEquals("FAILED", calls().get(4).frameState());
        }
    }

    @Test
    void startupTimeCannotExtendTheDeadlineOfAManualRetry() {
        allowAsset();
        var failed = failedFrame();
        clock.now = NOW.plusSeconds(35);
        process.onStart = () -> clock.now = NOW.plusSeconds(39);
        var retry = submit(Action.RETRY, failed.runId());
        assertEquals("SUCCEEDED", retry.operation().state());
        assertEquals(process.jobs.get(2).grant().expiresAt().toEpochMilli(), process.jobs.get(2).deadlineEpochMillis());
    }

    @Test
    void authorizationLostDuringStartupNeverSubmitsALateInference() {
        allowAsset();
        var failed = failedFrame();
        process.onStart = () -> clock.now = NOW.plusSeconds(40);
        var retry = submit(Action.RETRY, failed.runId());
        assertEquals("FAILED", retry.operation().state());
        assertEquals("VISION_GRANT_EXPIRED", retry.operation().errorCode());
        assertNull(retry.call());
        assertTrue(calls().stream().noneMatch(c -> "MANUAL".equals(c.origin())));
        assertEquals(2, process.jobs.size());
        assertFalse(calls().get(3).retryable());
    }

    @Test
    void changingOnlyTheTrustedManifestInvalidatesAnIdleConfirmation() {
        var binding = new java.util.concurrent.atomic.AtomicReference<>(TRUSTED);
        var props = new VisionPythonRuntimeProperties();
        props.setEnabled(true);
        var executor = new VisionPythonPluginExecutor(process, process, id -> Optional.of(binding.get()), props, clock);
        var ops = new VisionPluginOperations(executor, assets, clock);
        var original = revision(ops.worker(TRUSTED), IMPACT);
        var start = new Command(1, UUID.randomUUID().toString(), Action.START, original, IMPACT, null, true);
        binding.set(new TrustedPlugin(PIN, "0".repeat(64)));
        assertNotEquals(original, revision(ops.worker(binding.get()), IMPACT));
        assertThrows(Rejected.class, () -> ops.control(binding.get(), start, (plugin, command, target) -> fail()));
        assertTrue(process.changes.isEmpty());
    }

    @Test
    void aReadinessProbeFailureAfterLaunchIsRecordedAndDoesNotRepeatTheCommand() {
        process.onStart = () -> process.probeFailed = true;
        var start = command(Action.START, null);
        var result = operations.control(TRUSTED, start, AUTHORIZED);
        assertEquals("FAILED", result.operation().state());
        assertEquals("WORKER_NOT_READY", result.operation().errorCode());
        assertEquals(result, operations.control(TRUSTED, start, AUTHORIZED));
        assertEquals(List.of("start"), process.changes);
        process.probeFailed = false;
        var actual = operations.worker(TRUSTED);
        assertEquals("RUNNING", actual.state());
        assertFalse(actual.operations().get(0).retryable());
        assertFalse(actual.toString().contains("/private"));
    }

    @Test
    void globalWindowEvictionSignalsTheMissingExecutionAndNeverMergesItsRows() {
        var capture = new CompiledExecutionPlan("capture", "d".repeat(64), "e".repeat(64), "", "",
            NODES.subList(0, 2), List.of());
        try (var runtime = runtime(grant())) {
            for (int i = 1; i <= 129; i++) {
                var c = context("frame_" + i);
                runtime.execute(capture, new VisionNodeExecutionContext(c.taskId(), "exec_" + i, 1,
                    c.frameId(), c.observedAt(), c.source(), c.orchestration(), 1, Set.of()));
            }
        }
        assertTrue(operations.history("task_1", "exec_1").truncated());
        assertTrue(calls().isEmpty());
        assertEquals(2, operations.history("task_1", "exec_129").calls().size());
        assertFalse(operations.history("task_1", "unknown").truncated());
    }

    @Test
    void secondGuardRefusalDoesNotPublishOrSpendAnUnstartedRetry() {
        allowAsset();
        var failure = failedFrame();
        var request = command(Action.RETRY, failure.runId());
        var before = operations.worker(TRUSTED);
        var rows = calls();
        var changes = List.copyOf(process.changes);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var denied = new SecurityException("revoked");
        assertSame(denied, assertThrows(SecurityException.class, () -> operations.control(TRUSTED, request,
            (binding, cmd, target) -> {
                if (checks.incrementAndGet() == 2) throw denied;
            })));
        assertEquals(2, checks.get());
        assertEquals(changes, process.changes);
        assertEquals(2, process.jobs.size());
        assertEquals(rows, calls());
        assertEquals(before, operations.worker(TRUSTED));
        assertTrue(operations.result(1, INSTANCE, request.requestId()).isEmpty());
        assertEquals("SUCCEEDED", operations.control(TRUSTED, request, AUTHORIZED).operation().state());
        assertEquals(3, process.jobs.size());
    }

    @Test
    void warmWorkerRefusalImmediatelyBeforeDispatchPreservesTheSameRetry() {
        allowAsset();
        var failed = failedFrame();
        process.ready = true;
        var request = command(Action.RETRY, failed.runId());
        var changes = List.copyOf(process.changes);
        var rows = calls();
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(SecurityException.class, () -> operations.control(TRUSTED, request,
            (binding, cmd, target) -> {
                if (checks.incrementAndGet() == 3) throw new SecurityException();
            }));
        assertEquals(3, checks.get());
        assertEquals(rows, calls());
        assertTrue(operations.result(1, INSTANCE, request.requestId()).isEmpty());
        assertEquals(2, process.jobs.size());
        assertEquals("SUCCEEDED", operations.control(TRUSTED, request, AUTHORIZED).operation().state());
        assertEquals(changes, process.changes);
        assertEquals(3, process.jobs.size());
    }

    @Test
    void lateDenialRecordsSanitizedFailureAndPreventsDuplicateWork() throws Exception {
        allowAsset();
        var failure = failedFrame();
        var request = command(Action.RETRY, failure.runId());
        var denied = new SecurityException("/private/revoked");
        assertSame(denied, assertThrows(SecurityException.class, () -> operations.control(TRUSTED, request,
            (binding, cmd, target) -> {
                if (process.jobs.size() == 3) throw denied;
            })));
        assertEquals(3, process.jobs.size());
        assertEquals(sample("flowDetailRetried").required("records").size(), calls().size());
        var last = calls().get(calls().size() - 1);
        assertEquals("MANUAL", last.origin());
        assertEquals("FAILED", last.state());
        assertEquals("VISION_RUNTIME_REVOKED", last.errorCode());
        assertNull(last.summary());
        assertFalse(calls().get(3).retryable());
        var saved = operations.result(1, INSTANCE, request.requestId()).orElseThrow();
        assertEquals("FAILED", saved.operation().state());
        assertFalse(saved.operation().retryable());
        assertEquals(failure.runId(), saved.operation().retryOf());
        assertEquals(last.errorCode(), saved.operation().errorCode());
        assertFalse(saved.toString().contains("/private"));
        assertEquals(List.of(saved.operation()), operations.worker(TRUSTED).operations());
        assertNotEquals(request.expectedRevision(), revision(operations.worker(TRUSTED), IMPACT));
        assertEquals(saved, operations.control(TRUSTED, request, AUTHORIZED));
        assertThrows(Rejected.class, () -> submit(Action.RETRY, failure.runId()));
        assertEquals(3, process.jobs.size());
        assertEquals(1, calls().stream().filter(row -> row.origin().equals("MANUAL")).count());
    }

    @Test
    void stopCleanupFailureCannotBeRetriedAsAStart() {
        submit(Action.START, null);
        process.onStop = () -> { throw new IllegalStateException("/private/socket"); };
        var stopped = submit(Action.STOP, null);
        assertEquals("FAILED", stopped.operation().state());
        assertEquals("WORKER_STOP_FAILED", stopped.operation().errorCode());
        assertFalse(stopped.operation().retryable());
        var worker = operations.worker(TRUSTED);
        assertTrue(worker.stoppedByUser());
        assertFalse(worker.ready());
        assertEquals("WORKER_STOP_FAILED", worker.errorCode());
        assertFalse(worker.operations().get(0).retryable());
        assertFalse(worker.actions().contains(Action.RETRY));
        assertThrows(Rejected.class, () -> submit(Action.RETRY, stopped.operation().operationId()));
        assertFalse(infer("frame_2").success());
        assertEquals(List.of("start", "stop"), process.changes);
        assertTrue(submit(Action.START, null).worker().ready());
    }

    @Test
    void liveChildAfterFailedStopRemainsFencedWithAnExplicitReasonUntilRestart() {
        submit(Action.START, null);
        process.onStop = () -> {
            process.ready = true;
            throw new IllegalStateException("/private/socket");
        };
        var failure = submit(Action.STOP, null);
        assertFalse(failure.operation().retryable());
        var state = operations.worker(TRUSTED);
        assertEquals("FAILED", state.state());
        assertTrue(state.ready());
        assertTrue(state.stoppedByUser());
        assertTrue(state.reason().contains("停止失败"));
        assertTrue(state.reason().contains("已暂停接收推理"));
        assertFalse(state.reason().contains("/private"));
        assertFalse(infer("frame_2").success());
        assertThrows(Rejected.class, () -> submit(Action.RETRY, failure.operation().operationId()));
        assertEquals(List.of("start", "stop"), process.changes);
        process.onStop = () -> { };
        var restarted = submit(Action.RESTART, null);
        assertTrue(restarted.worker().ready());
        assertFalse(restarted.worker().stoppedByUser());
        assertTrue(infer("frame_3").success());
    }

    @Test
    void expiryInsideTheSecondGuardNeverStartsOrSpendsTheWorkerBudget() {
        allowAsset();
        var failure = failedFrame();
        var request = command(Action.RETRY, failure.runId());
        var changes = List.copyOf(process.changes);
        var count = calls().size();
        var before = operations.worker(TRUSTED);
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        assertEquals(409, assertThrows(Rejected.class, () -> operations.control(TRUSTED, request,
            (binding, cmd, target) -> {
                if (checks.incrementAndGet() == 2) clock.now = NOW.plusSeconds(40);
            })).status());
        assertEquals(2, checks.get());
        assertEquals(changes, process.changes);
        assertEquals(2, process.jobs.size());
        assertEquals(count, calls().size());
        assertTrue(calls().stream().noneMatch(Call::retryable));
        assertEquals(before.revision(), operations.worker(TRUSTED).revision());
        assertTrue(operations.worker(TRUSTED).operations().isEmpty());
        assertTrue(operations.result(1, INSTANCE, request.requestId()).isEmpty());
    }

    @Test
    void refusalAfterWorkerLaunchBeforeTransportKeepsOnlyAFailedOperation() {
        allowAsset();
        var failure = failedFrame();
        var request = command(Action.RETRY, failure.runId());
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var starts = process.changes.size();
        assertThrows(SecurityException.class, () -> operations.control(TRUSTED, request,
            (binding, cmd, target) -> {
                if (checks.incrementAndGet() == 3) throw new SecurityException();
            }));
        assertEquals(starts + 1, process.changes.size());
        assertEquals(2, process.jobs.size());
        var saved = operations.result(1, INSTANCE, request.requestId()).orElseThrow();
        assertEquals("FAILED", saved.operation().state());
        assertEquals("VISION_RUNTIME_REVOKED", saved.operation().errorCode());
        assertEquals(failure.runId(), saved.operation().retryOf());
        assertEquals(saved, operations.control(TRUSTED, request, AUTHORIZED));
        assertEquals(2, process.jobs.size());
        assertEquals(starts + 1, process.changes.size());
        assertTrue(calls().stream().noneMatch(Call::retryable));
        assertNull(saved.call());
        assertTrue(calls().stream().noneMatch(c -> "MANUAL".equals(c.origin())));
    }

    private static final class TestClock extends Clock {
        Instant now = NOW;
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }

    private static final class ProcessStub implements PythonRuntimeSupervisor, PythonWorkerTransport {
        final List<String> changes = new ArrayList<>();
        final List<PythonWorkerJob> jobs = new ArrayList<>();
        final java.util.Queue<String> failures = new java.util.ArrayDeque<>();
        boolean canStart = true;
        boolean ready;
        boolean probeFailed;
        Runnable onStart = () -> { };
        Runnable onStop = () -> { };

        @Override public void start(PluginPin pin) {
            assertEquals(PIN, pin);
            changes.add("start");
            ready = canStart;
            onStart.run();
        }
        @Override public boolean isReady(PluginPin pin) {
            if (probeFailed) throw new IllegalStateException("/private/socket");
            return ready && PIN.equals(pin);
        }
        @Override public void stop(PluginPin pin) {
            assertEquals(PIN, pin);
            changes.add("stop");
            ready = false;
            onStop.run();
        }
        @Override public PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout) {
            jobs.add(job);
            if (!failures.isEmpty()) return PythonWorkerResponse.failure(failures.remove(), "/private/path");
            return PythonWorkerResponse.success(Map.of("hasPerson", true, "confidence", 0.9,
                "imageAssetRef", job.imageAssetRef(), "observedAt", NOW.toString()));
        }
    }
}
