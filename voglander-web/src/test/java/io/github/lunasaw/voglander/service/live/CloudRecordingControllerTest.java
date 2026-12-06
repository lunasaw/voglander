package io.github.lunasaw.voglander.service.live;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;
import io.github.lunasaw.voglander.web.api.live.controller.CloudRecordingController;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.Instant;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CloudRecordingControllerTest {
    @Test
    void realRangesWithValidGrantAndExplicit404Otherwise(@TempDir Path root) throws Exception {
        var service = new CloudRecordingService(root, ZoneOffset.UTC, "0123456789abcdef0123456789abcdef", 60);
        String device = "34020000001320000011";
        String channel = "34020000001320000001";
        var dir = root.resolve("record/rtp/gb_live_" + device + "_" + channel + "/2026-12-03");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("2026-12-03-17-00-00-0.mp4"), "12345678");
        String key = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
            ("gb_live_" + device + "_" + channel + "/2026-12-03/2026-12-03-17-00-00-0.mp4")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        String path = "/api/v1/cloud-recordings/file/" + key;
        var mvc = standaloneSetup(new CloudRecordingController(service)).build();
        mvc.perform(get(path).param("ticket", service.grant(device, channel, key)).header("Range", "bytes=1-3"))
            .andExpect(status().isPartialContent()).andExpect(header().string("Content-Range", "bytes 1-3/8"))
            .andExpect(content().string("234"));
        mvc.perform(get(path).param("ticket", "invalid"))
            .andExpect(status().isNotFound()).andExpect(content().string(""));
        mvc.perform(get(path)).andExpect(status().isNotFound());
    }

    @Test
    void timelineReportsRealArchiveGapNotFileModificationTime(@TempDir Path root) throws Exception {
        var service = new CloudRecordingService(root, ZoneOffset.UTC, "0123456789abcdef0123456789abcdef", 60);
        String device = "34020000001320000011";
        String channel = "34020000001320000001";
        var dir = root.resolve("record/rtp/gb_live_" + device + "_" + channel + "/2026-12-03");
        Files.createDirectories(dir);
        for (String timestamp : new String[]{"00", "07"}) {
            var clip = dir.resolve("2026-12-03-17-00-" + timestamp + "-0.mp4");
            try (var video = getClass().getResourceAsStream("/archive/two-seconds.mp4")) {
                Files.copy(video, clip);
            }
            Files.setLastModifiedTime(clip, FileTime.from(Instant.parse("2026-12-03T18:00:00Z")));
        }
        var mvc = standaloneSetup(new CloudRecordingController(service)).build();
        var query = get("/api/v1/cloud-recordings/timeline").param("deviceId", device).param("channelId", channel)
            .param("from", Long.toString(Instant.parse("2026-12-03T17:00:00Z").toEpochMilli()))
            .param("to", Long.toString(Instant.parse("2026-12-03T17:00:09Z").toEpochMilli()));
        mvc.perform(query).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.complete").value(true)).andExpect(jsonPath("$.data.segments.length()").value(2))
            .andExpect(jsonPath("$.data.gaps.length()").value(1));
        var timeline = service.timeline(device, channel, Instant.parse("2026-12-03T17:00:00Z"),
            Instant.parse("2026-12-03T17:00:09Z"));
        org.junit.jupiter.api.Assertions.assertEquals(
            java.util.List.of(new CloudRecordingService.Gap(Instant.parse("2026-12-03T17:00:02Z"), Instant.parse("2026-12-03T17:00:07Z"))),
            timeline.gaps());

        Files.writeString(dir.resolve("2026-12-03-17-00-03-0.mp4"), "invalid moov");
        mvc.perform(query).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.complete").value(false)).andExpect(jsonPath("$.data.gaps.length()").value(0));
    }
}
