package io.github.lunasaw.voglander.service.vision.python;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.JSONWriter;
import io.github.lunasaw.voglander.client.vision.AssetReadClient;
import io.github.lunasaw.voglander.client.vision.PythonWorkerTransport;
import io.github.lunasaw.voglander.client.vision.VisionNodeExecutionContext;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Length-prefixed JSON over an owner-only Unix socket. No network fallback exists. */
public final class UdsPythonWorkerTransport implements PythonWorkerTransport {
    private static final String PROTOCOL = "voglander.vision.runtime.v1";
    private static final int MAX_FRAME = 16 * 1024 * 1024;
    private static final Set<String> ENVELOPE = Set.of("protocol", "jobId", "status", "output");
    private static final Set<String> WITH_RUNTIME = Set.of("protocol", "jobId", "status", "output", "runtime");
    // FastJSON2 also accepts non-JSON escapes, control characters and extended number literals.
    // Limit the v1 wire tokens before decoding. Possessive repetitions keep the scan linear.
    private static final Pattern WIRE_TOKENS = Pattern.compile(
        "(?:[{}:, \\t\\r\\n]++|true|false|null"
            + "|\"(?:[^\"\\\\\\x00-\\x1f]++|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+\""
            + "|(?=[0-9eE+.-]{1,1000}[ \\t\\r\\n,}])-?(?:0|[1-9][0-9]*+)(?:\\.[0-9]++)?(?:[eE][+-]?[0-9]++)?(?=[ \\t\\r\\n,}]))*+");

    private final AssetReadClient assets;
    private final Path socket;
    private final int maxImageBytes;
    private final Clock clock;

    public UdsPythonWorkerTransport(AssetReadClient assets, Path socket, int maxImageBytes) {
        this(assets, socket, maxImageBytes, Clock.systemUTC());
    }

    UdsPythonWorkerTransport(AssetReadClient assets, Path socket, int maxImageBytes, Clock clock) {
        this.assets = Objects.requireNonNull(assets);
        this.socket = Objects.requireNonNull(socket);
        this.maxImageBytes = maxImageBytes;
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout) {
        return execute(job, timeout, () -> { });
    }

    @Override
    public PythonWorkerResponse execute(PythonWorkerJob job, Duration timeout, Runnable checkActive) {
        if (job == null || timeout == null || timeout.isNegative() || timeout.isZero()
            || job.grant().fencingToken() != job.context().fencingToken()) {
            return PythonWorkerResponse.failure("PROTOCOL_INVALID", "invalid job");
        }
        if (!job.grant().isValid(clock)) return PythonWorkerResponse.failure("GRANT_EXPIRED", "grant expired");
        try {
            var params = VisionPythonPluginExecutor.normalizedParams(job.params());
            if (params == null) return PythonWorkerResponse.failure("PROTOCOL_INVALID", "invalid params");
            long remaining = TimeUnit.MILLISECONDS.toNanos(job.deadlineEpochMillis() - clock.millis());
            var deadline = new JobDeadline(Math.min(remaining, timeout.toNanos()), checkActive);
            deadline.check();
            verifySocket();
            AssetReadClient.AssetBytes image;
            try {
                image = assets.read(job.imageAssetRef(), job.grant());
            } catch (FileNotFoundException missing) {
                return PythonWorkerResponse.failure("ASSET_NOT_READY", "asset unavailable");
            } catch (IOException unavailable) {
                return PythonWorkerResponse.failure("ASSET_READ_FAILED", "asset unavailable");
            }
            deadline.check();
            byte[] bytes = image == null ? null : image.bytes();
            if (bytes == null || bytes.length == 0 || bytes.length > maxImageBytes) {
                return PythonWorkerResponse.failure("ASSET_READ_FAILED", "asset unavailable");
            }
            if (bytes.length > MAX_FRAME / 4 * 3) return PythonWorkerResponse.failure("PROTOCOL_INVALID", "request too large");
            byte[] request = JSON.toJSONBytes(request(job, image, bytes, params), JSONWriter.Feature.WriteByteArrayAsBase64);
            if (request.length > MAX_FRAME) return PythonWorkerResponse.failure("PROTOCOL_INVALID", "request too large");
            if (!job.grant().isValid(clock)) return PythonWorkerResponse.failure("GRANT_EXPIRED", "grant expired");
            byte[] response = roundTrip(request, deadline);
            var result = decode(job, response);
            deadline.check();
            return result;
        } catch (CancellationException aborted) {
            throw aborted;
        } catch (TimeoutException error) {
            return PythonWorkerResponse.failure("TIMEOUT", "worker deadline exceeded");
        } catch (JSONException | CharacterCodingException error) {
            return PythonWorkerResponse.failure("PROTOCOL_INVALID", "worker frame invalid");
        } catch (IOException | RuntimeException error) {
            return PythonWorkerResponse.failure("WORKER_UNAVAILABLE", "worker transport unavailable");
        }
    }

