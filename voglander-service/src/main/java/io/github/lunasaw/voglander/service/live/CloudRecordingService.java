package io.github.lunasaw.voglander.service.live;

import com.alibaba.fastjson2.JSON;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Single-site archive of finalized recordings produced by the local ZLM node. */
@Slf4j
@Service
@ConditionalOnProperty(name = "voglander.cloud-recordings.enabled", havingValue = "true")
public final class CloudRecordingService {
    private static final Pattern LIVE = Pattern.compile("gb_live_[0-9]{20}_[0-9]{20}");
    private static final Pattern ONVIF = Pattern.compile("onvif_cloud_[0-9a-f]{32}");
    private static final Pattern ONVIF_LAB = Pattern.compile("onvif_lab_[0-9a-f]{32}");
    private static final String ONVIF_APP = "onvif-cloud";
    private static final String ONVIF_LAB_APP = "onvif-cloud-lab";
    private static final String VHOST = "__defaultVhost__";
    static final Pattern FILE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}-[0-9]{2}-[0-9]{2}-[0-9]{2}-[0-9]{1,10}\\.mp4");
    static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd-HH-mm-ss");
    static final int CLIP_LIMIT = 201;
    static final int TIMELINE_SCAN_LIMIT = 2048;
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private final Path root;
    private final ZoneId zone;
    private final byte[] signingKey;
    private final int segmentSeconds;
    private final String mediaSecret;
    private final int port;
    private final java.util.concurrent.locks.ReentrantLock onvifStart = new java.util.concurrent.locks.ReentrantLock();
    private final Object[] locks = new Object[64];

    @Autowired
    public CloudRecordingService(@Value("${voglander.cloud-recordings.path:/recordings}") String path,
                                 @Value("${VOG_JWT_SECRET}") String signingKey,
                                 @Value("${voglander.cloud-recordings.segment-seconds:60}") int segmentSeconds,
                                 @Value("${VOG_ZLM_SECRET:${local.zlm.secret}}") String mediaSecret,
                                 @Value("${local.zlm.port:18082}") int port) {
        this(Path.of(path), ZoneId.systemDefault(), signingKey, segmentSeconds, mediaSecret, port);
    }

    CloudRecordingService(Path root, ZoneId zone, String signingKey, int segmentSeconds) {
        this(root, zone, signingKey, segmentSeconds, "", 18082);
    }

    CloudRecordingService(Path root, ZoneId zone, String signingKey, int segmentSeconds, String mediaSecret, int port) {
        if (signingKey.length() < 32 || segmentSeconds < 15 || segmentSeconds > 600 || port < 1 || port > 65535) {
            throw new IllegalArgumentException("云录像配置无效");
        }
        this.root = root.toAbsolutePath().normalize();
        this.zone = zone;
        this.signingKey = signingKey.getBytes(StandardCharsets.UTF_8);
        this.segmentSeconds = segmentSeconds;
        this.mediaSecret = mediaSecret;
        this.port = port;
        java.util.Arrays.setAll(locks, i -> new Object());
    }

    public void stop(String node, String stream) {
        reconcile(node, stream, () -> false);
    }

    /** Read the current lease inside the recorder lock, not from a stale start/stop response. */
    public void reconcile(String node, String stream, java.util.function.BooleanSupplier hasViewers) {
        if (!"zlm-product".equals(node) || stream == null || !LIVE.matcher(stream).matches()) return;
        synchronized (locks[Math.floorMod(stream.hashCode(), locks.length)]) {
            try {
                boolean start = hasViewers.getAsBoolean();
                try {
                    if (recorderCall("isRecording", "rtp", stream).getBooleanValue("status") == start) return;
                } catch (IOException check) {
                    // ZLM builds differ on how they report a recorder that does not yet exist.
                    if (!start) throw check;
                }
                var result = recorderCall(start ? "startRecord" : "stopRecord", "rtp", stream);
                if (!result.getBooleanValue("result")) {
                    log.warn("云录像操作未成功，stream={}, start={}", stream, start);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // Log only local operation/status; never an exception containing a URL with a secret.
                log.warn("云录像操作失败，stream={}, detail={}", stream,
                    e.getMessage() != null && e.getMessage().matches("ZLM [a-zA-Z]+ (HTTP|code) -?[0-9]+")
                        ? e.getMessage() : e.getClass().getSimpleName());
            } catch (RuntimeException e) {
                // Recording is separate from live video: never fail a confirmed media session.
                log.warn("云录像操作失败，stream={}, kind={}", stream, e.getClass().getSimpleName());
            }
        }
    }

    public boolean onvifIsRecording(String stream) throws IOException, InterruptedException {
        requireOnvifStream(stream);
        var row = onvifSource(stream);
        return row != null && row.getBooleanValue("isRecordingMP4");
    }

    public void startOnvif(String stream, String source) throws IOException, InterruptedException {
        requireOnvifStream(stream);
        if (source == null || !source.startsWith("rtsp://")) throw new IllegalArgumentException("无效的取流地址");
        if (!onvifStart.tryLock()) throw new IOException("另一项云端录像正在初始化");
        try {
            synchronized (locks[Math.floorMod(stream.hashCode(), locks.length)]) {
                if (onvifIsRecording(stream)) return;
                // Recover an incomplete previous start, but never touch another application or stream.
                removeOnvifProxy(stream);
                var rows = onvifSources(onvifApp(stream), "");
                if (rows != null && rows.size() >= 24) throw new IOException("云端录像连接已满");
                try {
                    call("addStreamProxy", Map.of("vhost", VHOST, "app", onvifApp(stream), "stream", stream,
                        "url", source, "retry_count", "0", "timeout_sec", "5", "auto_close", "0",
                        "enable_mp4", "0", "enable_hls", "0", "enable_rtsp", "1"), 7);
                    for (int attempt = 0; attempt < 10 && onvifSource(stream) == null; attempt++) Thread.sleep(150);
                    if (!recorderCall("startRecord", onvifApp(stream), stream).getBooleanValue("result") || !onvifIsRecording(stream)) {
                        throw new IOException("ZLM 未确认录像启动");
                    }
                } catch (IOException | InterruptedException | RuntimeException error) {
                    try {
                        removeOnvifProxy(stream);
                    } catch (IOException | InterruptedException | RuntimeException cleanup) {
                        if (cleanup instanceof InterruptedException) Thread.currentThread().interrupt();
                        error.addSuppressed(cleanup);
                    }
                    throw error;
                }
            }
        } finally {
            onvifStart.unlock();
        }
    }

    public void stopOnvif(String stream) throws IOException, InterruptedException {
        requireOnvifStream(stream);
        synchronized (locks[Math.floorMod(stream.hashCode(), locks.length)]) {
            if (onvifIsRecording(stream) && !recorderCall("stopRecord", onvifApp(stream), stream).getBooleanValue("result")
                && onvifIsRecording(stream)) {
                throw new IOException("ZLM 未确认录像停止");
            }
            removeOnvifProxy(stream);
            awaitOnvifProxyRemoval(stream);
        }
    }

    private void awaitOnvifProxyRemoval(String stream) throws IOException, InterruptedException {
        // ZLM can accept deletion before its event loop drops the RTSP source.
        // During this window even the read-only getMediaList can fail (no owner poller).
        // Never treat that error as absence: a successful empty read is required.
        IOException lastReadError = null;
        for (int attempt = 0; attempt < 4; attempt++) {
            if (attempt > 0) Thread.sleep(125);
            try {
                if (onvifSource(stream) == null) return;
                lastReadError = null;
            } catch (IOException error) {
                lastReadError = error;
            }
        }
        throw new IOException("ZLM 未确认录像停止和取流释放", lastReadError);
    }

    private com.alibaba.fastjson2.JSONArray onvifSources(String app, String stream) throws IOException, InterruptedException {
        return call("getMediaList", Map.of("vhost", VHOST, "app", app, "schema", "rtsp", "stream", stream), 2)
            .getJSONArray("data");
    }

    private com.alibaba.fastjson2.JSONObject onvifSource(String stream) throws IOException, InterruptedException {
        var rows = onvifSources(onvifApp(stream), stream);
        return rows == null || rows.isEmpty() ? null : rows.getJSONObject(0);
    }

    private void removeOnvifProxy(String stream) throws IOException, InterruptedException {
        // ZLM returns code=0/flag=false when the proxy is already absent.
        call("delStreamProxy", Map.of("key", VHOST + "/" + onvifApp(stream) + "/" + stream), 2);
    }

    private static void requireOnvifStream(String stream) {
        if (stream == null || !isOnvifStream(stream)) throw new IllegalArgumentException("无效的 ONVIF 录像标识");
    }

    private static boolean isOnvifStream(String stream) {
        return ONVIF.matcher(stream).matches() || ONVIF_LAB.matcher(stream).matches();
    }

    private static String onvifApp(String stream) {
        return ONVIF_LAB.matcher(stream).matches() ? ONVIF_LAB_APP : ONVIF_APP;
    }

    private com.alibaba.fastjson2.JSONObject recorderCall(String command, String app, String stream) throws IOException, InterruptedException {
        Map<String, String> args = new HashMap<>(Map.of("type", "1", "vhost", "__defaultVhost__", "app", app, "stream", stream));
        if ("startRecord".equals(command)) {
            args.put("customized_path", root.toString());
            args.put("max_second", Integer.toString(segmentSeconds));
        }
        return call(command, args, 2);
    }

    private com.alibaba.fastjson2.JSONObject call(String command, Map<String, String> params, int timeout) throws IOException, InterruptedException {
        Map<String, String> args = new HashMap<>(params);
        args.put("secret", mediaSecret);
        String query = args.entrySet().stream().map(kv -> kv.getKey() + "=" + URLEncoder.encode(kv.getValue(), StandardCharsets.UTF_8))
            .collect(java.util.stream.Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/index/api/" + command))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .timeout(Duration.ofSeconds(timeout)).POST(HttpRequest.BodyPublishers.ofString(query)).build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("ZLM " + command + " HTTP " + response.statusCode());
        var result = JSON.parseObject(response.body());
        if (result == null || !Integer.valueOf(0).equals(result.getInteger("code"))) throw new IOException("ZLM " + command + " 未成功");
        return result;
    }

    public List<Clip> list(String device, String channel, Instant from, Instant to) throws IOException {
        return scan(stream(device, channel), from, to, false).clips();
    }

    public List<Clip> listOnvif(String stream, Instant from, Instant to) throws IOException {
        requireOnvifStream(stream);
        return scan(stream, from, to, false).clips();
    }

    public Timeline timeline(String device, String channel, Instant from, Instant to) throws IOException {
        return timelineStream(stream(device, channel), from, to);
    }

    public Timeline timelineOnvif(String stream, Instant from, Instant to) throws IOException {
        requireOnvifStream(stream);
        return timelineStream(stream, from, to);
    }

    private Timeline timelineStream(String stream, Instant from, Instant to) throws IOException {
        validateWindow(from, to);
        Instant now = Instant.now();
        if (!from.isBefore(now)) return new Timeline(List.of(), List.of(), true);
        if (to.isAfter(now)) to = now;
        var scan = scan(stream, from, to, true);
        var ordered = scan.clips().stream().sorted(Comparator.comparing(Clip::startedAt)).toList();
        if (!scan.complete()) return new Timeline(ordered, List.of(), false);
        var gaps = new ArrayList<Gap>();
        Instant covered = from;
        for (Clip clip : ordered) {
            if (Duration.between(covered, clip.startedAt()).compareTo(Duration.ofSeconds(1)) > 0) {
                gaps.add(new Gap(covered, clip.startedAt()));
            }
            if (clip.closedAt().isAfter(covered)) covered = clip.closedAt();
        }
        if (covered.isBefore(to) && (ordered.isEmpty() || Duration.between(covered, to).compareTo(Duration.ofSeconds(1)) > 0)) {
            gaps.add(new Gap(covered, to));
        }
        return new Timeline(ordered, List.copyOf(gaps), true);
    }

    static void validateWindow(Instant from, Instant to) {
        if (from == null || to == null || !from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException("请选择不超过 7 天的有效时间段");
        }
    }

    private Scan scan(String stream, Instant from, Instant to, boolean measured) throws IOException {
        validateWindow(from, to);
        var clips = new ArrayList<Clip>();
        boolean complete = !measured || Files.isDirectory(root);
        int inspected = 0;
        LocalDate first = from.atZone(zone).toLocalDate().minusDays(measured ? 2 : 1);
        days: for (LocalDate day = to.atZone(zone).toLocalDate(); !day.isBefore(first); day = day.minusDays(1)) {
            String date = day.toString();
            Path directory = archive(stream).resolve(date);
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                if (measured) complete = false;
                continue;
            }
            try (var files = Files.list(directory)) {
                var entries = files.iterator();
                while (entries.hasNext()) {
                    if (measured && inspected++ == TIMELINE_SCAN_LIMIT) {
                        complete = false;
                        break days;
                    }
                    Path entry = entries.next();
                    String name = entry.getFileName().toString();
                    if (!name.startsWith(date + "-") || !FILE.matcher(name).matches()) continue;
                    try {
                        String key = key(stream, date, name);
                        Instant started = LocalDateTime.parse(name.substring(0, 19), DATE).atZone(zone).toInstant();
                        if (!started.isBefore(to) || (measured && !started.plus(Duration.ofDays(2)).isAfter(from))) continue;
                        Path file = file(parse(key));
                        Instant closed = measured ? started.plus(Mp4ArchiveDuration.read(file)) : Files.getLastModifiedTime(file).toInstant();
                        if (!closed.isAfter(started)) closed = started.plusSeconds(1);
                        if (started.isBefore(to) && closed.isAfter(from)) clips.add(new Clip(key, started, closed, Files.size(file)));
                    } catch (IllegalArgumentException | java.time.DateTimeException | IOException ignored) {
                        if (measured) complete = false;
                        // Invalid, unfinished or concurrently removed file.
                    }
                }
            }
        }
        return new Scan(clips.stream().sorted(Comparator.comparing(Clip::startedAt).reversed().thenComparing(Clip::key)).limit(CLIP_LIMIT).toList(),
            complete && clips.size() <= CLIP_LIMIT);
    }

    public String grant(String device, String channel, String key) throws IOException {
        return grantStream(stream(device, channel), key);
    }

    public String grantOnvif(String stream, String key) throws IOException {
        requireOnvifStream(stream);
        return grantStream(stream, key);
    }

    private String grantStream(String stream, String key) throws IOException {
        var parts = parse(key);
        if (!stream.equals(parts[0])) throw new IllegalArgumentException("录像不属于该通道");
        file(parts);
        long expiry = Instant.now().plusSeconds(900).getEpochSecond();
        return expiry + "." + B64.encodeToString(sign(key, expiry));
    }

    public Path redeem(String key, String ticket) throws IOException {
        var parts = parse(key);
        if (ticket == null || !ticket.matches("[0-9]{1,12}\\.[A-Za-z0-9_-]{43}")) {
            throw new IllegalArgumentException("播放凭证无效");
        }
        String[] t = ticket.split("\\.", 2);
        long expiry = Long.parseLong(t[0]);
        if (Instant.now().getEpochSecond() >= expiry || !MessageDigest.isEqual(sign(key, expiry), Base64.getUrlDecoder().decode(t[1]))) {
            throw new IllegalArgumentException("播放凭证无效或已过期");
        }
        return file(parts);
    }

    private byte[] sign(String key, long expiry) {
        return sign(signingKey, "cloud-recording", key, expiry);
    }

    static byte[] sign(byte[] secret, String scope, String key, long expiry) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal((scope + ":" + key + ":" + expiry).getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path archive(String stream) {
        return root.resolve("record").resolve(isOnvifStream(stream) ? onvifApp(stream) : "rtp").resolve(stream);
    }

    private Path file(String[] parts) throws IOException {
        Path candidate = archive(parts[0]).resolve(parts[1]).resolve(parts[2]);
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("没有已完成的录像");
        Path actual = candidate.toRealPath();
        if (!actual.equals(root.toRealPath().resolve(root.relativize(candidate))) || Files.size(actual) == 0) throw new IllegalArgumentException("录像不可用");
        return actual;
    }

    private static String[] parse(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,160}")) throw new IllegalArgumentException("无效录像标识");
        String[] parts = new String(Base64.getUrlDecoder().decode(key), StandardCharsets.UTF_8).split("/", -1);
        if (parts.length != 3 || (!LIVE.matcher(parts[0]).matches() && !isOnvifStream(parts[0])) || !parts[1].matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
            || !FILE.matcher(parts[2]).matches() || !parts[2].startsWith(parts[1] + "-")) {
            throw new IllegalArgumentException("无效录像标识");
        }
        return parts;
    }

    private static String key(String stream, String day, String file) {
        return B64.encodeToString((stream + "/" + day + "/" + file).getBytes(StandardCharsets.UTF_8));
    }

    static String stream(String device, String channel) {
        if (device == null || channel == null || !device.matches("[0-9]{20}") || !channel.matches("[0-9]{20}")) {
            throw new IllegalArgumentException("无效国标设备或通道");
        }
        return "gb_live_" + device + "_" + channel;
    }

    private record Scan(List<Clip> clips, boolean complete) {}
    public record Gap(Instant from, Instant to) {}
    public record Timeline(List<Clip> segments, List<Gap> gaps, boolean complete) {}
    public record Clip(String key, Instant startedAt, Instant closedAt, long bytes) {}
}
