package io.github.lunasaw.voglander.service.live;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import io.github.lunasaw.voglander.manager.manager.MediaNodeManager;
import io.github.lunasaw.voglander.manager.manager.RecordingArchiveManager.Segment;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Server-owned node mounts. A request never supplies a path, a stream name or a network location. */
@Service
@ConditionalOnProperty(name = "voglander.recording-archives.enabled", havingValue = "true")
public class RecordingArchiveFiles {
    private final RecordingArchiveMount mount;
    private final MediaNodeManager nodes;
    private final Map<String, String> roots;
    private final Map<String, String> zones;

    RecordingArchiveFiles(RecordingArchiveMount mount, MediaNodeManager nodes, RecordingArchiveProperties properties) {
        this.mount = mount;
        this.nodes = nodes;
        roots = Map.copyOf(properties.getRoots());
        zones = Map.copyOf(properties.getZones());
        var paths = new ArrayList<Path>();
        if (roots.isEmpty() || roots.size() > 256) throw new IllegalArgumentException("Invalid archive mount count");
        for (var entry : roots.entrySet()) {
            Path path = Path.of(entry.getValue()).normalize();
            if (entry.getKey().isBlank() || entry.getKey().length() > 128
                || entry.getKey().codePoints().anyMatch(Character::isISOControl) || !path.isAbsolute() || path.getParent() == null
                || paths.stream().anyMatch(other -> other.startsWith(path) || path.startsWith(other))) {
                throw new IllegalArgumentException("Invalid or overlapping archive roots");
            }
            paths.add(path);
            zone(entry.getKey());
        }
    }

    record Source(String node, long pk, Path root, String mountIdentity, ZoneId zone) {}
    record Scan(List<Segment> rows, boolean complete) {}
    private record Location(String app, String stream) {}

    List<String> nodeIds() {
        return roots.keySet().stream().sorted().toList();
    }

    private ZoneId zone(String node) {
        return ZoneId.of(zones.getOrDefault(node, ZoneId.systemDefault().getId()));
    }

    Source source(String nodeId) throws IOException {
        if (!roots.containsKey(nodeId)) throw new NoSuchElementException();
        var node = nodes.getDTOByServerId(nodeId);
        if (node == null || !nodeId.equals(node.getServerId()) || node.getId() == null || !Boolean.TRUE.equals(node.getEnabled())) {
            throw new NoSuchElementException();
        }
        Path path = Path.of(roots.get(nodeId)).normalize();
        return new Source(nodeId, node.getId(), path, mount.identity(path), zone(nodeId));
    }

    public Path root(String nodeId) throws IOException {
        return source(nodeId).root();
    }

