package io.github.lunasaw.voglander.service.live;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CloudRecordingServiceTest {
    private static final String DEVICE = "34020000001320000011";
    private static final String CHANNEL = "34020000001320000001";

    @Test
    void onlyFinalizedOwnedMp4CanBeListedAndGrantIsScoped(@TempDir Path root) throws Exception {
        var service = new CloudRecordingService(root, ZoneOffset.UTC, "0123456789abcdef0123456789abcdef", 60);
        var folder = root.resolve("record/rtp/gb_live_" + DEVICE + "_" + CHANNEL + "/2026-12-03");
        Files.createDirectories(folder);
        var clip = Files.writeString(folder.resolve("2026-12-03-17-00-00-0.mp4"), "final");
        Files.setLastModifiedTime(clip, FileTime.from(Instant.parse("2026-12-03T17:01:00Z")));
        Files.writeString(folder.resolve(".2026-12-03-17-00-00-1.mp4"), "partial");
        Files.writeString(folder.resolve("different.mp4"), "invalid");
        var result = service.list(DEVICE, CHANNEL, Instant.parse("2026-12-03T17:00:15Z"), Instant.parse("2026-12-03T17:02:00Z"));
        assertEquals(1, result.size());
        String key = result.get(0).key();
        String ticket = service.grant(DEVICE, CHANNEL, key);
        assertEquals(clip, service.redeem(key, ticket));
        assertThrows(IllegalArgumentException.class, () -> service.redeem(key, ticket + "x"));
        assertThrows(IllegalArgumentException.class, () -> service.grant(DEVICE, "34020000001320000002", key));
        assertThrows(IllegalArgumentException.class, () -> service.redeem("../sensitive", ticket));
    }
}