    private PythonWorkerResponse decode(PythonWorkerJob job, byte[] response) throws CharacterCodingException {
        String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response)).toString();
        if (!WIRE_TOKENS.matcher(text).matches()) throw new JSONException("invalid worker token");
        var context = new JSONReader.Context(JSONReader.Feature.DisableReferenceDetect);
        context.setObjectSupplier(WorkerObject::new);
        context.setMaxLevel(2); // Only the envelope and its flat output/runtime objects.
        // Check separators and trailing content after the depth-bounded read.
        if (!(JSON.parse(text, context) instanceof WorkerObject root) || !JSON.isValidObject(text)
            || !(root.keySet().equals(ENVELOPE) || root.keySet().equals(WITH_RUNTIME) && root.get("runtime") instanceof WorkerObject)
            || !PROTOCOL.equals(root.get("protocol")) || !job.jobId().equals(root.get("jobId"))
            || !(root.get("output") instanceof WorkerObject output)) {
            return PythonWorkerResponse.failure("PROTOCOL_INVALID", "response envelope invalid");
        }
        if ("SUCCEEDED".equals(root.get("status"))) {
            var validated = VisionPythonPluginExecutor.normalizedOutput(output, job.imageAssetRef(), clock);
            return validated == null ? PythonWorkerResponse.failure("OUTPUT_INVALID", "worker output invalid")
                : PythonWorkerResponse.success(validated);
        }
        if ("FAILED".equals(root.get("status")) && output.size() == 1 && output.get("errorCode") instanceof String code) {
            return PythonWorkerResponse.failure(VisionPythonPluginExecutor.safeErrorCode(code), "worker failure");
        }
        return PythonWorkerResponse.failure("PROTOCOL_INVALID", "worker status invalid");
    }

    /** Reject a second decoded name even when the first value was null. Never accumulate unknown fields. */
    private static final class WorkerObject extends HashMap<String, Object> {
        @Override
        public Object put(String key, Object value) {
            if (size() >= WITH_RUNTIME.size() || containsKey(key)
                || value instanceof Number number && !Double.isFinite(number.doubleValue())) {
                throw new JSONException("invalid worker field");
            }
            return super.put(key, value);
        }
    }

    private static Map<String, Object> request(PythonWorkerJob job, AssetReadClient.AssetBytes image,
                                               byte[] bytes, Map<String, Object> params) {
        VisionNodeExecutionContext context = job.context();
        var plugin = job.plugin();
        var model = Map.of("id", plugin.modelAssetId(), "sha256", plugin.modelAssetSha256());
        var pluginMap = Map.of("id", plugin.pluginId(), "instanceId", plugin.pluginInstanceId(), "version", plugin.version(),
            "bundleSha256", plugin.bundleSha256(), "profile", plugin.profile(), "modelAsset", model);
        var source = Map.of("deviceId", context.source().deviceId(), "channelId", context.source().channelId());
        var orchestration = Map.of("releaseId", context.orchestration().releaseId(), "graphSha256", context.orchestration().graphSha256());
        var input = Map.of("imageAssetRef", job.imageAssetRef(), "readGrant", job.grant().token(),
            "expiresAt", job.grant().expiresAt().toString(), "sha256", image.sha256(), "contentType", image.contentType(),
            "bytesBase64", bytes);
        var result = new HashMap<String, Object>();
        result.put("protocol", PROTOCOL);
        result.put("jobId", job.jobId());
        result.put("taskId", context.taskId());
        result.put("executionId", context.executionId());
        result.put("attempt", context.attempt());
        result.put("frameId", context.frameId());
        result.put("observedAt", context.observedAt().toString());
        result.put("fencingToken", context.fencingToken());
        result.put("source", source);
        result.put("orchestration", orchestration);
        result.put("plugin", pluginMap);
        result.put("input", Map.of("image", input));
        result.put("params", params);
        result.put("deadlineAt", Instant.ofEpochMilli(job.deadlineEpochMillis()).toString());
        return result;
    }

    private byte[] roundTrip(byte[] request, JobDeadline deadline) throws IOException, TimeoutException {
        deadline.check();
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX); Selector selector = Selector.open()) {
            channel.configureBlocking(false);
            SelectionKey key = channel.register(selector, 0);
            if (!channel.connect(UnixDomainSocketAddress.of(socket))) {
                do {
                    await(selector, key, SelectionKey.OP_CONNECT, deadline);
                } while (!channel.finishConnect());
            }
            ByteBuffer header = ByteBuffer.allocate(Integer.BYTES);
            write(channel, selector, key, header.putInt(request.length).flip(), deadline);
            write(channel, selector, key, ByteBuffer.wrap(request), deadline);
            read(channel, selector, key, header.clear(), deadline);
            int length = header.flip().getInt();
            if (length < 2 || length > MAX_FRAME) throw new JSONException("invalid worker frame");
            ByteBuffer body = ByteBuffer.allocate(length);
            read(channel, selector, key, body, deadline);
            return body.array();
        }
    }

    private static void write(SocketChannel channel, Selector selector, SelectionKey key, ByteBuffer data, JobDeadline deadline)
        throws IOException, TimeoutException {
        while (data.hasRemaining()) {
            deadline.check();
            if (channel.write(data) == 0) await(selector, key, SelectionKey.OP_WRITE, deadline);
        }
    }

    private static void read(SocketChannel channel, Selector selector, SelectionKey key, ByteBuffer data, JobDeadline deadline)
        throws IOException, TimeoutException {
        while (data.hasRemaining()) {
            deadline.check();
            int count = channel.read(data);
            if (count < 0) throw new IOException("worker eof");
            if (count == 0) await(selector, key, SelectionKey.OP_READ, deadline);
        }
    }

    private static void await(Selector selector, SelectionKey key, int operation, JobDeadline deadline)
        throws IOException, TimeoutException {
        key.interestOps(operation);
        long left;
        do {
            left = deadline.check();
        } while (selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left))) == 0);
        selector.selectedKeys().clear();
    }

    // Keep the handler on its own thread so the cancellation token and lease stay with the claim.
    // A partial response or spurious selector wakeup must not reset the poll interval or the deadline.
    private static final class JobDeadline {
        private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
        private final long end;
        private final Runnable checkActive;
        private long nextPoll;

        private JobDeadline(long budget, Runnable checkActive) {
            long now = System.nanoTime();
            this.end = now + budget;
            this.checkActive = checkActive;
            this.nextPoll = now + POLL_NANOS;
        }

        long check() throws TimeoutException {
            long now = System.nanoTime();
            if (now - nextPoll >= 0) {
                checkActive.run();
                now = System.nanoTime();
                nextPoll = now + POLL_NANOS;
            }
            if (end - now <= 0 || Thread.currentThread().isInterrupted()) throw new TimeoutException();
            return Math.min(end - now, nextPoll - now);
        }
    }

    private void verifySocket() throws IOException {
        if (!socket.isAbsolute() || !socket.normalize().equals(socket) || socket.getParent() == null
            || !Files.isDirectory(socket.getParent(), LinkOption.NOFOLLOW_LINKS)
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
