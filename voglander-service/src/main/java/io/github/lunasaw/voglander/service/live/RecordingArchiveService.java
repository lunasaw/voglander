package io.github.lunasaw.voglander.service.live;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import io.github.lunasaw.voglander.common.enums.DeviceAgreementEnum;
import io.github.lunasaw.voglander.manager.manager.DeviceChannelManager;
import io.github.lunasaw.voglander.manager.manager.DeviceManager;
import io.github.lunasaw.voglander.manager.manager.OnvifDeviceManager;
import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager;
import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager.Segment;
import io.github.lunasaw.voglander.manager.manager.UserManager;
import io.github.lunasaw.voglander.service.live.RecordingArchiveFiles.Source;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@Slf4j
@ConditionalOnProperty(name = "voglander.recording-archives.enabled", havingValue = "true")
public class RecordingArchiveService {
    private static final String KEY = "[0-9a-f]{64}";
    private final RecordingArchiveManager index;
    private final RecordingArchiveFiles files;
    private final UserManager users;
    private final DeviceManager devices;
    private final DeviceChannelManager channels;
    private final OnvifDeviceManager cameras;
    private final Clock clock;
    private final byte[] secret;

    @Autowired
    RecordingArchiveService(RecordingArchiveManager index, RecordingArchiveFiles files, UserManager users,
        DeviceManager devices, DeviceChannelManager channels, OnvifDeviceManager cameras,
        @Value("${VOG_JWT_SECRET}") String secret) {
        this(index, files, users, devices, channels, cameras, secret, Clock.systemUTC());
    }

