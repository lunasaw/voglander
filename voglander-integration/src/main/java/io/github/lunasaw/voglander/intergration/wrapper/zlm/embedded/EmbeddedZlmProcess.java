package io.github.lunasaw.voglander.intergration.wrapper.zlm.embedded;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.zlm.entity.PlayUrl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Slf4j
@Component
public class EmbeddedZlmProcess {
    public static final String HOST = "http://127.0.0.1:28082";
    private static final int RTC_PORT = 28000;
    private static final String LOOPBACK = "127.0.0.1";
    private static final String BUNDLE = "/embedded-zlm/macos-arm64/";
    private static final Properties RELEASE = release();
    public static final String SERVER_ID = "zlm-embedded";
    private final boolean enabled;
    private final boolean hooks;
    private final boolean autoStart;
    private final String secret;
    private final String mediaIp;
    private final String platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
    private final String issue = platformIssue(System.getProperty("os.name"), System.getProperty("os.arch"),
        System.getProperty("os.version"));
    private volatile String binaryIssue;
    private volatile boolean checked;

    public EmbeddedZlmProcess(boolean enabled, boolean hooks, String secret, String lanIp) {
        this(enabled, hooks, secret, lanIp, new org.springframework.core.env.StandardEnvironment());
    }

    @Autowired
    public EmbeddedZlmProcess(@Value("${zlm.enable:false}") boolean enabled,
            @Value("${zlm.hook-enable:false}") boolean hooks, @Value("${local.zlm.secret:zlm}") String secret,
            @Value("${local.zlm.embedded.lan-ip:}") String lanIp, Environment environment) {
        this.autoStart = environment.getProperty("local.zlm.embedded.auto-start", Boolean.class,
            !environment.matchesProfiles("test"));
        this.enabled = enabled;
        this.hooks = hooks;
        this.secret = secret;
        this.mediaIp = mediaAddress(lanIp);
    }

