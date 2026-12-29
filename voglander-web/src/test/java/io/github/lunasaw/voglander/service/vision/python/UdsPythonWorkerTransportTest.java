package io.github.lunasaw.voglander.service.vision.python;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerJob;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PythonWorkerResponse;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport.PluginPin;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(10)
class UdsPythonWorkerTransportTest {
    private static final Instant NOW = Instant.parse("2026-12-29T08:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final String TOKEN = "opaque_grant_123456";
    private static final String PRIVATE_DETAIL = "/private/worker/" + TOKEN;
    private static final String PROTOCOL = "voglander.vision.runtime.v1";
    private static final PluginPin PIN = new PluginPin("lunasaw.yolo-person", "yolo-person-default",
        "1.0.0", "a".repeat(64), "py311-mps-yolo-pose", "person-model-v1", "b".repeat(64));
    private static final VisionNodeExecutionContext CONTEXT = new VisionNodeExecutionContext("task_1", "exec_1", 1,
        "frame_1", NOW, new VisionNodeExecutionContext.Source("device_1", "channel_1"),
        new VisionNodeExecutionContext.Orchestration("release_1", "c".repeat(64)), 7, Set.of("IMAGE_ASSET_READ"));
    private static final ImageAccessGrant GRANT = new ImageAccessGrant("img_1", TOKEN, NOW.plusSeconds(20), 7);
    private static final PythonWorkerJob JOB = new PythonWorkerJob("job_1", CONTEXT, PIN, "img_1", GRANT,
        Map.of("confidenceMin", 0.65), NOW.plusSeconds(10).toEpochMilli());
    private static final AssetReadClient ASSETS = (ref, grant) ->
        new AssetReadClient.AssetBytes(new byte[] {1, 2, 3, 4}, "image/jpeg", "d".repeat(64));
    private static final String SUCCESS = """
        {"protocol":"voglander.vision.runtime.v1","jobId":"job_1","status":"SUCCEEDED",
         "output":{"hasPerson":true,"confidence":0.91,"imageAssetRef":"img_1","observedAt":"2026-12-29T08:00:00Z"},
         "runtime":{"profile":"py311-mps-yolo-pose","accelerator":"mps","model":"模型.pt","durationMs":0}}
        """;
    private static final String FAILED = """
        {"protocol":"voglander.vision.runtime.v1","jobId":"job_1","status":"FAILED","output":{"errorCode":"TIMEOUT"}}
        """;

    @TempDir Path directory;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private ServerSocketChannel server;
    private Path socket;
    private UdsPythonWorkerTransport transport;

    @BeforeEach
    void bindWorker() throws IOException {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        socket = directory.resolve("s");
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(socket));
        Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-------"));
        transport = new UdsPythonWorkerTransport(ASSETS, socket, 4, CLOCK);
    }

    @AfterEach
    void closeWorker() throws Exception {
        server.close();
        worker.shutdownNow();
        assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
    }

    @Test
    void writesOnePinnedJobAndReturnsOnlyValidatedOutput() throws Exception {
        PythonWorkerResponse response = exchange((request, in, out) -> {
            var root = JSON.parseObject(request);
            assertEquals(Set.of("protocol", "jobId", "taskId", "executionId", "attempt", "frameId", "observedAt",
                "fencingToken", "source", "orchestration", "plugin", "input", "params", "deadlineAt"), root.keySet());
            assertEquals(PROTOCOL, root.get("protocol"));
            assertEquals(JOB.jobId(), root.get("jobId"));
            assertEquals(7, root.get("fencingToken"));
            assertEquals(NOW.plusSeconds(10).toString(), root.get("deadlineAt"));
            assertEquals(PIN.profile(), root.getJSONObject("plugin").get("profile"));
            assertEquals(PIN.modelAssetSha256(), root.getJSONObject("plugin").getJSONObject("modelAsset").get("sha256"));
            assertEquals(Set.of("confidenceMin"), root.getJSONObject("params").keySet());
            assertEquals(0.65, root.getJSONObject("params").getDoubleValue("confidenceMin"));
            var image = root.getJSONObject("input").getJSONObject("image");
            assertEquals(TOKEN, image.get("readGrant"));
            assertEquals("AQIDBA==", image.get("bytesBase64"));
            writeFrame(out, SUCCESS.replace("0.91", "9.1e-1").getBytes(StandardCharsets.UTF_8));
            assertEquals(-1, in.read());
        }, TIMEOUT);
        assertTrue(response.succeeded());
        assertEquals(Map.of("hasPerson", true, "confidence", 0.91, "imageAssetRef", "img_1",
            "observedAt", NOW.toString()), response.output());
    }

