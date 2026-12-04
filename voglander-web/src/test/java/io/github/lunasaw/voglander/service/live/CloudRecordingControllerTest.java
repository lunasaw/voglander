package io.github.lunasaw.voglander.service.live;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;
import io.github.lunasaw.voglander.web.api.live.controller.CloudRecordingController;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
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
}