    static String hash(String text) {
        return HexFormat.of().formatHex(RecordingArchiveMount.digest().digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sourceHash(String node, String device, String channel) {
        return hash(node + "\n" + device + "\n" + channel).substring(0, 32);
    }

    private static Location original(String node, String device, String channel) {
        if (device.matches("[0-9]{20}")) {
            return new Location("rtp", CloudRecordingService.stream(device, channel));
        }
        return new Location("onvif-cloud", "onvif_cloud_" + sourceHash(node, device, channel));
    }

    private static String planPattern(String node, String device, String channel) {
        return "plan_" + sourceHash(node, device, channel) + "_[0-9a-f]{32}";
    }

    Scan scan(Source source, String device, String channel, long from, long to, long now) throws IOException {
        var result = new ArrayList<Segment>();
        var base = source.root().resolve("record");
        var streams = new ArrayList<Location>();
        streams.add(original(source.node(), device, channel));
        String pattern = planPattern(source.node(), device, channel);
        int remaining = CloudRecordingService.TIMELINE_SCAN_LIMIT;
        boolean complete = true;
        try (var entries = mount.entries(base.resolve("record-plan"))) {
            var names = entries.iterator();
            int scanned = 0;
            while (names.hasNext()) {
                if (++scanned > CloudRecordingService.TIMELINE_SCAN_LIMIT) {
                    complete = false;
                    break;
                }
                var name = names.next();
                if (name.matches(pattern)) streams.add(new Location("record-plan", name));
            }
        }
        var first = Instant.ofEpochMilli(from).atZone(source.zone()).toLocalDate().minusDays(2);
        var last = Instant.ofEpochMilli(to).atZone(source.zone()).toLocalDate();
        for (var stream : streams) {
            Path directory = base.resolve(stream.app()).resolve(stream.stream());
            for (var day = last; !day.isBefore(first); day = day.minusDays(1)) {
                String date = day.toString();
                try (var entries = mount.entries(directory.resolve(date))) {
                    var names = entries.iterator();
                    while (names.hasNext()) {
                        if (--remaining < 0) return new Scan(List.copyOf(result), false);
                        var name = names.next();
                        if (!validName(date, name)) continue;
                        try {
                            var local = LocalDateTime.parse(name.substring(0, 19),
                                CloudRecordingService.DATE.withResolverStyle(ResolverStyle.STRICT));
                            var offsets = source.zone().getRules().getValidOffsets(local);
                            if (offsets.size() != 1) {
                                complete = false;
                                continue;
                            }
                            long start = local.toInstant(offsets.get(0)).toEpochMilli();
                            if (start >= to || start + 172801000L <= from) continue;
                            var meta = mount.inspect(directory.resolve(date).resolve(name));
                            long end = Math.addExact(start, meta.durationMs());
                            if (end > now) {
                                complete = false;
                                continue;
                            }
                            if (end <= from) continue;
                            String key = key(source, device, channel, stream, date, name, meta.fingerprint());
                            result.add(new Segment(key, source.node(), source.pk(), device, channel, stream.app(),
                                stream.stream(), date, name, start, end, meta.bytes(), meta.fingerprint(), 0, "ACTIVE"));
                        } catch (DateTimeException | IOException invalidOrUnfinished) {
                            complete = false;
                        }
                    }
                }
            }
        }
        return new Scan(List.copyOf(result), complete);
    }

    private static boolean validName(String day, String name) {
        return day.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") && name.startsWith(day + "-")
            && CloudRecordingService.FILE.matcher(name).matches();
    }

    private static String key(Source source, String device, String channel, Location stream, String date,
                              String name, String fingerprint) {
        return hash(String.join("\n", source.node(), Long.toString(source.pk()), source.mountIdentity(),
            source.zone().getId(), device, channel, stream.app(), stream.stream(), date, name, fingerprint));
    }

    boolean belongs(Source source, Segment row) {
        return source.pk() == row.nodePk() && source.node().equals(row.nodeId())
            && validName(row.day(), row.fileName())
            && row.key().equals(key(source, row.deviceId(), row.channelId(), new Location(row.app(), row.stream()),
                row.day(), row.fileName(), row.fingerprint()));
    }

    private Path locate(Segment row) throws IOException {
        var source = source(row.nodeId());
        var location = new Location(row.app(), row.stream());
        boolean plan = "record-plan".equals(row.app())
            && row.stream().matches(planPattern(row.nodeId(), row.deviceId(), row.channelId()));
        if (!belongs(source, row) || (!plan && !location.equals(original(row.nodeId(), row.deviceId(), row.channelId())))) {
            throw new IOException("Archive identity changed");
        }
        return source.root().resolve("record").resolve(row.app()).resolve(row.stream()).resolve(row.day()).resolve(row.fileName());
    }

    public Path verify(Segment row) throws IOException {
        Path path = locate(row);
        var current = mount.inspect(path);
        if (current.bytes() != row.bytes() || !row.fingerprint().equals(current.fingerprint())
            || current.durationMs() != row.closedAt() - row.startedAt()) {
            throw new IOException("Archive content changed");
        }
        return path;
    }

    InputStream open(Segment row) throws IOException {
        return mount.open(locate(row), row.fingerprint());
    }
}
