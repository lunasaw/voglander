package io.github.lunasaw.voglander.service.vision.runtime;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import io.github.lunasaw.voglander.client.domain.vision.VisionPipelineState;
import io.github.lunasaw.voglander.client.domain.vision.VisionStateMutationResult;
import io.github.lunasaw.voglander.client.service.task.LongTaskContext;
import io.github.lunasaw.voglander.client.service.task.TaskCancellationToken;
import io.github.lunasaw.voglander.client.vision.AssetReadClient.AssetBytes;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutor;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Claim;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Recovery;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineExecutionManager.Session;
import io.github.lunasaw.voglander.manager.manager.vision.runtime.VisionPipelineStateManager;
import io.github.lunasaw.voglander.service.vision.orchestration.OrchestrationCompiler;
import io.github.lunasaw.voglander.service.vision.python.ConfiguredTrustedPythonPluginCatalog;
import io.github.lunasaw.voglander.service.vision.python.LocalPythonRuntimeSupervisor;
import io.github.lunasaw.voglander.service.vision.python.TrustedPythonPluginCatalog;
import io.github.lunasaw.voglander.service.vision.python.UdsPythonWorkerTransport;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPersonNodeExecutor;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonPluginExecutor;
import io.github.lunasaw.voglander.service.vision.python.VisionPythonRuntimeProperties;
import io.github.lunasaw.voglander.service.vision.runtime.node.VisionEventReporterNodeExecutor;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Timeout(45)
class VisionWorkerCancellationTest {
    private static final String GRAPH = """
        {"apiVersion":"voglander.vision.orchestration.v1","id":"presence","revision":1,
         "displayName":"Presence","entryNode":"snap","exitNodes":["report"],
         "nodes":[{"id":"snap","kind":"zlm.getSnap"},{"id":"asset","kind":"image.asset.store"},
                  {"id":"person","kind":"yolo.person"},{"id":"report","kind":"event.reporter"}],
         "edges":[{"from":"snap","to":"asset","fromPort":"frame","toPort":"frame"},
                  {"from":"asset","to":"person","fromPort":"image","toPort":"image"},
                  {"from":"person","to":"report","fromPort":"result","toPort":"result"}]}
        """;

    private final VisionPipelineStateManager states = mock(VisionPipelineStateManager.class);
    private final VisionPipelineExecutionManager executions = mock(VisionPipelineExecutionManager.class);
    private final VisionPythonRuntimeProperties properties = new VisionPythonRuntimeProperties();
    private Path directory;
    private Path socket;
    private PluginPin pin;
    private UdsPythonWorkerTransport uds;
    private LocalPythonRuntimeSupervisor supervisor;
    private VisionPipelineFrameRuntime runtime;
    private VisionPipelineTaskHandler handler;
    private JSONObject payload;

    @BeforeEach
    void configureWorker() throws Exception {
        // Use a short private path even when the macOS temporary directory exceeds the UDS address limit.
        directory = Files.createTempDirectory(Path.of("/tmp"), "vwc-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        socket = directory.resolve("worker.sock");
        properties.setSocket(socket.toString());
        properties.setEnabled(true);
        properties.setBundleSha256("a".repeat(64));
        properties.setManifestSha256("b".repeat(64));
        properties.setModelAssetSha256("c".repeat(64));
        properties.setWorkerCommand(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toRealPath().toString(),
            "-cp", location(Child.class) + File.pathSeparator + location(JSON.class), Child.class.getName(), socket.toString()));
        uds = new UdsPythonWorkerTransport((ref, grant) -> new AssetBytes(new byte[] {1, 2, 3}, "image/jpeg",
            "d".repeat(64)), socket, properties.getMaxImageBytes());
    }

