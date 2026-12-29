package io.github.lunasaw.voglander.service.vision.python;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.ImageAccessGrant;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import io.github.lunasaw.voglander.common.enums.vision.VisionStableErrorCode;
import java.io.IOException;
import java.io.FileNotFoundException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Length-prefixed JSON over an owner-only Unix socket. No network fallback exists. */
public final class UdsPythonWorkerTransport implements PythonWorkerTransport {
    private static final String PROTOCOL = "voglander.vision.runtime.v1";
    private static final int MAX_FRAME = 16 * 1024 * 1024;
    private final AssetReadClient assets;
    private final Path socket;
    private final int maxImageBytes;
    private final Clock clock;
    private final ObjectMapper json;

    public UdsPythonWorkerTransport(AssetReadClient assets, Path socket, int maxImageBytes) {
        this(assets, socket, maxImageBytes, Clock.systemUTC());
    }

    UdsPythonWorkerTransport(AssetReadClient assets, Path socket, int maxImageBytes, Clock clock) {
        this.assets = Objects.requireNonNull(assets);
        this.socket = Objects.requireNonNull(socket);
        this.maxImageBytes = maxImageBytes;
        this.clock = Objects.requireNonNull(clock);
        this.json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout) {
        if (job == null || timeout == null || timeout.isNegative() || timeout.isZero()) {
            return PythonWorkerResponse.failure("PROTOCOL_INVALID", "invalid job");
        }
        if (!job.grant().isValid(clock)) return PythonWorkerResponse.failure("GRANT_EXPIRED", "grant expired");
        try {
            verifySocket();
            AssetReadClient.AssetBytes image;
            try {
                image = assets.read(job.imageAssetRef(), job.grant());
            } catch (FileNotFoundException missing) {
                return PythonWorkerResponse.failure("ASSET_NOT_READY", "asset unavailable");
            } catch (IOException unavailable) {
                return PythonWorkerResponse.failure("ASSET_READ_FAILED", "asset unavailable");
            }
            if (image == null || image.bytes().length == 0 || image.bytes().length > maxImageBytes) {
                return PythonWorkerResponse.failure("ASSET_READ_FAILED", "asset unavailable");
            }
            byte[] request = json.writeValueAsBytes(request(job, image));
            if (request.length > MAX_FRAME) return PythonWorkerResponse.failure("PROTOCOL_INVALID", "request too large");
            byte[] response = roundTrip(request, timeout);
            JsonNode root = json.readTree(response);
            if (root == null || !root.isObject() || root.size() < 4 || root.size() > 5
                || !root.has("protocol") || !root.has("jobId") || !root.has("status") || !root.has("output")) {
                return PythonWorkerResponse.failure("PROTOCOL_INVALID", "response envelope invalid");
            }
            if (!PROTOCOL.equals(root.path("protocol").asText()) || !job.jobId().equals(root.path("jobId").asText())) {
                return PythonWorkerResponse.failure("PROTOCOL_INVALID", "response identity invalid");
            }
            String status = root.path("status").asText();
            if ("SUCCEEDED".equals(status) && root.path("output").isObject()
                && root.fieldNames().hasNext() && allowedSuccessKeys(root)) {
                Map<String, Object> output = json.convertValue(root.path("output"), Map.class);
                return PythonWorkerResponse.success(output);
            }
            if ("FAILED".equals(status) && root.path("output").isObject()) {
                String code = root.path("output").path("errorCode").asText(null);
                return PythonWorkerResponse.failure(code == null ? "PROTOCOL_INVALID" : code, "worker failure");
            }
            return PythonWorkerResponse.failure("PROTOCOL_INVALID", "unknown worker status");
        } catch (java.util.concurrent.TimeoutException error) {
            return PythonWorkerResponse.failure("TIMEOUT", "worker deadline exceeded");
        } catch (JsonProcessingException error) {
            return PythonWorkerResponse.failure("PROTOCOL_INVALID", "worker response invalid");
        } catch (IOException | RuntimeException error) {
            return PythonWorkerResponse.failure("WORKER_UNAVAILABLE", "worker transport unavailable");
        }
    }

