package io.github.lunasaw.voglander.service.vision;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

/** Adapter limited to approved synthetic fixtures and explicit enrolled device sources. */
public interface VisionTaskInput {
    /** Freezes the currently eligible units: one per live channel or per finalized archive clip. */
    List<Work> plan(VisionTaskTemplate.Plan plan) throws IOException, InterruptedException;

    /** Captures/decodes the specified trusted unit. Never accepts a URL or user-supplied image. */
    List<VisionObservation.Sample> inspect(VisionTaskTemplate.Plan plan, Work work) throws IOException, InterruptedException;

    /** Resolves a position from historical channel facts, never present-day coordinates as a fallback. */
    VisionObservation.Position positionAt(Work work, Instant instant);

    record Work(String unitId, String deviceId, String channelId) {
        private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

        public Work {
            if (!valid(unitId) || !valid(deviceId) || !valid(channelId)) {
                throw new IllegalArgumentException("Invalid fixture work unit");
            }
        }

        private static boolean valid(String id) { return id != null && ID.matcher(id).matches(); }
    }
}