    private static String location(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    @AfterEach
    void close() throws IOException {
        if (supervisor != null) supervisor.close();
        if (runtime != null) runtime.close();
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) Files.delete(file);
        }
        Files.delete(directory);
    }

    @Test
    void cancellingDuringInferenceReapsTheChildBeforeTheDeadlineAndLetsAnotherTaskRun() throws Exception {
        properties.setJobTimeout(Duration.ofSeconds(60));
        configurePipeline(uds, 1);
        Task task = new Task("A");
        var result = new FutureTask<>(() -> handler.execute(task, payload));
        Thread runner = new Thread(result, "vision-cancel-inference");
        runner.start();
        try {
            await().atMost(15, TimeUnit.SECONDS).until(() -> Files.exists(directory.resolve("blocked")) || result.isDone());
            assertFalse(result.isDone(), "A must still be waiting for the worker");
            task.cancelled = true;
            var failure = assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, failure.getCause());
        } finally {
            runner.interrupt();
            runner.join(5000);
            assertFalse(runner.isAlive());
        }
        assertEquals(0, task.progress);
        verify(executions, never()).finish(any(), any(), any(), anyBoolean());
        assertRecoveryAndRestartLimit(1);
    }

    @Test
    void timeoutReapsBothTheInitialWorkerAndItsRetryWithoutRecordingAnObservation() throws Exception {
        properties.setJobTimeout(Duration.ofSeconds(2));
        configurePipeline(uds, 2);
        var summary = handler.execute(new Task("A"), payload).resultSummary();
        assertEquals("FAILED", summary.getString("status"));
        assertEquals("VISION_PYTHON_WORKER_TIMEOUT", summary.getString("errorCode"));
        verify(executions).finish(any(), eq("frame_A"), eq("VISION_PYTHON_WORKER_TIMEOUT"), eq(false));
        assertRecoveryAndRestartLimit(2);
    }

    @Test
    void validReplyArrivingAfterCancellationCannotAdvancePresenceOrProgress() {
        Task task = new Task("late");
        configurePipeline((job, timeout) -> {
            var reply = uds.execute(job, timeout);
            assertTrue(reply.succeeded());
            // Cancel after decoding a valid response, before handing it back to the node.
            task.cancelled = true;
            return reply;
        }, 1);
        assertThrows(CancellationException.class, () -> handler.execute(task, payload));
        assertEquals(0, task.progress);
        verifyNoInteractions(states);
        verify(executions, never()).finish(any(), any(), any(), anyBoolean());
    }

    private void assertRecoveryAndRestartLimit(int blockedAttempts) throws IOException {
        verifyNoInteractions(states);
        var blocked = Files.readAllLines(directory.resolve("blocked"));
        assertEquals(blockedAttempts, blocked.size(), "each blocked attempt must use a fresh child");
        assertEquals(blocked, Files.readAllLines(directory.resolve("starts")));
        for (String pid : blocked) {
            assertFalse(ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false),
                "blocked worker still alive");
        }
        assertFalse(supervisor.isReady(pin));
        assertTrue(Files.notExists(socket));

        properties.setJobTimeout(Duration.ofSeconds(10));
        var summary = handler.execute(new Task("B"), payload).resultSummary();
        assertEquals("COMPLETED", summary.getString("status"));
        assertEquals("HEALTHY", summary.getString("health"));
        verify(states).apply(argThat(cmd -> "B".equals(cmd.taskId()) && "asset_B".equals(cmd.imageAssetRef())
            && cmd.observed()), argThat(ctx -> "frame_B".equals(ctx.frameId()) && "exec_B".equals(ctx.executionId())));
        var launches = Files.readAllLines(directory.resolve("starts"));
        assertEquals(blockedAttempts + 1, launches.size());
        assertTrue(supervisor.isReady(pin));

        // A's first launch is free. Its retry (if any) and B must consume the entire restart budget.
        supervisor.stop(pin);
        var failure = assertThrows(IllegalStateException.class, () -> supervisor.start(pin));
        assertEquals("Python worker restart rate exceeded", failure.getMessage());
        assertEquals(launches, Files.readAllLines(directory.resolve("starts")));
    }

    private void configurePipeline(PythonWorkerTransport transport, int restarts) {
        properties.setMaxRestartsPerMinute(restarts);
        supervisor = new LocalPythonRuntimeSupervisor(properties);
        var catalog = new ConfiguredTrustedPythonPluginCatalog(properties);
        pin = catalog.findByInstanceId(properties.getPluginInstanceId()).orElseThrow().pin();
        var beans = new StaticListableBeanFactory();
        beans.addBean("catalog", catalog);
        var provider = beans.getBeanProvider(TrustedPythonPluginCatalog.class);
        var executor = new VisionPythonPluginExecutor(transport, supervisor, provider, properties);
        runtime = new VisionPipelineFrameRuntime(List.of(checkpointNode("zlm.getSnap"), checkpointNode("image.asset.store"),
            new VisionPythonPersonNodeExecutor(executor, provider, properties), new VisionEventReporterNodeExecutor()));

        var plan = new OrchestrationCompiler().compile(GRAPH);
        var binding = new VisionPipelineExecutionManager.Binding("17", "presence", "release", plan.graphSha256(),
            plan.planSha256(), "device", "channel", "DEVICE_CHANNEL", 5, 90);
        var plugin = JSONObject.of("pluginInstanceId", pin.pluginInstanceId());
        payload = JSONObject.of("payloadVersion", 1, "runtimeMode", "CONTINUOUS", "plugin", plugin,
            "orchestration", JSONObject.of("releaseId", binding.release(), "graphSha256", binding.graphSha(),
                "planSha256", binding.planSha()),
            "source", JSONObject.of("deviceId", binding.device(), "channelId", binding.channel(), "sourceMode", binding.mode()),
            "sampling", JSONObject.of("intervalSeconds", 5, "frameTtlSeconds", 90, "maxFrames", 1));
        var bindings = mock(VisionPipelineBindings.class);
        when(bindings.verify(binding.owner(), payload)).thenReturn(
            new VisionPipelineBindings.Checked(binding, "device", "channel", plan, plugin));
        // Resume from a READY checkpoint so the runtime issues a real, task-specific read grant without media I/O.
        when(executions.start(any())).thenAnswer(call -> {
            String task = call.getArgument(0, Claim.class).taskId();
            return new Session(binding, new Recovery("frame_" + task, "asset_" + task, LocalDateTime.now()), 0);
        });
        var before = VisionPipelineState.unknown("B", "report", "personPresence");
        when(states.current("B", "report", "personPresence")).thenReturn(before);
        when(states.apply(any(), any())).thenReturn(new VisionStateMutationResult(
            VisionStateMutationResult.Status.BASELINED, before, null, null));
        handler = new VisionPipelineTaskHandler(new VisionFrameLoop(runtime), states, bindings, executions);
    }

    private static VisionNodeExecutor checkpointNode(String kind) {
        var node = mock(VisionNodeExecutor.class);
        when(node.kind()).thenReturn(kind);
        return node;
    }

    private static final class Task implements LongTaskContext, TaskCancellationToken {
        private final String id;
        private volatile boolean cancelled;
        private long progress;

        private Task(String id) { this.id = id; }
        @Override public String taskId() { return id; }
        @Override public String executionId() { return "exec_" + id; }
        @Override public int attempt() { return 1; }
        @Override public TaskCancellationToken cancellationToken() { return this; }
        @Override public boolean isCancellationRequested() { return cancelled; }
        @Override public void throwIfCancellationRequested() { if (cancelled) throw new CancellationException(); }
        @Override public void reportProgress(long current, long total, String message) { progress = current; }
        @Override public boolean heartbeat() { return true; }
    }

    /** Serial worker which stays stuck on A even when the client closes its connection. */
    public static final class Child {
        public static void main(String[] args) throws Exception {
            Path socket = Path.of(args[0]);
            String pid = ProcessHandle.current().pid() + "\n";
            Files.writeString(socket.resolveSibling("starts"), pid, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                server.bind(UnixDomainSocketAddress.of(socket));
                Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
                while (true) {
                    try (var channel = server.accept()) {
                        var in = new DataInputStream(Channels.newInputStream(channel));
                        var job = JSON.parseObject(in.readNBytes(in.readInt()));
                        if ("A".equals(job.getString("taskId"))) {
                            Files.writeString(socket.resolveSibling("blocked"), pid,
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                            new CountDownLatch(1).await();
                        }
                        var image = job.getJSONObject("input").getJSONObject("image");
                        var output = JSONObject.of("hasPerson", true, "confidence", 0.91,
                            "imageAssetRef", image.getString("imageAssetRef"), "observedAt", job.getString("observedAt"));
                        byte[] response = JSON.toJSONBytes(JSONObject.of("protocol", job.getString("protocol"),
                            "jobId", job.getString("jobId"), "status", "SUCCEEDED", "output", output));
                        var out = new DataOutputStream(Channels.newOutputStream(channel));
                        out.writeInt(response.length);
                        out.write(response);
                    }
                }
            }
        }
    }
}
