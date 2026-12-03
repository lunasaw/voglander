package io.github.lunasaw.voglander.service.vision;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Normalizes fixture worker results before persistence. Only evidence-backed hits are observations. */
public final class VisionObservation {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern STILL = Pattern.compile("[a-f0-9]{32}\\.jpg");
    private static final Pattern CLIP = Pattern.compile("[a-f0-9]{32}\\.mp4");

    private VisionObservation() {}

    public enum Verdict { HIT, MISS, OFFLINE, ERROR }

    /** Event-time GCJ-02 coordinate; null at the channel binding is a valid unpositioned observation. */
    public record Position(double longitude, double latitude) {
        public Position {
            if (!Double.isFinite(longitude) || Math.abs(longitude) > 180
                || !Double.isFinite(latitude) || Math.abs(latitude) > 90) {
                throw new IllegalArgumentException("坐标无效");
            }
        }
    }

    /** Pixel coordinates in the original evidence frame. */
    public record FrameBox(int x, int y, int width, int height) {
        public FrameBox {
            if (x < 0 || y < 0 || width < 1 || height < 1) throw new IllegalArgumentException("检测框无效");
        }
    }

    public record Channel(String deviceId, String channelId, Position position) {
        public Channel {
            requireId(deviceId);
            requireId(channelId);
        }
    }

    public record Sample(Verdict verdict, Instant occurredAt, FrameBox box, String still, String clip,
        long clipOffsetMs, Double score) {
        public Sample {
            Objects.requireNonNull(verdict, "verdict");
            Objects.requireNonNull(occurredAt, "occurredAt");
            if (still != null && !STILL.matcher(still).matches() || clip != null && !CLIP.matcher(clip).matches()
                || clipOffsetMs < 0 || clip == null && clipOffsetMs != 0) {
                throw new IllegalArgumentException("证据引用无效");
            }
            if (verdict == Verdict.HIT && (box == null || still == null && clip == null
                || score == null || !Double.isFinite(score))) {
                throw new IllegalArgumentException("命中必须包含检测框、分数及原始证据");
            }
        }
    }

    public record Event(String eventId, String taskId, String executionId, String deviceId, String channelId,
        Instant occurredAt, Position position, FrameBox box, String still, String clip, long clipOffsetMs, double score) {}

    public static List<Event> from(String taskId, String executionId, Channel source, List<Sample> samples) {
        requireId(taskId);
        requireId(executionId);
        var events = new LinkedHashMap<String, Event>();
        for (Sample sample : samples) {
            if (sample.verdict() != Verdict.HIT) continue;
            // Use original temporal identity, not re-generated evidence IDs, for retry deduplication.
            String id = digest(String.join(":", taskId, executionId, source.deviceId(), source.channelId(),
                sample.occurredAt().toString(), String.valueOf(sample.clipOffsetMs())));
            events.putIfAbsent(id, new Event(id, taskId, executionId, source.deviceId(), source.channelId(),
                sample.occurredAt(), source.position(), sample.box(), sample.still(), sample.clip(), sample.clipOffsetMs(),
                sample.score()));
        }
        return List.copyOf(events.values());
    }

    private static void requireId(String id) {
        if (id == null || !ID.matcher(id).matches()) throw new IllegalArgumentException("标识无效");
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
