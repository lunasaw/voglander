package io.github.lunasaw.voglander.service.live;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import io.github.lunasaw.voglander.web.api.live.controller.CloudRecordingController;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Opt-in isolated lab: continuously publish generated H.264 RTSP to the source URL before invoking. */
@EnabledIfEnvironmentVariable(named = "VOG_TEST_ONVIF_RTSP", matches = "rtsp://.+")
class OnvifCloudRecordingLiveTest {
    @Test
    void zlmFinalizesIncomingRtspAndSignedPlaybackCanDecodeIt() throws Exception {
        var root = Path.of(System.getenv("VOG_TEST_RECORDINGS_DIR")).toAbsolutePath();
        var service = new CloudRecordingService(root, ZoneId.systemDefault(),
            "lab-only-key-123456789012345678901234567890", 15,
            System.getenv("VOG_TEST_ZLM_SECRET"), Integer.parseInt(System.getenv("VOG_TEST_ZLM_PORT")));
        String stream = "onvif_cloud_" + UUID.randomUUID().toString().replace("-", "");
        Instant from = Instant.now().minusSeconds(3);
        try {
            assertFalse(service.onvifIsRecording(stream));
            service.startOnvif(stream, System.getenv("VOG_TEST_ONVIF_RTSP"));
            assertTrue(service.onvifIsRecording(stream));
            assertTrue(service.listOnvif(stream, from, Instant.now()).isEmpty(), "unfinished file must be hidden");
            Thread.sleep(4500);
        } finally {
            service.stopOnvif(stream);
        }
        assertFalse(service.onvifIsRecording(stream));
        List<CloudRecordingService.Clip> clips = List.of();
        for (int i = 0; i < 20 && clips.isEmpty(); i++) {
            clips = service.listOnvif(stream, from, Instant.now().plusSeconds(2));
            if (clips.isEmpty()) Thread.sleep(250);
        }
        assertEquals(1, clips.size());
        var clip = clips.get(0);
        String ticket = service.grantOnvif(stream, clip.key());
        var mvc = MockMvcBuilders.standaloneSetup(new CloudRecordingController(service)).build();
        String path = "/api/v1/cloud-recordings/file/" + clip.key();
        mvc.perform(get(path)).andExpect(status().isNotFound());
        mvc.perform(get(path).param("ticket", ticket).header("Range", "bytes=0-31"))
            .andExpect(status().isPartialContent()).andExpect(header().string("Content-Range", "bytes 0-31/" + clip.bytes()));
        var media = Files.createTempFile("onvif-cloud-playback-", ".mp4");
        try {
            Files.write(media, mvc.perform(get(path).param("ticket", ticket)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
            var probe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "v:0", "-count_frames",
                "-show_entries", "stream=nb_read_frames", "-of", "csv=p=0", media.toString()).redirectErrorStream(true).start();
            assertTrue(probe.waitFor(12, TimeUnit.SECONDS), "recording decode timed out");
            String frames = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(0, probe.exitValue(), frames);
            assertTrue(Integer.parseInt(frames) >= 10, "decoded frames: " + frames);
            System.out.println("ZLM ONVIF archive: finalized bytes=" + clip.bytes() + ", decoded frames=" + frames
                + ", authenticated playback + HTTP range confirmed");
        } finally {
            Files.deleteIfExists(media);
        }
    }
}