    private Map<String, Object> request(PythonWorkerJob job, AssetReadClient.AssetBytes image) {
        VisionNodeExecutionContext context = job.context();
        var plugin = job.plugin();
        var model = Map.of("id", plugin.modelAssetId(), "sha256", plugin.modelAssetSha256());
        var pluginMap = Map.of("id", plugin.pluginId(), "instanceId", plugin.pluginInstanceId(), "version", plugin.version(),
            "bundleSha256", plugin.bundleSha256(), "profile", plugin.profile(), "modelAsset", model);
        var source = Map.of("deviceId", context.source().deviceId(), "channelId", context.source().channelId());
        var orchestration = Map.of("releaseId", context.orchestration().releaseId(), "graphSha256", context.orchestration().graphSha256());
        var input = Map.of("imageAssetRef", job.imageAssetRef(), "readGrant", job.grant().token(),
            "expiresAt", job.grant().expiresAt().toString(), "sha256", image.sha256(), "contentType", image.contentType(),
            "bytesBase64", Base64.getEncoder().encodeToString(image.bytes()));
        var result = new HashMap<String, Object>();
        result.put("protocol", PROTOCOL); result.put("jobId", job.jobId()); result.put("taskId", context.taskId());
        result.put("executionId", context.executionId()); result.put("attempt", context.attempt()); result.put("frameId", context.frameId());
        result.put("observedAt", context.observedAt().toString()); result.put("fencingToken", context.fencingToken());
        result.put("source", source); result.put("orchestration", orchestration); result.put("plugin", pluginMap);
        result.put("input", Map.of("image", input)); result.put("params", job.params());
        result.put("deadlineAt", java.time.Instant.ofEpochMilli(job.deadlineEpochMillis()).toString());
        return result;
    }

    private byte[] roundTrip(byte[] request, Duration timeout) throws IOException, java.util.concurrent.TimeoutException {
        long deadline = System.nanoTime() + timeout.toNanos();
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX); Selector selector = Selector.open()) {
            channel.configureBlocking(false);
            SelectionKey key = channel.register(selector, 0);
            if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
                do { await(selector, key, SelectionKey.OP_CONNECT, deadline); } while (!channel.finishConnect());
            }
            write(channel, selector, key, framed(request), deadline);
            ByteBuffer header = ByteBuffer.allocate(4);
            read(channel, selector, key, header, deadline);
            int length = header.flip().getInt();
            if (length < 2 || length > MAX_FRAME) throw new IOException("invalid worker frame");
            ByteBuffer body = ByteBuffer.allocate(length);
            read(channel, selector, key, body, deadline);
            return body.array();
        }
    }

    private static ByteBuffer framed(byte[] request) { return ByteBuffer.allocate(4 + request.length).putInt(request.length).put(request).flip(); }
    private static void write(SocketChannel channel, Selector selector, SelectionKey key, ByteBuffer data, long deadline)
        throws IOException, java.util.concurrent.TimeoutException {
        while (data.hasRemaining()) { if (channel.write(data) == 0) await(selector, key, SelectionKey.OP_WRITE, deadline); }
    }
    private static void read(SocketChannel channel, Selector selector, SelectionKey key, ByteBuffer data, long deadline)
        throws IOException, java.util.concurrent.TimeoutException {
        while (data.hasRemaining()) { int n = channel.read(data); if (n < 0) throw new IOException("worker eof"); if (n == 0) await(selector, key, SelectionKey.OP_READ, deadline); }
    }
    private static void await(Selector selector, SelectionKey key, int operation, long deadline)
        throws IOException, java.util.concurrent.TimeoutException {
        long left = deadline - System.nanoTime();
        if (left <= 0 || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.TimeoutException();
        key.interestOps(operation);
        if (selector.select(Math.max(1, left / 1_000_000)) == 0) throw new java.util.concurrent.TimeoutException();
        selector.selectedKeys().clear();
    }
    private static boolean allowedSuccessKeys(JsonNode root) {
        var names = new java.util.HashSet<String>();
        root.fieldNames().forEachRemaining(names::add);
        return names.equals(Set.of("protocol", "jobId", "status", "output"))
            || names.equals(Set.of("protocol", "jobId", "status", "output", "runtime"));
    }
    private void verifySocket() throws IOException {
        if (!socket.isAbsolute() || !socket.normalize().equals(socket) || socket.getParent() == null
            || !Files.isDirectory(socket.getParent(), LinkOption.NOFOLLOW_LINKS)
            || !Files.isSameFile(socket.getParent(), socket.getParent())
            || !Files.getPosixFilePermissions(socket.getParent(), LinkOption.NOFOLLOW_LINKS)
                .equals(PosixFilePermissions.fromString("rwx------"))
            || !Files.getOwner(socket.getParent(), LinkOption.NOFOLLOW_LINKS).getName().equals(System.getProperty("user.name"))) {
            throw new IOException("unsafe socket");
        }
        if (!Files.exists(socket, LinkOption.NOFOLLOW_LINKS)) throw new IOException("worker socket missing");
        Set<PosixFilePermission> mode = Files.getPosixFilePermissions(socket, LinkOption.NOFOLLOW_LINKS);
        if (!mode.equals(PosixFilePermissions.fromString("rw-------"))
            || !Files.getOwner(socket, LinkOption.NOFOLLOW_LINKS).getName().equals(System.getProperty("user.name"))) {
            throw new IOException("unsafe socket mode");
        }
    }
}