    @Test
    void rejectsOtherEncodingsMalformedUtf8AndTrailingData() throws Exception {
        assertFailure(reply(SUCCESS.getBytes(StandardCharsets.UTF_16LE)), "PROTOCOL_INVALID");
        byte[] broken = SUCCESS.replace("模型", "@").getBytes(StandardCharsets.UTF_8);
        broken[new String(broken, StandardCharsets.UTF_8).indexOf('@')] = (byte) 0xff;
        assertFailure(reply(broken), "PROTOCOL_INVALID");
        for (String suffix : new String[] {"{}", "null", "1", ",", "//comment", "\u001a"}) {
            assertFailure(reply(SUCCESS + suffix), "PROTOCOL_INVALID");
        }
    }

    @Test
    void rejectsDuplicateNamesIncludingEscapesAndNullInNestedObjects() throws Exception {
        for (String input : new String[] {
            SUCCESS.replace("\"jobId\":", "\"jobId\":\"other\",\"jobId\":"),
            SUCCESS.replace("\"hasPerson\":", "\"hasPers\\u006fn\":null,\"hasPerson\":"),
            SUCCESS.replace("\"durationMs\":", "\"durationMs\":0,\"durationMs\":"),
            FAILED.replace("\"errorCode\":", "\"errorCode\":\"OTHER\",\"errorCode\":")
        }) {
            assertFailure(reply(input), "PROTOCOL_INVALID");
        }
    }

    @Test
    void acceptsOnlyJsonTokensAndFiniteNumbers() throws Exception {
        for (String value : new String[] {"NaN", "Infinity", "-Infinity", "1e309", "+1", "01", ".1", "1.", "1L"}) {
            assertFailure(reply(SUCCESS.replace("0.91", value)), "PROTOCOL_INVALID");
        }
        for (String input : new String[] {
            SUCCESS.replace("\"jobId\"", "'jobId'"), SUCCESS.replace("模型", "\\x41"),
            SUCCESS.replace("模型", "a\nb"), SUCCESS.replace("\"durationMs\":0", "\"durationMs\":0,"),
            SUCCESS.replace("true,", "true "), SUCCESS.replace("\"output\"", "/*a*/\"output\""),
            SUCCESS.replace("\"模型.pt\"", "[".repeat(2000) + "]".repeat(2000))
        }) {
            assertFailure(reply(input), "PROTOCOL_INVALID");
        }
    }

    @Test
    void rejectsWrongEnvelopeIdentityAndUntrustedOutput() throws Exception {
        for (String input : new String[] {
            "null", "[]", "{}", SUCCESS.replace("job_1", "job_2"), SUCCESS.replace(PROTOCOL, "other"),
            SUCCESS.replace("SUCCEEDED", "OK"), SUCCESS.replace("runtime", "debug"),
            FAILED.replace("\"output\":", "\"unexpected\":1,\"output\":"),
            FAILED.replace("\"TIMEOUT\"", "7")
        }) {
            assertFailure(reply(input), "PROTOCOL_INVALID");
        }
        for (String input : new String[] {
            SUCCESS.replace("0.91", "\"0.91\""), SUCCESS.replace("0.91", "null"), SUCCESS.replace("0.91", "1.1"),
            SUCCESS.replace("true", "0"), SUCCESS.replace("img_1", PRIVATE_DETAIL),
            SUCCESS.replace(NOW.toString(), PRIVATE_DETAIL), SUCCESS.replace("\"hasPerson\":", "\"secret\":1,\"hasPerson\":")
        }) {
            assertFailure(reply(input), "OUTPUT_INVALID");
        }
    }

    @Test
    void mapsWorkerErrorsWithoutEchoingDiagnostics() throws Exception {
        assertFailure(reply(FAILED), "TIMEOUT");
        assertFailure(reply(FAILED.replace("TIMEOUT", "PLUGIN_PIN_INVALID")), "PLUGIN_PIN_INVALID");
        assertFailure(reply(FAILED.replace("TIMEOUT", "MODEL_UNAVAILABLE")), "WORKER_UNAVAILABLE");
        assertFailure(reply(FAILED.replace("TIMEOUT", PRIVATE_DETAIL)), "WORKER_UNAVAILABLE");
    }