    RecordingArchiveService(RecordingArchiveManager index, RecordingArchiveFiles files, UserManager users,
        DeviceManager devices, DeviceChannelManager channels, OnvifDeviceManager cameras, String secret, Clock clock) {
        if (secret.length() < 32) throw new IllegalStateException("Invalid archive signing configuration");
        this.index = index;
        this.files = files;
        this.users = users;
        this.devices = devices;
        this.channels = channels;
        this.cameras = cameras;
        this.clock = clock;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public record Window(String node, String device, String channel, long from, long to) {
        public Window {
            if (from < 0 || to > 253402300799999L) throw new IllegalArgumentException();
            CloudRecordingService.validateWindow(Instant.ofEpochMilli(from), Instant.ofEpochMilli(to));
        }
    }

    public record Indexed(int indexed, boolean complete) {}
    public record Gap(long from, long to) {}
    public record Result(List<Segment> segments, boolean complete, List<Gap> gaps) {}
    public record Grant(String ticket, long expiresAt) {}

    public Indexed index(Window window) throws IOException {
        String owner = owner(window.device(), window.channel());
        String node = window.node();
        if (node == null || node.isBlank() || node.length() > 128) throw new IllegalArgumentException();
        if (owner != null && !owner.equals(node)) throw new NoSuchElementException();
        var source = files.source(node);
        var scan = files.scan(source, window.device(), window.channel(), window.from(), window.to(), clock.millis());
        if (!source.equals(files.source(node)) || !java.util.Objects.equals(owner, owner(window.device(), window.channel()))) {
            throw new NoSuchElementException();
        }
        index.publish(scanKey(source, window), node, window.device(), window.channel(), window.from(), window.to(),
            scan.rows(), scan.complete());
        return new Indexed(scan.rows().size(), scan.complete());
    }

    public Result search(Window window, String afterKey, boolean timeline) throws IOException {
        String owner = owner(window.device(), window.channel());
        if (window.node() != null && (window.node().isBlank() || window.node().length() > 128)) throw new IllegalArgumentException();
        if (owner != null && window.node() != null && !owner.equals(window.node())) throw new NoSuchElementException();
        String selected = owner == null ? window.node() : owner;
        List<String> nodes = selected == null ? files.nodeIds() : List.of(selected);
        Map<String, Source> sources = new LinkedHashMap<>();
        boolean complete = true;
        for (String node : nodes) {
            try {
                var source = files.source(node);
                sources.put(node, source);
                complete &= index.covered(scanKey(source, window));
            } catch (IOException | NoSuchElementException unavailable) {
                if (selected != null) throw unavailable;
                complete = false;
            }
        }
        if (sources.isEmpty()) throw new IOException("No usable archive mount");
        var after = afterKey == null ? null : lookup(afterKey, window.device(), window.channel());
        if (after != null && (!sources.containsKey(after.nodeId()) || after.closedAt() <= window.from()
            || after.startedAt() >= window.to() || !files.belongs(sources.get(after.nodeId()), after))) {
            throw new IllegalArgumentException();
        }
        var page = index.search(List.copyOf(sources.keySet()), window.device(), window.channel(), window.from(),
            window.to(), after, CloudRecordingService.CLIP_LIMIT + 1);
        var result = new ArrayList<Segment>();
        for (var row : page) {
            if (result.size() >= CloudRecordingService.CLIP_LIMIT) {
                complete = false;
                break;
            }
            var source = sources.get(row.nodeId());
            if (source == null || !row.deviceId().equals(window.device()) || !row.channelId().equals(window.channel())
                || !files.belongs(source, row)) {
                complete = false;
                continue;
            }
            result.add(row);
        }
        return new Result(List.copyOf(result), complete, timeline && complete && after == null
            ? gaps(result, window.from(), Math.min(window.to(), clock.millis())) : List.of());
    }

    private static List<Gap> gaps(List<Segment> segments, long from, long to) {
        var gaps = new ArrayList<Gap>();
        long covered = from;
        for (var row : segments) {
            if (covered < row.startedAt()) gaps.add(new Gap(covered, row.startedAt()));
            covered = Math.max(covered, row.closedAt());
        }
        if (covered < to) gaps.add(new Gap(covered, to));
        return List.copyOf(gaps);
    }

    private static String scanKey(Source source, Window window) {
        return RecordingArchiveFiles.hash(String.join("\n", source.node(), Long.toString(source.pk()), source.mountIdentity(),
            source.zone().getId(), window.device(), window.channel(), Long.toString(window.from()), Long.toString(window.to())));
    }

    /** Return the single registered ONVIF node, or null for a verified GB channel which may span multiple nodes. */
    private String owner(String device, String channel) {
        if (!users.hasEnabledUserGrant(1L, "Device:Cmd:Live")) throw new SecurityException();
        if (device == null || channel == null || channel.isBlank() || channel.length() > 256
            || channel.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
        if (device.matches("[0-9]{20}")) {
            if (!channel.matches("[0-9]{20}")) throw new IllegalArgumentException();
            var recorded = devices.getDtoByDeviceId(device);
            var type = recorded == null ? null : DeviceAgreementEnum.getByType(recorded.getType());
            if ((type != DeviceAgreementEnum.GB28181_IPC && type != DeviceAgreementEnum.GB28181_NVR)
                || !device.equals(recorded.getDeviceId())) throw new NoSuchElementException();
            var listed = channels.getDtoByDeviceId(device, channel);
            if (listed == null || !device.equals(listed.getDeviceId()) || !channel.equals(listed.getChannelId())) {
                throw new NoSuchElementException();
            }
            return null;
        }
        if (!device.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
            throw new IllegalArgumentException();
        }
        if (!users.hasEnabledUserGrant(1L, "Media:Onvif:List")
            || !users.hasEnabledUserGrant(1L, "Media:Onvif:Operate")) throw new SecurityException();
        var camera = cameras.get(device);
        if (camera == null || !device.equals(camera.id()) || camera.node() == null || camera.node().isBlank()) {
            throw new NoSuchElementException();
        }
        return camera.node();
    }

    private Segment lookup(String key, String device, String channel) {
        if (key == null || !key.matches(KEY)) throw new IllegalArgumentException();
        var row = index.find(key);
        if (row == null || !row.key().equals(key) || !"ACTIVE".equals(row.state())
            || !row.deviceId().equals(device) || !row.channelId().equals(channel)) throw new NoSuchElementException();
        return row;
    }

    public Grant grant(String node, String device, String channel, String key) {
        String owner = owner(device, channel);
        if (node == null || node.isBlank() || node.length() > 128) throw new IllegalArgumentException();
        var row = lookup(key, device, channel);
        if (!row.nodeId().equals(node) || (owner != null && !owner.equals(node))) throw new NoSuchElementException();
        try {
            files.verify(row);
        } catch (IOException missing) {
            throw new NoSuchElementException();
        }
        long expires = clock.millis() + 300_000;
        if (!index.protect(key, expires)) throw new NoSuchElementException();
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(signature(key, expires));
        return new Grant(expires + "." + encoded, expires);
    }

    private byte[] signature(String key, long expires) {
        return CloudRecordingService.sign(secret, "recording-archive-v1", key, expires);
    }

    public Playback open(String key, String ticket) throws IOException {
        if (key == null || !key.matches(KEY) || ticket == null || !ticket.matches("[1-9][0-9]{0,14}\\.[a-zA-Z0-9_-]{43}")) {
            throw new NoSuchElementException();
        }
        int separator = ticket.indexOf('.');
        long expires = Long.parseLong(ticket.substring(0, separator));
        if (expires <= clock.millis() || !MessageDigest.isEqual(Base64.getUrlEncoder().withoutPadding().encode(signature(key, expires)),
            ticket.substring(separator + 1).getBytes(StandardCharsets.US_ASCII))) throw new NoSuchElementException();
        var row = index.find(key);
        if (row == null || !row.key().equals(key) || !"ACTIVE".equals(row.state())) throw new NoSuchElementException();
        String owner = owner(row.deviceId(), row.channelId());
        if ((owner != null && !owner.equals(row.nodeId())) || !index.beginRead(key, clock.millis())) {
            throw new NoSuchElementException();
        }
        try {
            return new Playback(row, files.open(row));
        } catch (IOException | RuntimeException failure) {
            unpin(key);
            throw failure;
        }
    }

    private void unpin(String key) {
        try {
            index.endRead(key);
        } catch (RuntimeException failure) {
            log.warn("Archive read remains protected pending reconciliation, cause={}", failure.getClass().getSimpleName());
        }
    }

    public final class Playback implements AutoCloseable {
        private final Segment row;
        private final InputStream input;

        private Playback(Segment row, InputStream input) {
            this.row = row;
            this.input = input;
        }

        public InputStream input() { return input; }
        public long size() { return row.bytes(); }

        @Override
        public void close() throws IOException {
            try { input.close(); }
            finally { unpin(row.key()); }
        }
    }
}
