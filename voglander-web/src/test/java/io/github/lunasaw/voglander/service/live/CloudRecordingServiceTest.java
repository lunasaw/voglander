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
        assertEquals(clip.toRealPath(), service.redeem(key, ticket));
        assertThrows(IllegalArgumentException.class, () -> service.redeem(key, ticket + "x"));
        assertThrows(IllegalArgumentException.class, () -> service.grant(DEVICE, "34020000001320000002", key));
        assertThrows(IllegalArgumentException.class, () -> service.redeem("../sensitive", ticket));
    }

    @Test
    void onvifArchiveIsScopedToOneDeviceProfileAndRejectsLinks(@TempDir Path root) throws Exception {
        var service = new CloudRecordingService(root, ZoneOffset.UTC, "0123456789abcdef0123456789abcdef", 60);
        String stream = "onvif_cloud_" + "a".repeat(32);
        String other = "onvif_cloud_" + "b".repeat(32);
        var folder = root.resolve("record/onvif-cloud/" + stream + "/2026-12-03");
        Files.createDirectories(folder);
        var first = Instant.parse("2026-12-03T17:00:15Z");
        var end = Instant.parse("2026-12-03T17:02:00Z");
        assertTrue(service.listOnvif(stream, first, end).isEmpty());
        var finalized = Files.writeString(folder.resolve("2026-12-03-17-00-00-0.mp4"), "archive fixture");
        Files.setLastModifiedTime(finalized, FileTime.from(Instant.parse("2026-12-03T17:01:00Z")));
        Files.writeString(folder.resolve(".2026-12-03-17-00-30-1.mp4"), "partial placeholder");
        Files.createSymbolicLink(folder.resolve("2026-12-03-17-00-10-1.mp4"), finalized);
        var result = service.listOnvif(stream, first, end);
        assertEquals(1, result.size());
        String key = result.get(0).key();
        assertTrue(service.listOnvif(other, first, end).isEmpty());
        assertTrue(service.listOnvif(stream, end, end.plusSeconds(60)).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> service.listOnvif(stream, first, end.plusSeconds(8 * 86400)));
        assertThrows(IllegalArgumentException.class, () -> service.grantOnvif(other, key));
        assertThrows(IllegalArgumentException.class, () -> service.grant(DEVICE, CHANNEL, key));
        String ticket = service.grantOnvif(stream, key);
        assertEquals(finalized.toRealPath(), service.redeem(key, ticket));
        assertThrows(IllegalArgumentException.class, () -> service.redeem(key, null));
    }

    @Test
    void onvifRecorderAcknowledgesRealStateAndCleansUpRejectedStarts(@TempDir Path root) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var active = new java.util.concurrent.atomic.AtomicBoolean();
        var recording = new java.util.concurrent.atomic.AtomicBoolean();
        var reject = new java.util.concurrent.atomic.AtomicBoolean();
        var unexpected = new java.util.concurrent.atomic.AtomicReference<String>();
        var readsDuringRemoval = new java.util.concurrent.atomic.AtomicInteger();
        var stops = new java.util.concurrent.atomic.AtomicInteger();
        var stuck = new java.util.concurrent.atomic.AtomicBoolean();
        server.createContext("/index/api/", exchange -> {
            var body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            var action = exchange.getRequestURI().getPath().substring("/index/api/".length());
            if (!body.contains("secret=local-only") || !"POST".equals(exchange.getRequestMethod())) unexpected.set("auth or method");
            if (!"delStreamProxy".equals(action) && !body.contains("app=onvif-cloud")) unexpected.set("wrong app");
            String response = switch (action) {
                case "getMediaList" -> (stuck.get() && !active.get() ||
                    readsDuringRemoval.getAndUpdate(n -> Math.max(0, n - 1)) > 0)
                    ? "{\"code\":-400,\"msg\":\"getOwnerPoller failed\"}" : active.get()
                    ? "{\"code\":0,\"data\":[{\"isRecordingMP4\":" + recording.get() + "}]}" : "{\"code\":0}";
                case "addStreamProxy" -> {
                    active.set(true);
                    yield "{\"code\":0}";
                }
                case "startRecord" -> {
                    if (!body.contains("customized_path=") || !body.contains("max_second=60")) unexpected.set("recording path");
                    recording.set(!reject.get());
                    yield reject.get() ? "{\"code\":-1}" : "{\"code\":0,\"result\":true}";
                }
                case "stopRecord" -> { stops.incrementAndGet(); recording.set(false); yield "{\"code\":0,\"result\":true}"; }
                case "delStreamProxy" -> {
                    if (active.get()) readsDuringRemoval.set(2);
                    active.set(false);
                    recording.set(false);
                    yield "{\"code\":0,\"data\":{\"flag\":true}}";
                }
                default -> { unexpected.set(action); yield "{\"code\":-1}"; }
            };
            byte[] encoded = response.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, encoded.length);
            try (var output = exchange.getResponseBody()) { output.write(encoded); }
        });
        server.start();
        try {
            var service = new CloudRecordingService(root, ZoneOffset.UTC, "0123456789abcdef0123456789abcdef", 60,
                "local-only", server.getAddress().getPort());
            String stream = "onvif_cloud_" + "a".repeat(32);
            assertFalse(service.onvifIsRecording(stream));
            service.startOnvif(stream, "rtsp://192.0.2.2/stream");
            assertTrue(service.onvifIsRecording(stream));
            service.startOnvif(stream, "rtsp://192.0.2.2/stream");
            service.stopOnvif(stream);
            assertFalse(service.onvifIsRecording(stream));
            assertFalse(active.get());
            assertEquals(1, stops.get(), "retrying observation must not repeat stop");
            service.startOnvif(stream, "rtsp://192.0.2.2/stream");
            stuck.set(true);
            assertThrows(java.io.IOException.class, () -> service.stopOnvif(stream),
                "failed state reads cannot confirm stop");
            assertEquals(2, stops.get());
            stuck.set(false);
            readsDuringRemoval.set(0);
            reject.set(true);
            assertThrows(java.io.IOException.class, () -> service.startOnvif(stream, "rtsp://192.0.2.2/stream"));
            assertFalse(active.get());
            assertNull(unexpected.get());
        } finally {
            server.stop(0);
        }
    }
}