    static String mediaAddress(String lanIp) {
        if (lanIp == null || lanIp.isBlank() || LOOPBACK.equals(lanIp)) return LOOPBACK;
        if (lanIp.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}")) {
            try {
                var address = InetAddress.getByName(lanIp);
                if (address.isSiteLocalAddress()) return address.getHostAddress();
            } catch (UnknownHostException ignored) {
                // Report invalid configuration before generating an INI or starting a listener.
            }
        }
        throw new IllegalArgumentException("local.zlm.embedded.lan-ip must be a private IPv4 address");
    }

    private static String bindAddress(String mediaIp) {
        return LOOPBACK.equals(mediaIp) ? LOOPBACK : "0.0.0.0";
    }

    /** The SDK builds playback URLs from the control address, which stays on loopback. */
    public PlayUrl playbackUrls(String serverId, PlayUrl original) {
        if (original == null || LOOPBACK.equals(mediaIp) || !SERVER_ID.equals(serverId)) return original;
        var urls = new PlayUrl();
        urls.setRtsp(advertise(original.getRtsp()));
        urls.setRtmp(advertise(original.getRtmp()));
        urls.setHttpFlv(advertise(original.getHttpFlv()));
        urls.setWsFlv(advertise(original.getWsFlv()));
        urls.setHls(advertise(original.getHls()));
        urls.setHttpTs(advertise(original.getHttpTs()));
        urls.setWsTs(advertise(original.getWsTs()));
        urls.setHttpFmp4(advertise(original.getHttpFmp4()));
        urls.setWsFmp4(advertise(original.getWsFmp4()));
        return urls;
    }

    private String advertise(String url) {
        if (url == null || url.isBlank()) return url;
        URI uri = URI.create(url);
        if (!LOOPBACK.equals(uri.getHost()) || uri.getRawUserInfo() != null) return url;
        return UriComponentsBuilder.fromUri(uri).host(mediaIp).build(true).toUriString();
    }

    private static Properties release() {
        var properties = new Properties();
        try (var in = EmbeddedZlmProcess.class.getResourceAsStream(BUNDLE + "release.properties")) {
            if (in != null) properties.load(in);
        } catch (IOException ignored) {
            // Without a release digest no executable can pass verification.
        }
        return properties;
    }

    static String platform(String os, String arch) {
        String name = os.toLowerCase(Locale.ROOT);
        String cpu = arch.toLowerCase(Locale.ROOT);
        if (name.equals("mac os x") || name.equals("macos")) name = "macos";
        if (name.startsWith("windows")) name = "windows";
        if (cpu.equals("aarch64")) cpu = "arm64";
        if (cpu.equals("amd64")) cpu = "x86_64";
        return name.replace(' ', '-') + "-" + cpu;
    }

    static String platformIssue(String os, String arch, String version) {
        if (!"macos-arm64".equals(platform(os, arch))) return "UNSUPPORTED_PLATFORM";
        try {
            return Integer.parseInt(version.split("\\.")[0]) >= Integer.parseInt(RELEASE.getProperty("minimum.macos", "26"))
                ? null : "MACOS_TOO_OLD";
        } catch (NumberFormatException e) {
            return "MACOS_TOO_OLD";
        }
    }

    public String platform() {
        return platform;
    }

    public boolean enabledByDefault() {
        return autoStart && enabled && hooks && supported();
    }

    public boolean supported() {
        return issue == null;
    }

    static boolean validBinary(InputStream in) throws IOException {
        try (var digest = new DigestInputStream(in, MessageDigest.getInstance("SHA-256"))) {
            digest.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(digest.getMessageDigest().digest()).equals(RELEASE.getProperty("zlm.macos.arm64.sha256"));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public String packageIssue() {
        if (issue != null) return issue;
        if (!checked) {
            try (var in = getClass().getResourceAsStream(BUNDLE + "MediaServer")) {
                binaryIssue = in == null ? "BINARY_MISSING" : validBinary(in) ? null : "BINARY_INVALID";
            } catch (IOException e) {
                binaryIssue = "BINARY_INVALID";
            }
            checked = true;
        }
        return binaryIssue;
    }

    public String preflight() {
        String problem = packageIssue();
        if (problem != null) return problem;
        if (!enabled) return "ZLM_DISABLED";
        if (!hooks) return "HOOK_DISABLED";
        String bind = bindAddress(mediaIp);
        try {
            for (int port : new int[] {28082, 28554, 21935, 21000, RTC_PORT}) {
                try (var socket = new ServerSocket()) {
                    socket.bind(new InetSocketAddress(bind, port));
                }
            }
            for (int port : new int[] {21000, RTC_PORT}) {
                try (var udp = new DatagramSocket(null)) {
                    udp.bind(new InetSocketAddress(bind, port));
                }
            }
            return null;
        } catch (IOException e) {
            return "PORT_IN_USE";
        }
    }

    public Child launch(String callback) throws IOException {
        if (packageIssue() != null) throw new IOException("Embedded ZLM is unavailable");
        Path dir = Files.createTempDirectory("voglander-zlm-");
        try {
            Path binary = dir.resolve("MediaServer");
            try (var in = getClass().getResourceAsStream(BUNDLE + "MediaServer")) {
                Files.copy(in, binary);
            }
            if (!validBinary(Files.newInputStream(binary))) throw new IOException("Invalid embedded ZLM binary");
            Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("r-x------"));
            Files.createDirectory(dir.resolve("www"));
            var ini = Files.createFile(dir.resolve("config.ini"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(ini, configuration(SERVER_ID, secret, callback, dir, mediaIp));
            var builder = new ProcessBuilder(binary.toString(), "-c", ini.toString(), "-t", "2").directory(dir.toFile());
            builder.environment().clear();
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            return new Child(builder.start(), dir, secret);
        } catch (IOException | RuntimeException e) {
            cleanup(dir);
            throw e;
        }
    }

    static String configuration(String id, String secret, String callback, Path dir) {
        return configuration(id, secret, callback, dir, LOOPBACK);
    }

    static String configuration(String id, String secret, String callback, Path dir, String mediaIp) {
        String hook = callback + "/index/hook/";
        return """
            [api]
            apiDebug=0
            secret=%s
            [general]
            mediaServerId=%s
            listen_ip=%6$s
            [http]
            port=28082
            sslport=0
            dirMenu=0
            allow_ip_range=127.0.0.1
            rootPath=%s
            [rtsp]
            port=28554
            sslport=0
            [rtmp]
            port=21935
            sslport=0
            [rtp_proxy]
            port=21000
            port_range=32000-32063
            [shell]
            port=0
            [rtc]
            externIP=%7$s
            port=%8$d
            tcpPort=%8$d
            signalingPort=0
            signalingSslPort=0
            icePort=0
            iceTcpPort=0
            [srt]
            port=0
            [onvif]
            port=0
            [protocol]
            mp4_save_path=%s
            [hook]
            enable=1
            on_stream_changed=%5$son_stream_changed
            on_stream_none_reader=%5$son_stream_none_reader
            on_send_rtp_stopped=%5$son_send_rtp_stopped
            on_rtp_server_timeout=%5$son_rtp_server_timeout
            on_record_mp4=%5$son_record_mp4
            on_server_started=%5$son_server_started
            on_server_keepalive=%5$son_server_keepalive
            on_server_exited=%5$son_server_exited
            """.formatted(secret, id, dir.resolve("www"),
                Path.of(System.getProperty("user.home"), ".voglander", "recordings"), hook,
                bindAddress(mediaIp), mediaIp, RTC_PORT);
    }

    private static void cleanup(Path dir) {
        try (var files = Files.walk(dir)) {
            for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("内置 ZLM 运行目录清理失败");
        }
    }

    public static class Child {
        private static final HttpClient HTTP = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(1)).version(HttpClient.Version.HTTP_1_1).build();
        private final Process process;
        private final Path directory;
        private final String secret;

        Child(Process process, Path directory, String secret) {
            this.process = process;
            this.directory = directory;
            this.secret = secret;
        }

        public boolean alive() {
            return process.isAlive();
        }

        public void onExit(Runnable callback) {
            process.onExit().thenRun(callback);
        }

        public boolean healthy() {
            try {
                var request = HttpRequest.newBuilder(URI.create(HOST + "/index/api/getServerConfig"))
                    .timeout(Duration.ofSeconds(1)).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("secret=" + URLEncoder.encode(secret, StandardCharsets.UTF_8))).build();
                var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) return false;
                var body = JSON.parseObject(response.body());
                if (!Integer.valueOf(0).equals(body.getInteger("code"))) return false;
                var config = body.getJSONArray("data").getJSONObject(0);
                return SERVER_ID.equals(config.getString("general.mediaServerId")) && config.getIntValue("http.port") == 28082
                    && config.getIntValue("rtc.port") == RTC_PORT && config.getIntValue("rtc.tcpPort") == RTC_PORT
                    && directory.resolve("www").toString().equals(config.getString("http.rootPath")) && alive();
            } catch (IOException | RuntimeException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        public boolean stop() {
            try {
                process.destroy();
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    if (!process.waitFor(2, TimeUnit.SECONDS)) return false;
                }
                if (alive()) return false;
                cleanup(directory);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (RuntimeException e) {
                return false;
            }
        }
    }
}