    @Test
    void rejectsInvalidLengthsBeforeAllocatingAndClosesOnTimeout() throws Exception {
        for (int length : new int[] {-1, 0, 1, 16 * 1024 * 1024 + 1}) {
            assertFailure(exchange((request, in, out) -> out.writeInt(length), TIMEOUT), "PROTOCOL_INVALID");
        }
        assertFailure(exchange((request, in, out) -> {
            out.writeInt(20);
            out.writeByte('{');
            assertEquals(-1, in.read());
        }, Duration.ofMillis(250)), "TIMEOUT");
        assertTrue(reply(SUCCESS).succeeded());
    }

    @Test
    void rejectsUntrustedParamsStaleGrantsAndExpiredJobsBeforeAssetRead() {
        var guarded = new UdsPythonWorkerTransport((ref, grant) -> {
            throw new AssertionError("invalid job reached asset reader");
        }, socket, 4, CLOCK);
        var stale = new ImageAccessGrant("img_1", TOKEN, NOW.plusSeconds(20), 8);
        var expired = new ImageAccessGrant("img_1", TOKEN, NOW, 7);
        assertFailure(guarded.execute(new PythonWorkerJob("job_1", CONTEXT, PIN, "img_1", GRANT,
            Map.of("confidenceMin", 0.5, "modelAsset", "untrusted"), JOB.deadlineEpochMillis()), TIMEOUT), "PROTOCOL_INVALID");
        assertFailure(guarded.execute(new PythonWorkerJob("job_1", CONTEXT, PIN, "img_1", stale,
            JOB.params(), JOB.deadlineEpochMillis()), TIMEOUT), "PROTOCOL_INVALID");
        assertFailure(guarded.execute(new PythonWorkerJob("job_1", CONTEXT, PIN, "img_1", expired,
            JOB.params(), JOB.deadlineEpochMillis()), TIMEOUT), "GRANT_EXPIRED");
        assertFailure(guarded.execute(new PythonWorkerJob("job_1", CONTEXT, PIN, "img_1", GRANT,
            JOB.params(), NOW.toEpochMilli()), TIMEOUT), "TIMEOUT");
    }

    @Test
    void rejectsUnsafeSocketAndMapsAssetFailuresWithoutDisclosure() throws Exception {
        assertFailure(new UdsPythonWorkerTransport((ref, grant) -> {
            throw new FileNotFoundException(PRIVATE_DETAIL);
        }, socket, 4, CLOCK).execute(JOB, TIMEOUT), "ASSET_NOT_READY");
        assertFailure(new UdsPythonWorkerTransport((ref, grant) -> {
            throw new IOException(PRIVATE_DETAIL);
        }, socket, 4, CLOCK).execute(JOB, TIMEOUT), "ASSET_READ_FAILED");
        assertFailure(new UdsPythonWorkerTransport(ASSETS, socket, 3, CLOCK).execute(JOB, TIMEOUT), "ASSET_READ_FAILED");
        Files.setPosixFilePermissions(socket, PosixFilePermissions.fromString("rw-rw----"));
        assertFailure(transport.execute(JOB, TIMEOUT), "WORKER_UNAVAILABLE");
    }

    private static void assertFailure(PythonWorkerResponse response, String code) {
        assertFalse(response.succeeded());
        assertTrue(response.output().isEmpty());
        assertFalse(response.toString().contains(TOKEN));
        assertFalse(response.toString().contains("/private/"));
        assertEquals(code, response.errorCode());
    }

    private PythonWorkerResponse reply(String body) throws Exception {
        return reply(body.getBytes(StandardCharsets.UTF_8));
    }

    private PythonWorkerResponse reply(byte[] body) throws Exception {
        return exchange((request, in, out) -> writeFrame(out, body), TIMEOUT);
    }

    private static void writeFrame(DataOutputStream out, byte[] body) throws IOException {
        out.writeInt(body.length);
        out.write(body);
    }

    private PythonWorkerResponse exchange(WorkerReply reply, Duration timeout) throws Exception {
        var result = worker.submit(() -> {
            try (var peer = server.accept()) {
                var in = new DataInputStream(Channels.newInputStream(peer));
                int length = in.readInt();
                assertTrue(length > 0 && length <= 16 * 1024 * 1024);
                byte[] request = in.readNBytes(length);
                assertEquals(length, request.length);
                reply.send(request, in, new DataOutputStream(Channels.newOutputStream(peer)));
            }
            return null;
        });
        var response = transport.execute(JOB, timeout);
        result.get(3, TimeUnit.SECONDS);
        return response;
    }

    @FunctionalInterface
    private interface WorkerReply {
        void send(byte[] request, DataInputStream in, DataOutputStream out) throws IOException;
    }
}
