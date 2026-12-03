package io.github.lunasaw.voglander.service.vision;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class VisionTaskCommandsTest {
    private final Instant now = Instant.parse("2026-12-03T17:00:00Z");

    @Test void replayUsesStableFixedRateWindowAndOwner() {
        var request = new VisionTaskCommands.Request(VisionTaskTemplate.CONTINUOUS_LIVE, "PERSON", null, null, null,
            null, now.plusSeconds(10), 60L);
        var first = VisionTaskCommands.create(request, "42", "try-1", now, ZoneOffset.UTC);
        var replay = VisionTaskCommands.create(request, "42", "try-1", now.plusSeconds(1), ZoneOffset.UTC);
        assertEquals(first.scheduleStartTime(), replay.scheduleStartTime());
        assertEquals(first.scheduleStartTime().plusSeconds(59), first.scheduleEndTime());
        assertEquals(5L, first.intervalSeconds());
        assertEquals("FIXED_RATE", first.taskMode());
        assertEquals("42", first.ownerId());
        assertEquals("USER", first.ownerType());
        assertEquals("CONTINUOUS_LIVE", first.payload().getString("template"));
    }

    @Test void storesACanonicalChannelSubsetWithoutAcceptingSourceUrls() {
        var request = new VisionTaskCommands.Request(VisionTaskTemplate.SINGLE_LIVE, "PERSON", null, null,
            null, null, null, null, java.util.List.of("34020000001310000082", "34020000001310000081", "34020000001310000082"));
        var command = VisionTaskCommands.create(request, "42", "subset", now, ZoneOffset.UTC);
        assertEquals(java.util.List.of("34020000001310000081", "34020000001310000082"), command.payload().getJSONArray("channelIds"));
        var invalid = new VisionTaskCommands.Request(VisionTaskTemplate.SINGLE_LIVE, "PERSON", null, null,
            null, null, null, null, java.util.List.of("rtsp://example.org/camera"));
        assertThrows(RuntimeException.class, () -> VisionTaskCommands.create(invalid, "42", "invalid", now, ZoneOffset.UTC));
    }

    @Test void archiveIsOneShotAndCannotLinkToLiveSchedule() {
        var request = new VisionTaskCommands.Request(VisionTaskTemplate.ARCHIVE, "SYNTHETIC_FACE", "amber", null,
            now.minusSeconds(120), now.minusSeconds(60), null, null);
        var command = VisionTaskCommands.create(request, "42", "try-2", now, ZoneOffset.UTC);
        assertEquals("ONCE", command.taskMode());
        assertNull(command.scheduleStartTime());
        assertEquals(now.minusSeconds(120).toString(), command.payload().getString("begin"));
        var invalid = new VisionTaskCommands.Request(request.template(), request.detector(), request.subject(), null,
            request.begin(), request.end(), now, 60L);
        assertThrows(RuntimeException.class, () -> VisionTaskCommands.create(invalid, "42", "try-3", now, ZoneOffset.UTC));
    }
}
